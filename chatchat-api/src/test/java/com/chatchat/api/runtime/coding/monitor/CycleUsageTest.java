package com.chatchat.api.runtime.coding.monitor;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;

class CycleUsageTest {
    private final CycleUsage cycles=new CycleUsage();
    private void call(int i,String tool,String input,String mode){
        var e=Map.<String,Object>of("toolCallId","call"+i,"sessionId","s","tool",tool,
                "argumentSha256",input,"nativeOccurredAt",Instant.ofEpochSecond(i).toString(),
                "sqlComputation",mode,"resultSha256","same");
        cycles.observe("v","tool.started",e);
        cycles.observe("v","tool.completed",e);
    }

    @Test void countsOnlyRepeatedPeriodsUsingNativeTimeEvenWithDelayedMetering(){
        for(int i=1;i<=6;i++)call(i,i%2==0?"read":"runtime_python_analysis_query","x"+i%2,"reused");
        for(int i=1;i<=6;i++)cycles.observe("v","model.request.completed",Map.of("sessionId","s",
                "nativeOccurredAt",Instant.ofEpochSecond(i).toString(),"usage",Map.of("inputTokens",10,"outputTokens",1)));
        var totals=new HashMap<String,Long>();
        cycles.addTo(totals);
        assertEquals(Map.of("repeatCycles",2L,"cycleCalls",4L,"cycleMs",4000L,"cycleTokens",44L),totals);
    }

    @Test void freshComputationAndMissingIdentityDoNotCount(){
        for(int i=1;i<=5;i++)call(i,"runtime_python_analysis_query","x",i==3?"computed":"reused");
        for(int i=6;i<=9;i++)call(i,"read","","");
        var totals=new HashMap<String,Long>();
        cycles.addTo(totals);
        assertTrue(totals.isEmpty());
    }
}
