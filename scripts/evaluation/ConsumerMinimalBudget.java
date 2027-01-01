package com.financialhelper.retrieval;

import java.util.*;

/** Separate nano-USD ledger for the pinned review, initial and follow-up experiments. */
final class ConsumerMinimalBudget {
    static final long TOTAL = 237_582_500;
    private final Map<String,Long> spent = new HashMap<>();
    private final Set<String> sent = new HashSet<>();
    static String group(String phase) {
        return switch (phase) {
            case "initial", "followup" -> phase;
            case "normal", "applicability", "temporal", "procedure" -> "reviews";
            default -> throw new IllegalArgumentException("Unapproved phase");
        };
    }
    static boolean fits(String group, long used, long total, long reserve) {
        long limit = switch(group) {
            case "reviews" -> 70_000_000L;
            case "initial" -> 77_582_500L;
            case "followup" -> 90_000_000L;
            default -> 0L;
        };
        return reserve>0 && used+reserve<=limit && total+reserve<=TOTAL;
    }
    boolean admit(String phase, boolean review, long total, long held, long reserve) {
        String group=group(phase);
        String slot=phase+"/"+review;
        return (review || !group.equals("reviews")) && held==0 && sent.size()<8
                && fits(group,spent.getOrDefault(group,0L),total,reserve) && sent.add(slot);
    }
    void settle(String phase,long actual) { spent.merge(group(phase),actual,Long::sum); }
    static void check() {
        for(var row:Map.of("reviews",70_000_000L,"initial",77_582_500L,"followup",90_000_000L).entrySet()){
            long limit=row.getValue();
            if (!fits(row.getKey(),0,0,limit) || fits(row.getKey(),1,0,limit)
                    || fits(row.getKey(),0,TOTAL-limit+1,limit)) throw new AssertionError();
        }
        var meter=new ConsumerMinimalBudget();
        if(meter.admit("normal",false,0,0,1) || meter.admit("normal",true,0,1,1)
                || !meter.admit("normal",true,0,0,1) || meter.admit("normal",true,0,0,1))
            throw new AssertionError();
        var run=new ConsumerMinimalBudget();
        long total=0;
        for(String phase:List.of("normal","applicability","temporal","procedure","initial","followup")) {
            boolean diagnostic=group(phase).equals("reviews");
            if(!diagnostic) {
                long maximum=phase.equals("initial")?60_482_500L:63_000_000L;
                if(!run.admit(phase,false,total,0,maximum)) throw new AssertionError();
                run.settle(phase,maximum);
                total+=maximum;
            }
            if(!run.admit(phase,true,total,0,17_100_000L)) throw new AssertionError();
            run.settle(phase,17_100_000L);
            total+=17_100_000L;
        }
        if(run.admit("followup",true,total,0,1)) throw new AssertionError();
    }
    public static void main(String[] args) { check(); }
}
