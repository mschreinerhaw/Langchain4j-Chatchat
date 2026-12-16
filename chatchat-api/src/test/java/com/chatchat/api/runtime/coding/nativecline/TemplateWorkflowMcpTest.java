package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TemplateWorkflowMcpTest {
    @org.junit.jupiter.api.Test void approvalIsBoundToThePendingTaskAndSingleUse() throws Exception {
        var approvals=new TemplateApproval();
        var pending=java.util.concurrent.CompletableFuture.supplyAsync(()->approvals.request("one","read"));
        for(int i=0;i<100 && approvals.form("one").isEmpty();i++) Thread.sleep(10);
        String id=approvals.form("one").get("id").toString();
        var answer=java.util.Map.<String,Object>of("q0","approve");
        assertThrows(IllegalStateException.class,()->approvals.respond("two",id,answer));
        assertThrows(IllegalArgumentException.class,()->approvals.respond("one",id,java.util.Map.of("q0","yes")));
        approvals.respond("one",id,answer);
        assertEquals("APPROVED",pending.get(2,java.util.concurrent.TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class,()->approvals.respond("one",id,answer));
        assertTrue(approvals.form("one").isEmpty());
    }

    private final ObjectMapper json=new ObjectMapper();
    private final String id="a".repeat(64);
    @Test void rejectedApprovalsNeverAuthorizeAndHashesRespectParameterTypes() throws Exception {
        var approvals=new TemplateApproval();
        var pending=java.util.concurrent.CompletableFuture.supplyAsync(()->approvals.request("one","read"));
        for(int i=0;i<100 && approvals.form("one").isEmpty();i++) Thread.sleep(10);
        approvals.respond("one",approvals.form("one").get("id").toString(),java.util.Map.of("q0","reject"));
        assertEquals("REJECTED",pending.get(2,java.util.concurrent.TimeUnit.SECONDS));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        assertNotEquals(TemplateWorkflowMcp.parameterHash(mapper,java.util.Map.of("x",1)),
            TemplateWorkflowMcp.parameterHash(mapper,java.util.Map.of("x","1")));
    }

    @Test void surfaceIsConstantAndNoCallerAuthorityOrRoutesAreAllowed() {
        assertEquals(6,TemplateWorkflowMcp.TOOLS.size());
        assertEquals(TemplateWorkflowMcp.TOOLS,TemplateWorkflowMcp.specifications().stream().map(t->t.get("name")).toList());
        var args=json.createObjectNode().put("templateId",id);
        args.putObject("parameters");
        TemplateWorkflowMcp.validate("execute_template",args);
        for(String key:List.of("executor","executionContext","assetId","agentId","userId","tenantId","approval","path"))
            assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.validate("execute_template",args.deepCopy().put(key,id)));
        assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.validate("get_dataset",args));
        assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.validate("search_assets",json.createObjectNode().put("offset",-1)));
    }
    @Test void discoveryDoesNotExposeBindingsOrOtherAssets() {
        var entries=new TreeMap<String,TemplateWorkflowDirectory.Entry>();
        for(int i=0;i<25;i++) {
            var row=json.createObjectNode().put("title","Example").put("templateKey","family:test"+i)
                .put("assetName","Example").put("description","Details");
            String key=String.format("%064x",i);
            entries.put(key,new TemplateWorkflowDirectory.Entry(key,id,"private-target","group","executor",1,"plugin",row));
        }
        assertEquals(1,TemplateWorkflowMcp.page(entries,"search_assets",json.createObjectNode()).get("total"));
        var args=json.createObjectNode().put("assetId",id);
        var page=TemplateWorkflowMcp.page(entries,"list_templates",args);
        assertEquals(20,page.get("nextOffset"));
        assertFalse(page.toString().contains("private-target"));
        assertEquals(5,((List<?>)TemplateWorkflowMcp.page(entries,"list_templates",args.put("offset",20)).get("items")).size());
        assertEquals(0,TemplateWorkflowMcp.page(entries,"list_templates",args.put("assetId","b".repeat(64))).get("total"));
    }
    @Test void transportAndTruncationAreNotBusinessFacts() throws Exception {
        var response=json.readTree("""
            {"success":true,"dataCompleteness":{"complete":true,"gatewayTruncated":true},
             "data":{"headers":{"internal":true},"body":{"records":[{"a":1}]},"rawBody":"duplicate"}}
            """);
        var receipt=new HashMap<String,Object>();
        assertEquals(response.at("/data/body"),TemplateWorkflowMcp.businessPayload(response,receipt));
        assertEquals(false,receipt.get("complete"));
        assertEquals(1,receipt.get("rowCount"));
        assertEquals(List.of("a"),receipt.get("columns"));
        assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.businessPayload(json.createObjectNode().put("success",false),receipt));
    }
}
