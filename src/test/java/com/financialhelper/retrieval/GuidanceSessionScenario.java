package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.concurrent.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.*;
import static com.financialhelper.retrieval.GuidanceSessions.State.*;


final class GuidanceSessionScenario {
    private static final String QUERY="솔다리 시연지원에서 접수 내역은 어떻게 확인하나요?";
    private static final String QUOTE="접수 내역을 확인합니다.";

    private static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            if (expected.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    static void checkReplacement(GuidanceSessions service, DocumentRagLoopback peer, Runnable replaceDuringReview) {
        peer.respond(input -> reply(input,1));
        var initial = service.start(UUID.randomUUID(),QUERY,true);
        check(initial.state() == CHOOSING,"current before document replacement");
        peer.calls(2);
        replaceDuringReview.run();
        int calls = peer.requests.size();
        var stale = service.skip(initial.id());
        check(stale.state() == FAILED && stale.guide() == null && peer.requests.size() == calls,
                "replaced revision withheld without another call");
        System.out.println("VERIFIED stored guidance blocked after real version replacement");
    }

    static Object reply(JsonNode input,int count) {
        if (input.has("draft")) return review("PARTIAL",1,2,3);
        var citationId="";
        for(var p:input.get("passages")) if(p.get("body").get("text").asString().contains(QUOTE))
            citationId=p.get("id").asString();
        check(!citationId.isEmpty(),"synthetic citation delivered");
        var cites=List.of(Map.of("id",citationId,"quote",QUOTE));
        var fields=new LinkedHashMap<String,Object>();
        fields.put("status","PARTIAL");
        fields.put("blocks",List.of(Map.of("kind","PARAGRAPH","text",QUOTE,"citations",cites),
                Map.of("kind","TABLE","columns",List.of("항목","안내"),"rows",List.of(List.of("접수 내역","확인")),"citations",cites),
                Map.of("kind","LIST","items",List.of(QUOTE),"citations",cites)));
        fields.put("missing",List.of("개별 처리 시점은 확인할 수 없습니다."));
        if(input.path("selections").isEmpty()) {
            var questions=new ArrayList<Object>();
            for(int i=0;i<count;i++)questions.add(Map.of("prompt","확인할 항목 "+(i+1)+"을 선택하시겠어요?","options",List.of("접수 내역","준비 자료")));
            fields.put("questions",questions);
        }
        return fields;
    }

    static void run(ApplicationContext app,DocumentRagLoopback peer,Runnable revoke,Runnable regrant) throws Exception {
        var service=app.getBean(GuidanceSessions.class);
        var db=app.getBean(JdbcTemplate.class);
        var reviewer=SecurityContextHolder.getContext();
        var user=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연").account();
        var security=SecurityContextHolder.createEmptyContext();
        security.setAuthentication(new UsernamePasswordAuthenticationToken(new AccountPrincipal(user.getId(),AccountProvider.NAVER,"fixture"),null,List.of()));
        SecurityContextHolder.setContext(security);
        UUID start=UUID.randomUUID();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        peer.respond(input -> {
            if(!input.has("draft")){
                entered.countDown();
                try {check(release.await(10,TimeUnit.SECONDS),"worker released");}
                catch(InterruptedException e){throw new AssertionError(e);}
            }
            return reply(input,0);
        });
        var worker=Executors.newSingleThreadExecutor();
        try {
            var future=worker.submit(()->{
                SecurityContextHolder.setContext(security);
                try{return service.start(start,QUERY,true);}finally{SecurityContextHolder.clearContext();}
            });
            check(entered.await(90,TimeUnit.SECONDS),"started external work");
            try {
                var pending=service.start(start,QUERY,true);
                check(pending.state()==INITIAL && pending.guide()==null,"duplicate start does not claim worker");
                expect(GuidanceApiException.class,()->service.start(UUID.randomUUID(),QUERY,true,new GuidanceSessions.Replacement(pending.id(),INITIAL)));
                check(db.queryForObject("select count(*) from pg_stat_activity where datname=current_database() and state='idle in transaction'",Integer.class)==0,"no transaction during model wait");
            } finally {release.countDown();}
            var ready=future.get(90,TimeUnit.SECONDS);
            check(ready.state()==READY && ready.guide().blocks().size()==3 && ready.questions().isEmpty(),"first result");
            check(service.view(ready.id()).equals(ready)&&service.start(start,QUERY,true).equals(ready),"read and lost response replay");
            peer.calls(2);
            expect(GuidanceApiException.class,()->service.start(start,QUERY+" 다른 질문",true));
        } finally {release.countDown();worker.shutdownNow();}

        service.end(service.byStartKey(start).id());
        peer.respond(i->reply(i,5));
        var offered=service.start(UUID.randomUUID(),QUERY,true);
        check(offered.state()==CHOOSING && offered.questions().size()==5,"optional set");
        peer.calls(2);
        System.out.printf("VERIFIED guidance wire bytes generation/review=%s output bytes=%s%n",peer.requestBytes,peer.outputBytes);
        var q=offered.questions().getFirst();
        var choice=new GuidanceSessions.Choice(q.id(),q.options().getFirst().id());
        expect(GuidanceApiException.class,()->service.submit(offered.id(),List.of(choice,choice)));
        expect(GuidanceApiException.class,()->service.submit(offered.id(),List.of(new GuidanceSessions.Choice(q.id(),UUID.randomUUID()))));
        var skip=service.skip(offered.id());
        check(skip.state()==READY && skip.guide().equals(offered.guide()) && peer.requests.size()==2,"skip no further calls");
        check(service.skip(offered.id()).equals(skip),"skip replay");

        peer.respond(i->reply(i,1));
        var one=service.start(UUID.randomUUID(),QUERY,true,new GuidanceSessions.Replacement(offered.id(),READY));
        var follow=one.questions().getFirst();
        var selected=new GuidanceSessions.Choice(follow.id(),follow.options().getFirst().id());
        expect(GuidanceApiException.class,()->service.submit(one.id(),List.of(choice)));
        var secondEntered=new CountDownLatch(1);
        var secondRelease=new CountDownLatch(1);
        peer.respond(i->{
            if(!i.has("draft")){
                check(i.get("question").asString().equals(QUERY) && i.get("selections").get(0).get("label").asString().equals("접수 내역"),"restored selection");
                secondEntered.countDown();try {check(secondRelease.await(10,TimeUnit.SECONDS),"release followup");}
                catch(InterruptedException e){throw new AssertionError(e);}
            }
            return reply(i,0);
        });
        var executor=Executors.newSingleThreadExecutor();
        try{
            var future=executor.submit(()->{SecurityContextHolder.setContext(security);
                try{return service.submit(one.id(),List.of(selected));}finally{SecurityContextHolder.clearContext();}});
            check(secondEntered.await(90,TimeUnit.SECONDS),"followup claim");
            try{
                check(service.submit(one.id(),List.of(selected)).state()==FOLLOWUP,"same submission pending");
                expect(GuidanceApiException.class,()->service.skip(one.id()));
            }finally{secondRelease.countDown();}
            var done=future.get(90,TimeUnit.SECONDS);
            check(done.state()==READY && done.questions().isEmpty() && done.guide().blocks().size()==3,"final result");
            check(db.queryForObject("select verified is not null and final_verified is not null from document_guidance_session where id=?",
                    Boolean.class,one.id()),"initial and final persisted");
            check(service.submit(one.id(),List.of(selected)).equals(done) && peer.requests.size()==2,"four total calls, idempotent");
        }finally{secondRelease.countDown();executor.shutdownNow();}

        var account=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연").account();
        var other=SecurityContextHolder.createEmptyContext();
        other.setAuthentication(new UsernamePasswordAuthenticationToken(new AccountPrincipal(account.getId(),AccountProvider.NAVER,"fixture"),null,List.of()));
        SecurityContextHolder.setContext(other);
        try{
            expect(GuidanceApiException.class,()->service.view(one.id()));
            expect(GuidanceApiException.class,()->service.submit(one.id(),List.of(selected)));
            expect(GuidanceApiException.class,()->service.skip(one.id()));
        }finally{SecurityContextHolder.setContext(security);}
        SecurityContextHolder.setContext(other);
        peer.respond(i->reply(i,1));
        var stale=service.start(UUID.randomUUID(),QUERY,true);
        SecurityContextHolder.setContext(reviewer);
        revoke.run();
        SecurityContextHolder.setContext(other);
        check(service.skip(stale.id()).state()==FAILED && peer.requests.size()==2,"stale results withheld");
        SecurityContextHolder.setContext(security);
        check(service.view(one.id()).guide()==null,"previous owner cannot disclose stale result");
        SecurityContextHolder.setContext(reviewer);
        regrant.run();
        SecurityContextHolder.setContext(other);
        UUID key=UUID.randomUUID();
        peer.respond(i->null);
        var failed=service.start(key,QUERY,true);
        check(failed.state()==FAILED && service.start(key,QUERY,true).equals(failed) && peer.requests.size()==1,"unknown outcome not retried");
        SecurityContextHolder.setContext(security);
        db.update("update document_guidance_session set retain_until=now()-interval '1 second' where id=?",offered.id());
        check(service.view(offered.id()).state()==EXPIRED && service.submit(offered.id(),List.of(choice)).state()==EXPIRED,"expired");
        check(db.queryForObject("select verified is null and question is null from document_guidance_session where id=?",Boolean.class,offered.id()),"expired payload removed");
        SecurityContextHolder.setContext(reviewer);
        System.out.println("VERIFIED guidance three paths, ownership, expiry, replay, competing requests, disclosure and transport failure");
    }
}
