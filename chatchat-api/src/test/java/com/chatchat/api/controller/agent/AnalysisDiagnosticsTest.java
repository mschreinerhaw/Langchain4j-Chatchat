package com.chatchat.api.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisDiagnosticsTest {
    private final ObjectMapper json=new ObjectMapper();
    @Test void scopeAndProgress() {
        var event=json.createObjectNode().put("kind","duplicate").put("rounds",2);
        assertEquals("CONTINUE",AnalysisDiagnostics.progress(event));
        assertEquals("REUSE_RESULT",AnalysisDiagnostics.progress(event.put("newEvidence",false)));
        assertEquals("REPAIR_CODE",AnalysisDiagnostics.progress(event.put("kind","error")));
        assertEquals("CHANGE_STRATEGY",AnalysisDiagnostics.progress(event.put("rounds",3)));
        assertEquals("CONTINUE",AnalysisDiagnostics.progress(event.put("newEvidence",true)));
    }
    @Test void noTraceIsNotEmptyData() {
        var service=new AnalysisDiagnostics(null,json);
        var result=service.inspect(null,json.createObjectNode(),json.createObjectNode(),null);
        assertEquals("UNKNOWN",result.get("action"));
        assertEquals("NO_RECENT_RESOURCE_TRACE",result.get("missing"));
        assertFalse(result.containsKey("verified"));
    }
    @Test void declarationsRequireExplicitConfirmation(){
        var service=new AnalysisDiagnostics(null,json);
        var request=json.createObjectNode().put("issue","semantics");
        assertEquals("REQUEST_CLARIFICATION",service.inspect(null,request,json.createObjectNode(),null).get("action"));
        request.put("gap","confirmed_missing");
        var result=service.inspect(null,request,json.createObjectNode(),null);
        assertEquals("SKIP_ANALYSIS",result.get("action"));
        assertTrue(result.get("basis").toString().contains("Caller assessment"));
    }
}
