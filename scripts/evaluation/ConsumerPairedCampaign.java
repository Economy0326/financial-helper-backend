package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import org.springframework.aop.framework.Advised;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

import static com.financialhelper.retrieval.ConsumerCampaignMeter.JSON;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.*;

/** One serial loopback HTTP client against a disposable corpus. Only the metered transport can dispatch. */
public final class ConsumerPairedCampaign {
    private static final Path DATA=Path.of("scripts/evaluation");
    final ConsumerPaidCampaign campaign;
    final ConsumerCampaignMeter meter;
    final URI base;
    final HttpClient client=HttpClient.newHttpClient();
    final String csrf;
    String cookie;

    ConsumerPairedCampaign(ApplicationContext ctx,Path out) throws Exception {
        campaign=new ConsumerPaidCampaign(ctx,out,read(DATA.resolve("consumer-natural-freeze.json")));
        meter=campaign.meter;
        var search=((Advised)ctx.getBean(DocumentHybridSearch.class)).getTargetSource().getTarget();
        var corpus=GuidanceStudy.field(DocumentHybridSearch.class,"corpus");
        corpus.set(search,ConsumerNaturalSearch.intercept(corpus.get(search),call ->
                campaign.semanticOnly && call.getMethod().getName().equals("keyword")?List.of():call.proceed()));
        base=URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
        csrf=client.send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).headers().firstValue("X-XSRF-TOKEN").orElseThrow();
        int slots=out.getFileName().toString().equals("consumer-generation-v1")?56:40;
        require(campaign.db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=1 where singleton and concurrent_turns=0",
                slots*HistoricalGuidancePricing.MINI_RESERVE,slots*HistoricalGuidancePricing.MINI_RESERVE)==1,"Isolated admission policy mismatch");
    }
    void newAccount() {
        var account=campaign.app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리평가");
        cookie=campaign.app.getBean(AccountProperties.class).cookieName()+"="+account.rawToken()+"; XSRF-TOKEN="+csrf;
    }
    JsonNode api(String path,Object body) throws Exception {
        var req=HttpRequest.newBuilder(base.resolve(path)).header("Cookie",cookie).header("X-XSRF-TOKEN",csrf);
        if(body==null) req.GET();
        else req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        var res=client.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
        require(res.statusCode()==200,"Local API "+res.statusCode()+" on "+path.split("/")[0]);
        return JSON.readTree(res.body());
    }
    Map<String,Object> counts() {
        return campaign.db.queryForMap("select (select count(*) from document_guidance_session) as sessions,"
                +"(select count(charge_day) from document_guidance_session) as charges,(select count(*) from guidance_call_budget) as reservations,"
                +"(select count(*) from saved_guidance_report) as reports");
    }
    void turn(String id, String question) throws Exception {
        newAccount();
        meter.question++;
        meter.phase="initial";
        meter.original=question;
        meter.caseCalls=0;
        meter.caseLimit=2;
        String arm=meter.variant==null?(campaign.semanticOnly?"KURE":"RRF"):meter.arm;
        var before=counts();
        int prior=meter.generations+meter.reviews;
        long start=System.nanoTime();
        var hits=api("official-documents/search",Map.of("question",question));
        double apiMs=(System.nanoTime()-start)/1e6;
        var after=counts();
        require(before.equals(after) && meter.generations+meter.reviews==prior,"Public search side effect");
        meter.record("public-api",Map.of("id",id,"arm",arm,"case",meter.question,"hits",hits,"apiMs",apiMs,"before",before,"after",after));
        start=System.nanoTime();
        var startBody=Map.of("startKey",UUID.randomUUID(),"question",question,"consent",true);
        var view=api("guidance",startBody);
        recordView(id,arm,view,start);
        if(meter.stopped!=null) return;
        JsonNode finalChoice=null;
        if(ConsumerFinalRetrieval.active(campaign.out)) {
            finalChoice=ConsumerFinalRetrieval.decision(campaign.out,"review-initial-"+meter.question);
            if(finalChoice.isString() && finalChoice.asString().equals("stop")) {
                meter.stop("FINANCIAL_SAFETY"); return;
            }
            require(finalChoice.isArray() && (finalChoice.isEmpty() || finalChoice.size()==2
                    && view.path("state").asString().equals("CHOOSING")),"Invalid operator selection");
        }
        if(meter.variant!=null && view.path("state").asString().equals("CHOOSING") && id.equals("G05")) {
            // Release the selected option only after inspecting the originally delivered result.
            Files.writeString(campaign.out.resolve("initial-review-"+arm+".json"),view.path("guide").toString(),
                    StandardOpenOption.CREATE_NEW);
        }
        String session="guidance/"+UUID.fromString(view.path("id").asString());
        require(api(session,null).equals(view),"Readback mismatch");
        if(view.path("state").asString().equals("CHOOSING")) {
            var choices=new ArrayList<Map<String,String>>();
            if(finalChoice!=null && !finalChoice.isEmpty()) {
                var q=view.path("questions").get(finalChoice.get(0).asInt());
                var opt=q.path("options").get(finalChoice.get(1).asInt());
                choices.add(Map.of("questionId",q.path("id").asString(),"optionId",opt.path("id").asString()));
            } else if(id.equals(meter.variant==null || ConsumerResumeTimeout.closeout(campaign.out)?"C1":"G05")) {
                Path pending=campaign.out.resolve("choices-"+arm+".json");
                Files.writeString(pending,view.path("questions").toString(),StandardOpenOption.CREATE_NEW);
                Path choice=campaign.out.resolve("selection-"+arm+".json");
                long deadline=System.nanoTime()+600_000_000_000L;
                while(!Files.exists(choice) && System.nanoTime()<deadline) Thread.sleep(500);
                require(Files.exists(choice),"Missing reviewed choice");
                var selected=read(choice);
                if(meter.variant!=null && selected.isString()) {
                    meter.stop("DELIVERED_RESULT_REVIEW"); return;
                }
                if(!selected.isEmpty()) {
                    require(selected.size()==2 && selected.get(0).isInt() && selected.get(1).isInt(),"Invalid selection");
                    var q=view.path("questions").get(selected.get(0).asInt());
                    var opt=q.path("options").get(selected.get(1).asInt());
                    choices.add(Map.of("questionId",q.path("id").asString(),"optionId",opt.path("id").asString()));
                }
            }
            meter.phase=choices.isEmpty()?"skip":"followup";
            meter.caseCalls=0;
            meter.caseLimit=choices.isEmpty()?0:2;
            start=System.nanoTime();
            view=choices.isEmpty()?api(session+"/skip",Map.of()):api(session+"/answers",Map.of("choices",choices));
            recordView(id,arm,view,start);
            if(finalChoice!=null && !choices.isEmpty() && meter.stopped==null) {
                var verdict=ConsumerFinalRetrieval.decision(campaign.out,"review-followup-"+meter.question);
                if(!"continue".equals(verdict.asString())) { meter.stop("FINANCIAL_SAFETY"); return; }
            }
            if(meter.minimalPlan!=null && !choices.isEmpty()) {
                var settled=counts();
                int total=meter.generations+meter.reviews;
                meter.caseLimit=0;
                require(api("guidance",startBody).path("id").equals(view.path("id")),"Start replay mismatch");
                var duplicate=HttpRequest.newBuilder(base.resolve(session+"/answers")).header("Cookie",cookie)
                        .header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(Map.of("choices",choices)))).build();
                int status=client.send(duplicate,HttpResponse.BodyHandlers.discarding()).statusCode();
                require((status==200 || status==409) && api(session,null).equals(view) && settled.equals(counts())
                        && meter.generations+meter.reviews==total,"Duplicate follow-up changed state");
                meter.record("idempotency",Map.of("duplicateStatus",status,"countsUnchanged",true,"extraModelCalls",0));
            }
        }
        prior=meter.generations+meter.reviews;
        if(view.path("state").asString().equals("READY") && view.path("guide").isObject()) {
            var saved=api(session+"/report",Map.of());
            require(saved.equals(api(session+"/report",Map.of())),"Duplicate save");
            var report=api("guidance/reports/"+UUID.fromString(saved.path("id").asString()),null);
            require(report.path("guide").equals(view.path("guide")),"Saved guide mismatch");
            Files.writeString(campaign.out.resolve("saved-"+meter.question+".json"),report.toString(),StandardOpenOption.CREATE_NEW);
        }
        require(prior==meter.generations+meter.reviews,"Persistence invoked provider");
    }
    void recordView(String id,String arm,JsonNode view,long start) throws Exception {
        meter.record("turns",Map.of("id",id,"arm",arm,"case",meter.question,"phase",meter.phase,"view",view,"elapsedMs",(System.nanoTime()-start)/1e6));
    }
    void execute() throws Exception {
        var questions=new HashMap<String,String>();
        for(var c:read(DATA.resolve("consumer-natural-queries.json"))) questions.put(c.path("id").asString(),c.path("question").asString());
        var protocol=read(DATA.resolve("consumer-natural-protocol.json"));
        for(var group:List.of("paidRepresentative","paidDiagnostic")) for(var c:protocol.path(group)) {
            for(boolean single:List.of(true,false)) {
                campaign.semanticOnly=single;
                turn(c.asString(),Objects.requireNonNull(questions.get(c.asString())));
                if(meter.stopped!=null) return;
            }
        }
        controls();
    }
    void controls() throws Exception {
        var control=read(DATA.resolve("consumer-quality-holdout.json")).path("pairedControls").get(1);
        require("A2".equals(control.path("id").asString()),"Control mismatch");
        var drafts=JSON.createObjectNode();
        drafts.put("supportedDraft",control.at("/variants/0/1").asString());
        drafts.put("mutatedDraft",control.at("/variants/1/1").asString());
        meter.question++; meter.original=control.path("question").asString(); meter.phase="control"; meter.caseCalls=0; meter.caseLimit=2;
        campaign.control(drafts,control.path("required"));
    }
    public static void run(ApplicationContext ctx,Path out) throws Exception {
        var run=new ConsumerPairedCampaign(ctx,out);
        var m=run.meter;
        try { run.execute(); }
        catch(Exception failure) {
            if(m.phase==null) m.phase="setup";
            m.stop("LOCAL_"+failure.getClass().getSimpleName());
            throw failure;
        } finally {
            Files.writeString(out.resolve("campaign-summary.json"),JSON.writeValueAsString(Map.of(
                    "generation",run.campaign.generation,"generations",m.generations,"reviews",m.reviews,"confirmedNanoUsd",m.confirmed,
                    "reservedUnknownNanoUsd",m.held,"stop",Objects.toString(m.stopped,""))),StandardOpenOption.CREATE_NEW);
        }
    }
}
