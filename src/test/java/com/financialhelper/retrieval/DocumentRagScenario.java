package com.financialhelper.retrieval;

import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.function.Function;

import static com.financialhelper.retrieval.DocumentRagLoopback.*;
import static com.financialhelper.retrieval.DocumentRagService.Status.*;

/** Invoked only after the native harness proves the disposable cluster identity. */
final class DocumentRagScenario {
    private final DocumentRagService service;
    private final DocumentHybridSearch search;
    private final GuidanceSessions guidance;
    private final DocumentRagLoopback peer;
    private final Map<UUID,String> labels;
    private int calls;
    private static final String QUESTION="솔다리 시연지원에서 접수 내역은 어떻게 하나요?";
    private static final String QUOTE="접수 내역을 확인합니다.";
    private static final String EXTRA=" 수수료는 얼마인가요?";
    DocumentRagScenario(ApplicationContext app,DocumentRagLoopback peer,Map<UUID,String> labels) {
        service=app.getBean(DocumentRagService.class);
        search=app.getBean(DocumentHybridSearch.class);
        guidance=app.getBean(GuidanceSessions.class);
        this.peer=peer;
        this.labels=labels;
    }
    private static Object grounded(JsonNode input, boolean partial) {
        for (var p:input.get("passages")) {
            if (p.get("body").get("text").asString().contains(QUOTE)) {
                return draft(partial?"PARTIAL":"FULL",List.of(point(p.get("id").asString(),QUOTE,"접수 내역을 확인하세요.")),
                        partial?List.of(EXTRA.strip()):List.of(),"");
            }
        }
        throw new AssertionError("required original passage was not offered");
    }
    private DocumentRagService.Answer runCase(String name,String previous,String question,
            DocumentRagService.Status expected,int count,Function<JsonNode,Object> script) {
        peer.respond(script);
        var out=service.answer(new DocumentRagService.Request(previous,question,true));
        peer.calls(count);
        check(out.status()==expected,name+" returned "+out.status());
        int evidence=count==0?0:peer.requests.getFirst().get("passages").size();
        int citations=out.points().stream().mapToInt(p->p.citations().size()).sum();
        calls+=count;
        System.out.printf("VERIFIED %s %s offered=%d http=%d citations=%d reviewed=%b%n",
                name,out.status(),evidence,count,citations,out.reviewed());
        return out;
    }
    void run(String cases,Runnable revoke,Runnable replace,Runnable regrant,Runnable restrict) {
        int n=0;
        for (String line:cases.lines().skip(1).toList()) {
            String[] row=line.split("\t");
            var reference=search.search(row[1],5);
            var ids=new LinkedHashSet<String>();
            // This replay tests delivery, independent of the stub's deliberately fixed answer.
            runCase("delivery-"+(++n),null,row[1],INSUFFICIENT,2,input->{
                for(var p:input.get("passages")) {
                    var source=reference.passages().get(p.get("rank").asInt()-1);
                    check(source.body().equals(p.get("body").get("text").asString()) &&
                            source.start()==p.get("body").get("start").asInt(),"rank/body/offset");
                    ids.add(labels.get(source.chunkId()));
                }
                return input.has("draft")?review("INSUFFICIENT"):draft("INSUFFICIENT",List.of(),List.of(),"");
            });
            var expected=new LinkedHashSet<>(List.of(row[2].split(",")));
            if(expected.remove("-")) expected.clear();
            var raw=reference.passages().stream().map(p->labels.get(p.chunkId())).toList();
            var absent=new LinkedHashSet<>(expected);
            absent.removeAll(raw);
            expected.retainAll(raw);
            expected.removeAll(ids);
            System.out.printf("VERIFIED delivery-%d KURE=%d FTS=%d RRF=%s sent=%s missingFromRRF=%s lostAtInput=%s%n",
                    n,reference.semantic().size(),reference.keyword().size(),raw,ids,absent,expected);
        }
        var full=runCase("full",null,QUESTION,FULL,2,i->i.has("draft")?review("FULL",1):grounded(i,false));
        var citation=full.points().getFirst().citations().getFirst();
        check(labels.get(citation.chunkId()).equals("01:1") && citation.quote().equals(QUOTE)
                && citation.url().endsWith("/01-bridge"),"server citation");
        runCase("partial",null,QUESTION+EXTRA,PARTIAL,2,i->i.has("draft")?
                review("PARTIAL",1):grounded(i,true));
        String original="이 상품의 접수 내역은 어떻게 하나요?", follow="솔다리 시연지원이요.";
        runCase("clarify",null,original,CLARIFICATION,2,i->i.has("draft")?review("CLARIFICATION"):
                draft("CLARIFICATION",List.of(),List.of(),"어떤 상품의 접수 내역을 확인하시나요?"));
        runCase("followup",original,follow,FULL,2,i->{
            check(i.get("previousUserQuestion").asString().equals(original) && i.get("question").asString().equals(follow),"turns");
            return i.has("draft")?review("FULL",1):grounded(i,false);
        });
        runCase("unrelated",null,"목성의 위성은 몇 개인가요?",INVALID_RESPONSE,2,i->{
            if(i.has("draft")) return review("REJECT");
            var p=i.get("passages").get(0);
            String quote=p.get("body").get("text").asString().lines().filter(s->!s.isBlank()).findFirst().orElseThrow();
            return draft("FULL",List.of(point(p.get("id").asString(),quote,"위성에 대한 답입니다.")),List.of(),"");
        });
        runCase("withdraw-after-generation",null,QUESTION,STALE,1,i->{
            Object draft=grounded(i,false);
            revoke.run();
            return draft;
        });
        regrant.run();
        restrict.run();
        for (String q:List.of(QUESTION,"모래항에서 우대 대상의 한도는 얼마인가요?")) {
            var raw=search.search(q,5);
            check(raw.passages().stream().anyMatch(p->p.url().endsWith(q.equals(QUESTION)?"/01-bridge":"/02-harbor")),"restricted hit");
            boolean any=raw.passages().stream().anyMatch(p->!p.url().endsWith("/01-bridge") && !p.url().endsWith("/02-harbor"));
            runCase("restricted-both-calls",null,q,any?INSUFFICIENT:BLOCKED,any?2:0,i->{
                for(var p:i.get("passages")) check(!Set.of("모래항 시연보증","솔다리 시연지원").contains(p.get("title").asString()),"restricted document sent");
                return i.has("draft")?review("INSUFFICIENT"):draft("INSUFFICIENT",List.of(),List.of(),"");
            });
        }
        regrant.run();
        GuidanceSessionScenario.checkReplacement(guidance,peer,() -> runCase("replace-during-review",null,QUESTION,STALE,2,i->{
            if (!i.has("draft")) return grounded(i,false);
            replace.run();
            return review("FULL",1);
        }));
        System.out.println("VERIFIED native loopback HTTP total="+calls+" provider=0");
    }
}
