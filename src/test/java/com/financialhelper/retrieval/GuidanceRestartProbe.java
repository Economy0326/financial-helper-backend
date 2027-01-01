package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.check;

/** Terminate only a JVM launched by this fixture. All three processes share one disposable DB. */
final class GuidanceRestartProbe {
    static void test(ApplicationContext app) throws Exception {
        UUID owner=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연").account().getId();
        UUID key=UUID.randomUUID();
        var db=app.getBean(JdbcTemplate.class);
        int kure=URI.create(app.getBean(KureRuntimeProperties.class).endpoint()).getPort();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var model=new DocumentRagLoopback()) {
            model.respond(input -> {
                entered.countDown();
                try {release.await(14,TimeUnit.SECONDS);} catch (InterruptedException e) {Thread.currentThread().interrupt();}
                return null;
            });
            var worker=launch(owner,key,kure,model.endpoint().getPort());
            try {
                check(entered.await(120,TimeUnit.SECONDS),"worker reached generation");
            } finally {
                worker.destroyForcibly();
                check(worker.waitFor(15,TimeUnit.SECONDS),"isolated worker stopped");
                release.countDown();
            }
            check(db.update("""
                    update document_guidance_session set processing_until=clock_timestamp()
                    where account_id=? and start_key=? and state='INITIAL' and daily_slot=1
                    """,owner,key)==1,"charge and attempt survived JVM loss");
            var restarted=launch(owner,key,kure,model.endpoint().getPort());
            try {
                check(restarted.waitFor(100,TimeUnit.SECONDS) && restarted.exitValue()==0,"fresh JVM replays terminal state");
            } finally { if (restarted.isAlive()) restarted.destroyForcibly().waitFor(); }
            check(model.requests.size()==1,"no repeated outbound request after restart");
            check(db.queryForObject("""
                    select count(*) from guidance_call_budget b join document_guidance_session s on s.id=b.session_id
                    where s.account_id=? and s.start_key=? and b.sent_at is not null and b.finished_at is null
                        and b.cost_nano_usd is null and b.reserved_nano_usd=?
                    """,Integer.class,owner,key,HistoricalGuidancePricing.MINI_RESERVE)==1,"unsettled spend survived both JVMs");
        }
        System.out.println("VERIFIED killed worker during model HTTP, fresh JVM recovered one FAILED session and one charge");
    }

    private static Process launch(UUID owner,UUID key,int kure,int model) throws Exception {
        Path fixture=Path.of(System.getenv("VERIFY_SYNC"));
        String classpath=String.join(java.io.File.pathSeparator,fixture.resolve("BOOT-INF/classes").toString(),
                fixture.resolve("BOOT-INF/lib")+java.io.File.separator+"*",Path.of(GuidanceRestartProbe.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI()).toString());
        return new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Dfile.encoding=UTF-8","-cp",classpath,GuidanceRestartProbe.class.getName(),
                owner.toString(),key.toString(),String.valueOf(kure),String.valueOf(model))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        UUID owner=UUID.fromString(args[0]), key=UUID.fromString(args[1]);
        try(var app=SpringApplication.run(FinancialHelperBackendApplication.class,
                "--spring.profiles.active=document-index-verification","--server.address=127.0.0.1","--server.port=0",
                "--spring.jpa.hibernate.ddl-auto=validate","--app.guest-session.cookie.secure=true",
                "--app.law-open-api.enabled=false",
                "--app.retrieval.kure.enabled=true","--app.retrieval.kure.endpoint=http://127.0.0.1:"+Integer.parseInt(args[2]),
                "--app.rag.enabled=true","--app.rag.historical-chat-fixture=true","--app.rag.responses-endpoint=http://127.0.0.1:1/v1/responses","--app.rag.endpoint=http://127.0.0.1:"+Integer.parseInt(args[3])+"/model",
                "--app.rag.model=fixture","--app.rag.api-key=fixture","--logging.level.root=WARN")) {
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
            var result=app.getBean(GuidanceSessions.class).start(key,"솔다리 시연지원 접수 내역을 확인할 수 있나요?",true);
            check(result.state()==GuidanceSessions.State.FAILED && app.getBean(GuidanceAllowance.class).usage().used()==1,
                    "restarted process observes previous charge and failure");
        }
    }
}
