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
import java.sql.SQLException;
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

    static void run(JdbcTemplate db, ManagedDocumentService documents, UUID registry, UUID reviewer, long revision, int kurePort) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        lockOrder(db, documents, registry, reviewer, revision);
        interruptedBuild(db, reviewer, kurePort);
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
                String managerState="OK";
                try (var update=manager.prepareStatement("update source_registry set enabled=false where id=?")) {
                    update.setObject(1,registry);
                    update.executeUpdate();
                } catch (SQLException e) { managerState=e.getSQLState(); }
                manager.rollback();
                String publishState=publication.get(25,TimeUnit.SECONDS);
                System.out.printf("OBSERVED management UPDATE SQLSTATE=%s real publication=%s db deadlocks=%d%n",
                        managerState,publishState,db.queryForObject(
                        "select deadlocks from pg_stat_database where datname=current_database()",Long.class));
            } finally { manager.rollback(); gate.rollback(); }
        }
    }

    private static void signIn(UUID owner) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
    }

    private static void interruptedBuild(JdbcTemplate db,UUID reviewer,int kurePort) throws Exception {
        UUID active=db.queryForObject(ACTIVE,UUID.class);
        if (active==null || !db.queryForList(STAGED,UUID.class).isEmpty()) throw new AssertionError("unexpected initial fixture");
        UUID staged;
        try (var blocker=db.getDataSource().getConnection(); var statement=blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery(ACTIVE+" for update").close();
            Process child=builder(reviewer,kurePort);
            try {
                await(() -> !child.isAlive() || !db.queryForList(STAGED,UUID.class).isEmpty());
                if (!child.isAlive()) throw new AssertionError("builder exited before staging");
                staged=db.queryForObject(STAGED,UUID.class);
            } finally {
                child.destroyForcibly();
                if (!child.waitFor(20,TimeUnit.SECONDS)) throw new AssertionError("fixture worker did not exit");
                blocker.rollback();
            }
        }
        if (!active.equals(db.queryForObject(ACTIVE,UUID.class))) throw new AssertionError("interrupted build activated");
        // Restart the builder and complete a normal generation before checking whether recovery reconciled the old one.
        Process fresh=builder(reviewer,kurePort);
        try {
            if (!fresh.waitFor(180,TimeUnit.SECONDS) || fresh.exitValue()!=0) throw new AssertionError("fresh builder failed");
        } finally { if (fresh.isAlive()) fresh.destroyForcibly().waitFor(); }
        UUID replacement=db.queryForObject(ACTIVE,UUID.class);
        if (active.equals(replacement) || staged.equals(replacement)) throw new AssertionError("invalid replacement");
        int rows=db.queryForObject("select count(*) from document_search_member where index_id=?",Integer.class,staged);
        int receipts=db.queryForObject("select count(*) from retired_document_search_index where id=?",Integer.class,staged);
        boolean artifact=Files.isRegularFile(Path.of(System.getenv("VERIFY_SYNC"),"indexes",staged.toString(),"manifest.json"));
        System.out.printf("OBSERVED JVM loss after staging and normal restart: active pointer safe; prior staged rows=%d manifest=%s retirement receipts=%d%n",rows,artifact,receipts);
    }

    private static Process builder(UUID owner,int port) throws Exception {
        Path fixture=Path.of(System.getenv("VERIFY_SYNC"));
        String cp=String.join(java.io.File.pathSeparator,fixture.resolve("BOOT-INF/classes").toString(),
                fixture.resolve("BOOT-INF/lib")+java.io.File.separator+"*",
                Path.of(IndexTransactionProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        return new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Dfile.encoding=UTF-8","-cp",cp,IndexTransactionProbe.class.getName(),owner.toString(),String.valueOf(port))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static void await(BooleanSupplier condition) throws Exception {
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
            app.getBean(DocumentHybridSearch.class).rebuild();
        } finally { SecurityContextHolder.clearContext(); }
    }
}
