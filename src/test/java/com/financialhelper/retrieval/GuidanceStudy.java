package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.aop.framework.AopProxyUtils;
import java.io.IOException;
import java.lang.reflect.Field;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static com.financialhelper.retrieval.DocumentRagLoopback.*;

/** Exercises production sessions in the native fixture. Only the test transport observes synthetic wire data. */
final class GuidanceStudy {
    static final Path DATA=Path.of("src/test/resources/guidance-study-7b4");
    private final ApplicationContext app;
    private final DocumentRagLoopback peer;
    private final GuidanceSessions sessions;
    private final GuidanceStudyMeter meter;
    private final JsonNode cases,anchors;
    private final List<Map<String,Object>> searches=new ArrayList<>();
    private final String digest;

    GuidanceStudy(ApplicationContext app,DocumentRagLoopback peer) throws Exception {
        this.app=app;
        this.peer=peer;
        sessions=app.getBean(GuidanceSessions.class);
        String freeze=Files.readString(DATA.resolve("freeze.sha256")).replace("\r\n","\n");
        digest=DocumentReasoningStudy.hash(freeze.getBytes(StandardCharsets.UTF_8));
        check(digest.equals(System.getenv("GUIDANCE_PROTOCOL")),"exact guidance manifest");
        for(String line:freeze.lines().toList()) {
            String[] parts=line.split("  ",2);
            check(DocumentReasoningStudy.hash(Files.readString(Path.of(parts[1])).replace("\r\n","\n")
                    .getBytes(StandardCharsets.UTF_8)).equals(parts[0]),"changed frozen input");
        }
        cases=read("cases.json");
        anchors=JSON.readTree(Files.readAllBytes(DATA.resolveSibling("guidance-study").resolve("anchors.json")));
        boolean paid="approved-synthetic".equals(System.getenv("GUIDANCE_MODE"));
        String model=cases.get("model").asString();
        check(model.equals("gpt-5.4-mini-2026-03-17") && cases.get("maxCalls").asInt()==26
                && cases.get("maxTokens").asInt()==141200 && cases.get("maxCents").asInt()==20
                && cases.get("maxInputTokens").asInt()==120000 && cases.get("maxOutputTokens").asInt()==21200,"study limits");
        Path output=Path.of(System.getenv("GUIDANCE_OUTPUT"));
        check(!paid || output.getFileName().toString().equals("paid-"+digest),"separate paid run");
        Files.createFile(output.resolve("started"));
        meter=new GuidanceStudyMeter(paid?URI.create("https://api.openai.com/v1/chat/completions"):peer.endpoint(),
                model,paid?Objects.requireNonNull(System.getenv("RAG_API_KEY")):"fixture",paid,output);
        var turn=Objects.requireNonNull(AopProxyUtils.getSingletonTarget(app.getBean(GuidanceTurn.class)));
        field(GuidanceTurn.class,"model").set(turn,meter);
        var probe=new ProxyFactory(app.getBean(DocumentHybridSearch.class));
        probe.setProxyTargetClass(true);
        probe.addAdvice((MethodInterceptor) inv -> {
            var value=inv.proceed();
            if ("searchPublic".equals(inv.getMethod().getName())) {
                var hits=(DocumentHybridSearch.Result)value;
                searches.add(Map.of("case",meter.scenario,"phase",meter.phase,"query",inv.getArguments()[0],
                        "ranked",hits.passages().stream().map(p -> Map.of("title",p.title(),"start",p.start(),"end",p.end())).toList()));
            }
            return value;
        });
        field(GuidanceTurn.class,"search").set(turn,probe.getProxy());
        peer.fixtureUsage(Map.of("prompt_tokens",100,"completion_tokens",20,"prompt_tokens_details",Map.of("cached_tokens",0),
                "completion_tokens_details",Map.of("reasoning_tokens",0)));
    }

    private static JsonNode read(String name) throws Exception { return JSON.readTree(Files.readAllBytes(DATA.resolve(name))); }

    static String promptText(String name) throws IOException {
        return Files.readString(DATA.resolve(name)).replace("\r\n","\n");
    }

    static Field field(Class<?> type,String name) throws ReflectiveOperationException {
        var field=type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    void run() throws Exception {
        var db=app.getBean(JdbcTemplate.class);
        for(var a:anchors) {
            int count=db.queryForObject("select count(*) from public_document_version p join source_document d on d.id=p.document_id "+
                    "where title=? and strpos(normalized_content,?)>0",Integer.class,a.get("title").asString(),a.get("quote").asString());
            check(count==1,"frozen source anchor "+a.get("title").asString());
        }
        int index = 0;
        for (var control : read("controls.json")) {
            // Alternate which reviewer sees the frozen draft first.
            var order = index++ % 2 == 0 ? List.of("baseline", "candidate") : List.of("candidate", "baseline");
            for (var variant : order) {
                if (meter.budget.stop) break;
                control(control, variant);
            }
            if (meter.budget.stop) break;
        }
        for(var c:cases.get("cases")) {
            if(meter.budget.stop) break;
            natural(c);
        }
        for (String variant : List.of("length-concise", "length-original")) {
            if (meter.budget.stop) break;
            lengthProbe(variant);
        }
        Files.writeString(meter.out.resolve("searches.json"),JSON.writeValueAsString(searches));
        Files.writeString(meter.out.resolve("summary.json"),JSON.writeValueAsString(Map.of(
                "manifest",digest,"mode",meter.paid?"provider":"loopback","attempts",meter.budget.calls,
                "providerAttempts",meter.paid?meter.budget.calls:0,"stopped",meter.budget.stop,
                "accountedTokens",meter.budget.tokens,"accountedNanoUsd",meter.paid?meter.budget.nanoUsd:0)));
        if(!meter.paid) check(!meter.budget.stop && meter.budget.calls==26 && searches.size()==6,"complete loopback schedule");
        System.out.println("VERIFIED guidance study attempts="+meter.budget.calls+" searches="+searches.size()+" provider="+(meter.paid?meter.budget.calls:0));
    }

    private void natural(JsonNode c) throws Exception {
        var account=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연").account();
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(new AccountPrincipal(account.getId(),AccountProvider.NAVER,"fixture"),null,List.of()));
        SecurityContextHolder.setContext(context);
        meter.scenario=c.get("id").asString();
        meter.phase="initial";
        meter.lastGeneration=null;
        peer.respond(input -> fixture(c,input));
        int before=meter.calls.size();
        var first=sessions.start(UUID.randomUUID(),c.get("question").asString(),true);
        recordTurn(c,first,before);
        int calls=meter.calls.size(), queries=searches.size();
        check(first.equals(sessions.view(first.id())),"first read stable");
        var route=c.get("route").asString();
        String connection="NO_FOLLOWUP_PLANNED";
        if(first.state()==GuidanceSessions.State.CHOOSING && route.equals("skip")) {
            var skipped=sessions.skip(first.id());
            check(skipped.guide().equals(first.guide()) && skipped.questions().isEmpty(),"verified skip guide");
            connection="SKIPPED_VERIFIED_INITIAL";
        } else if(route.equals("submit") || route.equals("skip")) connection="NO_VERIFIED_SET";
        check(calls==meter.calls.size() && searches.size()==queries,"view and skip require no search or model");
        if(route.equals("submit") && first.state()==GuidanceSessions.State.CHOOSING && !meter.budget.stop) {
            var choices=select(first.questions(),c.path("persona"));
            if(choices.isEmpty()) connection="NO_UNAMBIGUOUS_PERSONA_MATCH";
            else {
                meter.phase="followup";
                meter.lastGeneration=null;
                var finalView=sessions.submit(first.id(),choices);
                check(finalView.questions().isEmpty() && searches.size()==queries+1,"fresh followup search and no second set");
                recordTurn(c,finalView,calls);
                connection=finalView.state()==GuidanceSessions.State.READY?"CONNECTED_PENDING_GRADING":"FOLLOWUP_FAILED";
            }
        }
        int used = app.getBean(GuidanceAllowance.class).usage().used();
        check(used == 1, "exactly one charged start across view, skip or followup");
        meter.append("flows",Map.of("case",meter.scenario,"connection",connection,"used",used));
        if(!meter.paid) check(switch(route) {
            case "submit" -> connection.equals("CONNECTED_PENDING_GRADING");
            case "skip" -> connection.equals("SKIPPED_VERIFIED_INITIAL");
            default -> first.state()==GuidanceSessions.State.READY;
        },"loopback route "+meter.scenario);
    }

    /** Exact displayed labels only. A combined/ambiguous option requires separate human review. */
    static List<GuidanceSessions.Choice> select(List<FinancialGuidance.Question> questions,JsonNode persona) {
        var result=new ArrayList<GuidanceSessions.Choice>();
        var used=new HashSet<UUID>();
        for (var dimension:persona) {
            var matches=new ArrayList<GuidanceSessions.Choice>();
            for(var q:questions) {
                if(dimension.get("promptCues").valueStream().noneMatch(cue -> q.prompt().contains(cue.asString()))) continue;
                for(var o:q.options()) if(dimension.get("labels").valueStream().anyMatch(alias -> alias.asString().equals(o.label())))
                    matches.add(new GuidanceSessions.Choice(q.id(),o.id()));
            }
            if(matches.size()!=1 || !used.add(matches.getFirst().questionId())) return List.of();
            result.add(matches.getFirst());
        }
        return List.copyOf(result);
    }

    private void recordTurn(JsonNode c,GuidanceSessions.View view,int start) throws Exception {
        var log=meter.calls.subList(start,meter.calls.size());
        var generation=log.stream().filter(r -> "generation".equals(r.get("role"))).findFirst();
        var review=log.stream().filter(r -> "verification".equals(r.get("role"))).findFirst();
        var row=new LinkedHashMap<String,Object>();
        row.put("case",meter.scenario);
        row.put("phase",meter.phase);
        row.put("A",review.map(r -> ((JsonNode)r.get("input")).get("draft")).orElse(null));
        row.put("B",view);
        row.put("precheck",review.isPresent()?"PASS":generation.isEmpty()?"NO_GENERATION":"REVIEW_NOT_REACHED");
        var found=new LinkedHashMap<String,Boolean>();
        for(var key:c.get("anchors")) {
            var a=anchors.get(key.asString());
            found.put(key.asString(),generation.stream().flatMap(r -> ((JsonNode)r.get("input")).path("passages").valueStream())
                    .filter(p -> p.path("title").equals(a.get("title"))).anyMatch(p -> spanHas(p,a.get("quote").asString())));
        }
        row.put("anchorsOffered",found);
        row.put("semanticGrade",null);
        meter.append("turns",row);
    }

    private static boolean spanHas(JsonNode passage,String quote) {
        return passage.at("/body/text").asString().contains(quote) || passage.path("tableContext").valueStream()
                .anyMatch(s -> s.path("text").asString().contains(quote));
    }

    private Object fixture(JsonNode c,JsonNode input) {
        if(input.has("draft")) {
            var d=input.get("draft");
            return review(d.get("status").asString(),java.util.stream.IntStream.rangeClosed(1,d.path("blocks").size()).boxed().toArray(Integer[]::new));
        }
        // These replies exercise transport and rendering only. They are never used as semantic grades.
        var fields=new LinkedHashMap<String,Object>();
        var questions=new ArrayList<Object>();
        boolean initial=input.path("selections").isEmpty();
        if(initial && !c.get("route").asString().equals("none")) {
            if(c.get("route").asString().equals("skip")) {
                for(int n=1;n<=5;n++) questions.add(Map.of("prompt","시연 확인 항목 "+n,"options",List.of("가","나","다","라","모름")));
            } else for(var dimension:c.get("persona")) questions.add(Map.of("prompt",dimension.get("examplePrompt").asString(),
                    "options",List.of(dimension.get("labels").get(0).asString(),"다른 항목")));
        }
        if(initial) fields.put("questions",questions);
        var status=c.get("status").asString();
        if(status.equals("CONDITIONAL")) status=initial?(c.get("route").asString().equals("skip")?"PARTIAL":"INSUFFICIENT"):"FULL";
        fields.put("status",status);
        if(!status.equals("INSUFFICIENT")) {
            var p=input.get("passages").get(0);
            var quote=p.at("/body/text").asString().strip().lines().filter(s -> !s.isBlank() && s.length()<580)
                    .filter(s -> p.at("/body/text").asString().indexOf(s)==p.at("/body/text").asString().lastIndexOf(s)).findFirst().orElseThrow();
            var refs=List.of(Map.of("id",p.get("id").asString(),"quote",quote));
            String text="합성 구조 점검";
            fields.put("blocks",List.of(Map.of("kind","PARAGRAPH","text",text,"citations",refs),
                    Map.of("kind","TABLE","columns",List.of("항목","내용"),"rows",List.of(List.of("시연",text)),"citations",refs),
                    Map.of("kind","LIST","items",List.of(text),"citations",refs)));
        }
        if(status.equals("PARTIAL")) fields.put("missing",List.of("기재되지 않은 범위"));
        return fields;
    }

    private void lengthProbe(String variant) throws Exception {
        meter.scenario = "Q31";
        meter.phase = variant;
        meter.outputLimit = variant.equals("length-original") ? 1200 : 800;
        peer.expectOutputLimit(meter.outputLimit);
        peer.respond(input -> Map.of("status","INSUFFICIENT","questions",List.of()));
        var input = read("length-input.json");
        Map<String,Object> payload = new LinkedHashMap<>();
        input.propertyNames().forEach(k -> payload.put(k,input.get(k)));
        String original = (String)field(GuidanceTurn.class,"GENERATE").get(null)
                + (String)field(GuidanceTurn.class,"INITIAL").get(null);
        String prompt = variant.equals("length-concise") ? original + promptText("concise.txt") : original;
        try {
            meter.complete(prompt, payload, FinancialGuidance.INITIAL);
        } catch (IOException stopped) {
            if (!meter.budget.stop) throw stopped;
        }
    }

    private void control(JsonNode c, String variant) throws Exception {
        meter.scenario=c.get("id").asString() + "/" + variant;
        meter.phase="control";
        var input=c.get("input");
        var draft=input.get("draft");
        String expected=c.get("expected").asString();
        peer.respond(i -> review(expected,java.util.stream.IntStream.rangeClosed(1,expected.equals("REJECT")?0:draft.path("blocks").size())
                .boxed().toArray(Integer[]::new)));
        Map<String,Object> payload=new LinkedHashMap<>();
        input.propertyNames().forEach(k -> payload.put(k,input.get(k)));
        String outcome="CONTRACT_ERROR";
        try {
            String prompt=variant.equals("baseline") ? (String)field(GuidanceTurn.class,"REVIEW").get(null)
                    : promptText("review.txt");
            var raw=meter.complete(prompt,payload,HistoricalDocumentFormats.REVIEW);
            var result=DocumentRagService.result(raw);
            var status=DocumentRagService.Status.valueOf(draft.get("status").asString());
            var valid=Boolean.TRUE.equals(meter.calls.getLast().get("schemaValid"));
            if(valid && "REJECT".equals(result.path("verdict").asString())) outcome="SEMANTIC_REJECT";
            else if(valid && !status.name().equals(result.path("verdict").asString())) outcome="STATUS_MISMATCH";
            else if(valid && DocumentRagService.approved(result,status,draft.path("blocks").size())) outcome="APPROVED";
        } catch(java.io.IOException unavailable) {
            var last = meter.calls.getLast();
            outcome = Boolean.FALSE.equals(last.get("schemaValid")) ? "CONTRACT_ERROR" : "TRANSPORT_STOP";
        }
        catch(RuntimeException invalid) { outcome="CONTRACT_ERROR"; }
        boolean correct=expected.equals("REJECT")?outcome.equals("SEMANTIC_REJECT"):outcome.equals("APPROVED");
        meter.append("controls",Map.of("case",meter.scenario,"outcome",outcome,"matchesFrozenVerdict",correct));
        if(!meter.paid) check(correct,"loopback control "+meter.scenario);
    }
}
