package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.AccountPrincipal;
import com.financialhelper.common.error.ApiException;
import com.financialhelper.source.ManagedDocumentService;
import com.financialhelper.account.AccountProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Run only inside the isolated managed-document fixture. All audit connections and JVMs are local. */
final class IndexTransactionProbe {
    private static final String ACTIVE = "select active_id from document_search_pointer where singleton";
    private static final String STAGED = """
            select distinct m.index_id from document_search_member m
            where m.index_id<>(select active_id from document_search_pointer where singleton)
            and not exists(select from retired_document_search_index r where r.id=m.index_id)
            """;

    static void run(JdbcTemplate db, ManagedDocumentService documents, UUID registry, UUID reviewer, long revision, int kurePort,
                    DocumentIndexBuilds builds) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        lockOrder(db, documents, registry, reviewer, revision);
        interruptedBuild(db, reviewer, kurePort, builds);
    }

    // Pause a real publication at the pointer. Give a second connection the normal
    // management row locks, then resume publication before the registry UPDATE.
    private static void lockOrder(JdbcTemplate db, ManagedDocumentService documents, UUID registry, UUID reviewer,
                                  long revision) throws Exception {
        try (var manager=db.getDataSource().getConnection(); var gate=db.getDataSource().getConnection();
             var worker=Executors.newSingleThreadExecutor()) {
            manager.setAutoCommit(false);
            gate.setAutoCommit(false);
            try (var a=manager.createStatement(); var b=gate.createStatement()) {
                a.execute("set local statement_timeout='15s'");
                b.executeQuery(ACTIVE+" for update").close();
                var publication=worker.submit(() -> {
                    signIn(reviewer);
                    try {
                        documents.publish(registry,revision);
                        return "OK";
                    } catch (ApiException e) { return e.getCode(); }
                    finally { SecurityContextHolder.clearContext(); }
                });
                await(() -> publication.isDone() || !db.queryForList(STAGED,UUID.class).isEmpty());
                if (publication.isDone()) throw new AssertionError("publication did not stage");
                int managerPid;
                try (var rs=a.executeQuery("select pg_backend_pid()")) { rs.next(); managerPid=rs.getInt(1); }
                try (var row=manager.prepareStatement("""
                        select m.registry_id from managed_official_document m join source_registry r on r.id=m.registry_id
                        where m.registry_id=? for update of m,r
                        """)) {
                    row.setObject(1,registry);
                    if (!row.executeQuery().next()) throw new AssertionError("missing synthetic registry");
                }
                gate.rollback();
                await(() -> publication.isDone() || Boolean.TRUE.equals(db.queryForObject("""
                        select exists(select from pg_stat_activity where datname=current_database()
                        and ?=any(pg_blocking_pids(pid)))
                        """,Boolean.class,managerPid)));
                try (var update=manager.prepareStatement("update source_registry set enabled=false where id=?")) {
                    update.setObject(1,registry);
                    if (update.executeUpdate()!=1) throw new AssertionError("missing registry");
                }
                manager.rollback();
                String publishState=publication.get(25,TimeUnit.SECONDS);
                if (!"OK".equals(publishState)) throw new AssertionError("publication after rollback: "+publishState);
                System.out.println("VERIFIED management UPDATE completed and rolled back; waiting publication committed");
            } finally { manager.rollback(); gate.rollback(); }
        }
    }

    // Hold the pointer before publication locks the managed rows, or hold the public-version
    // table after it has locked them. Observe the real backends waiting before releasing the gate.
    static void raceDisable(JdbcTemplate db, ManagedDocumentService documents, UUID registry, UUID reviewer,
                            long revision, boolean publicationFirst) throws Exception {
        UUID original=db.queryForObject(ACTIVE,UUID.class);
        int retiredBefore=db.queryForObject("select count(*) from retired_document_search_index",Integer.class);
        try (var workers=Executors.newFixedThreadPool(2); var gate=db.getDataSource().getConnection();
             var sql=gate.createStatement()) {
            gate.setAutoCommit(false);
            int gatePid;
            try (var rows=sql.executeQuery("select pg_backend_pid()")) { rows.next(); gatePid=rows.getInt(1); }
            if (publicationFirst) sql.execute("lock table public_document_version in share mode");
            else sql.executeQuery(ACTIVE+" for update").close();
            try {
                var publisher=workers.submit(() -> {
                    signIn(reviewer);
                    try { documents.publish(registry,revision); return "OK"; }
                    catch (ApiException failure) { return failure.getCode(); }
                    finally { SecurityContextHolder.clearContext(); }
                });
                await(() -> publisher.isDone() || !waitingFor(db,gatePid).isEmpty());
                if (publisher.isDone()) throw new AssertionError("publication did not reach gate: "+publisher.get());
                int publisherPid=waitingFor(db,gatePid).getFirst();
                var disabler=workers.submit(() -> {
                    signIn(reviewer);
                    try { documents.disable(registry,revision+1); }
                    finally { SecurityContextHolder.clearContext(); }
                });
                if (publicationFirst) {
                    await(() -> disabler.isDone() || !waitingFor(db,publisherPid).isEmpty());
                    if (disabler.isDone()) throw new AssertionError("deactivation did not wait for publication");
                } else {
                    disabler.get(15,TimeUnit.SECONDS);
                }
                gate.rollback();
                String expected=publicationFirst ? "OK" : "DOCUMENT_STATE_CHANGED";
                if (!expected.equals(publisher.get(25,TimeUnit.SECONDS))) throw new AssertionError("unexpected publication outcome");
                disabler.get(15,TimeUnit.SECONDS);
                boolean switched=!original.equals(db.queryForObject(ACTIVE,UUID.class));
                if (switched!=publicationFirst) throw new AssertionError("unexpected generation switch");
                if (db.queryForObject("select count(*) from retired_document_search_index",Integer.class)!=retiredBefore+1)
                    throw new AssertionError("unexpected extra build during target deactivation");
                System.out.println("VERIFIED committed deactivation; publication="+expected+" pointer switched="+switched);
            } finally { gate.rollback(); }
        }
    }

    private static List<Integer> waitingFor(JdbcTemplate db,int blocker) {
        return db.queryForList("select pid from pg_stat_activity where datname=current_database() and ?=any(pg_blocking_pids(pid))",
                Integer.class,blocker);
    }

    private static void signIn(UUID owner) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
    }

    private static void interruptedBuild(JdbcTemplate db,UUID reviewer,int kurePort,DocumentIndexBuilds builds) throws Exception {
        UUID active=db.queryForObject(ACTIVE,UUID.class);
        if (active==null || !db.queryForList(STAGED,UUID.class).isEmpty()) throw new AssertionError("unexpected initial fixture");
        UUID staged;
        try (var blocker=db.getDataSource().getConnection(); var statement=blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery(ACTIVE+" for update").close();
            Process child=builder(reviewer,kurePort,"build");
            try {
                await(() -> !child.isAlive() || !db.queryForList(STAGED,UUID.class).isEmpty());
                if (!child.isAlive()) throw new AssertionError("builder exited before staging");
                staged=db.queryForObject(STAGED,UUID.class);
                builds.recover();
                if (!db.queryForList(STAGED,UUID.class).equals(List.of(staged))) throw new AssertionError("live build reclaimed");
            } finally {
                child.destroyForcibly();
                if (!child.waitFor(20,TimeUnit.SECONDS)) throw new AssertionError("fixture worker did not exit");
                blocker.rollback();
            }
        }
        if (!active.equals(db.queryForObject(ACTIVE,UUID.class))) throw new AssertionError("interrupted build activated");
        // Process exit and PostgreSQL observing the disconnected owner are separate events.
        await(() -> Boolean.TRUE.equals(db.queryForObject("select pg_try_advisory_xact_lock(?)",Boolean.class,staged.getLeastSignificantBits())));
        db.execute("""
                create function fixture_interrupt_retirement() returns trigger language plpgsql as $$
                begin raise exception 'fixture recovery interrupted'; end $$
                """);
        db.execute("create trigger fixture_interrupt_retirement before delete on document_search_member for each row execute function fixture_interrupt_retirement()");
        try {
            builds.recover();
            throw new AssertionError("expected recovery interruption");
        } catch (org.springframework.dao.DataAccessException expected) {
            if (!db.queryForList(STAGED,UUID.class).equals(List.of(staged))
                    || db.queryForObject("select count(*) from document_search_build where id=?",Integer.class,staged)!=1)
                throw new AssertionError("partial retirement committed",expected);
        } finally {
            db.execute("drop trigger fixture_interrupt_retirement on document_search_member");
            db.execute("drop function fixture_interrupt_retirement()");
        }
        Process fresh=builder(reviewer,kurePort,"restart");
        try {
            if (!fresh.waitFor(180,TimeUnit.SECONDS) || fresh.exitValue()!=0) throw new AssertionError("fresh builder failed");
        } finally { if (fresh.isAlive()) fresh.destroyForcibly().waitFor(); }
        UUID replacement=db.queryForObject(ACTIVE,UUID.class);
        if (!active.equals(replacement)) throw new AssertionError("recovery replaced active index");
        int rows=db.queryForObject("select count(*) from document_search_member where index_id=?",Integer.class,staged);
        int receipts=db.queryForObject("select count(*) from retired_document_search_index where id=?",Integer.class,staged);
        if (rows!=0 || receipts!=1 || db.queryForObject("select count(*) from document_search_build",Integer.class)!=0)
            throw new AssertionError("orphan not retired on restart");
        var fixture=Path.of(System.getenv("VERIFY_SYNC"));
        var indexes=fixture.resolve("indexes");
        if (!Files.isRegularFile(indexes.resolve(staged.toString()).resolve("manifest.json")))
            throw new AssertionError("files removed while runtime active");
        String digest=db.queryForObject("select corpus_sha256 from retired_document_search_index where id=?",String.class,staged);
        Files.writeString(fixture.resolve("restart"),staged+"\t"+digest);
        await(() -> Files.exists(fixture.resolve("restarted")));
        if (Files.exists(indexes.resolve(staged.toString())) || !Files.isRegularFile(indexes.resolve(active.toString()).resolve("manifest.json")))
            throw new AssertionError("offline collection selected wrong artifact");
        System.out.println("VERIFIED live builder protected, killed JVM retired on restart; only orphan files collected offline");
    }

    private static Process builder(UUID owner,int port,String mode) throws Exception {
        Path fixture=Path.of(System.getenv("VERIFY_SYNC"));
        String cp=String.join(java.io.File.pathSeparator,fixture.resolve("BOOT-INF/classes").toString(),
                fixture.resolve("BOOT-INF/lib")+java.io.File.separator+"*",
                Path.of(IndexTransactionProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        return new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Dfile.encoding=UTF-8","-cp",cp,IndexTransactionProbe.class.getName(),owner.toString(),String.valueOf(port),mode)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    static void await(BooleanSupplier condition) throws Exception {
        long until=System.nanoTime()+Duration.ofSeconds(120).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime()>until) throw new AssertionError("audit barrier timeout");
            Thread.sleep(50);
        }
    }

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        try (var app=SpringApplication.run(FinancialHelperBackendApplication.class,
                "--spring.profiles.active=document-index-verification","--server.address=127.0.0.1","--server.port=0",
                "--spring.jpa.hibernate.ddl-auto=validate","--app.guest-session.cookie.secure=true",
                "--app.managed-documents.check-cron=-","--app.source-change.initial-delay-ms=86400000",
                "--app.retrieval.kure.enabled=true","--app.retrieval.kure.endpoint=http://127.0.0.1:"+Integer.parseInt(args[1]),
                "--app.law-open-api.enabled=false","--app.rag.enabled=false","--logging.level.root=WARN")) {
            signIn(UUID.fromString(args[0]));
            if (args[2].equals("build")) app.getBean(DocumentHybridSearch.class).rebuild();
        } finally { SecurityContextHolder.clearContext(); }
    }
}
