package com.chatchat.api.runtime.coding.analysis;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowDeliveryTest {
    @Test void onlyVerifiedDeliveriesEnterInventoryOnce() {
        var received=new HashMap<String,Map<String,Object>>();
        String id="a".repeat(64),hash="b".repeat(64);
        var info=new HashMap<String,Object>(Map.of("nativeEventType","template.workflow.delivered",
            "executionId",id,"datasetReference","workflow:"+id,"sha256",hash,"size",128,
            "reportCitation","dataset://"+hash+"#snapshot","complete",true,"rowCount",0));
        var event=Map.of("payload",info);
        info.put("sha256",id);
        NativeAnalysisBridge.collectWorkflowDelivery(event,received);
        assertTrue(received.isEmpty());
        info.put("sha256",hash);
        NativeAnalysisBridge.collectWorkflowDelivery(event,received);
        NativeAnalysisBridge.collectWorkflowDelivery(event,received);
        assertEquals(1,received.size());
        assertEquals("VERIFIED_EMPTY_SNAPSHOT",received.get(id).get("inputStatus"));
    }
}
