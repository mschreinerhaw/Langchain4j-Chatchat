package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.time.*;
import com.chatchat.agents.runtime.coding.*;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import org.springframework.jdbc.datasource.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TemplateWorkflowMcpTest {
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final String id="a".repeat(64);

    @Test void replayKeyIgnoresNestedObjectOrderButPreservesTaskReleaseAndArrayOrder() {
        var nested=new LinkedHashMap<String,Object>();
        nested.put("z",1);
        nested.put("a",List.of(1,2));
        var params=Map.of("filter",nested);
        var key=TemplateWorkflowMcp.executionKey(json,"task",id,params);
        nested.remove("z");
        nested.put("z",1);
        assertEquals(key,TemplateWorkflowMcp.executionKey(json,"task",id,params));
        assertNotEquals(key,TemplateWorkflowMcp.executionKey(json,"other",id,params));
        assertNotEquals(key,TemplateWorkflowMcp.executionKey(json,"task","other",params));
        nested.put("a",List.of(2,1));
        assertNotEquals(key,TemplateWorkflowMcp.executionKey(json,"task",id,params));
    }

    @Test void repeatsPreserveDatasetEvidenceAndDoNotClaimPendingSuccess() {
        var pending=Map.<String,Object>of("status","AWAITING_APPROVAL");
        assertSame(pending,TemplateWorkflowMcp.replayReceipt(pending));
        var original=Map.<String,Object>of("status","SUCCEEDED","datasetReference","workflow:x",
                "columns",List.of("x"),"complete",false,"sha256",id);
        var replay=TemplateWorkflowMcp.replayReceipt(original);
        assertEquals(true,replay.get("reused"));
        assertFalse(replay.containsKey("columns"));
        assertTrue(original.containsKey("columns"));
        for(String key:List.of("complete","sha256","datasetReference")) assertEquals(original.get(key),replay.get(key));
    }

    @Test void apiReadScopeUsesTheBoundServiceAndNeverDowngradesWrites() {
        var row=json.createObjectNode().put("templateKey","api_service:example").put("operationLevel","read");
        var e=new TemplateWorkflowDirectory.Entry("id","asset","bound-api","group","executor",1,"api-template-workflow.v1",row);
        assertEquals(Map.of("scopeExpression","mcp:api_service:execute:invoke@tenant=t;domain=bound-api;level=read"),
                TemplateWorkflowMcp.executionScope(e,"t"));
        row.put("operationLevel","write");
        assertTrue(TemplateWorkflowMcp.executionScope(e,"t").isEmpty());
    }

    @Test void sqlPolicyScopeComesFromBoundTargetAndCatalogLevel() {
        var row=json.createObjectNode().put("templateKey","database_query:example").put("operationLevel","read");
        var entry=new TemplateWorkflowDirectory.Entry("id","asset","bound-db","group","executor",1,"sql-template-workflow.v1",row);
        assertEquals(Map.of("scopeExpression","mcp:sql_datasource:execute:query@tenant=t;domain=bound-db;level=read"),
                TemplateWorkflowMcp.executionScope(entry,"t"));
        assertThrows(SecurityException.class,()->TemplateWorkflowMcp.executionScope(entry,"t;domain=other"));
        row.put("operationLevel","write");
        assertThrows(SecurityException.class,()->TemplateWorkflowMcp.executionScope(entry,"t"));
        row.remove("operationLevel");
        assertThrows(SecurityException.class,()->TemplateWorkflowMcp.executionScope(entry,"t"));
    }

    @Test void durableApprovalSurvivesInstanceChangesAndIsConsumedOnce() {
        var db=new DriverManagerDataSource("jdbc:h2:mem:approval-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("runtime-evidence-schema.sql")).execute(db);
        var scope=new com.chatchat.common.kernel.KernelDataScope("tenant","owner","trace",null,"run",null,Map.of());
        var clock=Clock.fixed(Instant.parse("2026-12-16T00:00:00Z"),ZoneOffset.UTC);
        var pool=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        try {
            java.util.function.Function<Set<CodingTaskAccess.Action>,DurableCodingTaskService> instance=grants->new DurableCodingTaskService(
                new JdbcRuntimeEvidenceStore(new org.springframework.jdbc.core.JdbcTemplate(db),json,new DataSourceTransactionManager(db)),
                json,clock,new BoundCodingTaskAccess(()->scope,grants),
                (owner,ref)->true,null,pool,new org.springframework.scheduling.concurrent.ConcurrentTaskScheduler(pool));
            java.util.function.Supplier<DurableCodingTaskService> service=()->instance.apply(EnumSet.allOf(CodingTaskAccess.Action.class));
            var tasks=service.get();
            var c=new CodingTaskContract(CodingProtocol.VERSION,"task",scope,
                new CodingTaskContract.Objective("Review template",List.of("result.jsonl"),List.of("criteria:fixed")),
                "input:fixture",List.of(),"workspace:task",
                new CodingTaskContract.Authorization("decision:fixture",List.of("execute_template"),List.of("input:fixture"),List.of("input:fixture"),
                    List.of("output:task"),CodingTaskContract.NetworkPolicy.NONE,List.of(),List.of(CodingTaskContract.SideEffect.CODE_EXECUTION)),
                new CodingTaskContract.Budget("budget",clock.instant().plusSeconds(600),10,1000,100,10,"10","USD",1000,1024,1000),
                "environment:fixture","validation:fixture",
                new CodingTaskContract.OutputContract(CodingTaskContract.ResultFormat.JSON_LINES,"schema:result","schema:validation",List.of("result.jsonl"),
                    List.of("application/x-ndjson"),100,1000,List.of(CodingTaskContract.RequiredEvidence.values())));
            tasks.submit(c);
            tasks.claim(scope,"task","worker",Duration.ofSeconds(60),tasks.get(scope,"task").revision());
            var window=Duration.ofMinutes(5);
            var first=new TemplateApproval(tasks,clock,window);
            assertTrue(first.open(c,id,"binding","read","private-token"));
            var other=new TemplateApproval(instance.apply(Set.of(CodingTaskAccess.Action.READ,CodingTaskAccess.Action.SUBMIT)),Clock.offset(clock,Duration.ofSeconds(50)),window);
            var form=other.form(scope,"task");
            String key=form.get("id").toString();
            assertFalse(form.toString().contains("private-token"));
            var answer=Map.<String,Object>of("q0","approve");
            assertThrows(IllegalStateException.class,()->other.respond(scope,"task","wrong",answer));
            assertThrows(IllegalArgumentException.class,()->other.respond(scope,"task",key,Map.of("q0","yes")));
            assertEquals("WAITING",other.claim(c,id,"binding").status());
            other.respond(scope,"task",key,answer);
            assertThrows(IllegalStateException.class,()->first.respond(scope,"task",key,answer));
            var restarted=new TemplateApproval(service.get(),clock,window);
            assertThrows(SecurityException.class,()->restarted.claim(c,id,"changed"));
            assertEquals("private-token",restarted.claim(c,id,"binding").token());
            assertNull(first.claim(c,id,"binding"));
            assertTrue(first.open(c,"two","binding","read","secret"));
            other.respond(scope,"task",first.form(scope,"task").get("id").toString(),Map.of("q0","reject"));
            assertEquals(new TemplateApproval.Decision("REJECTED",null),first.claim(c,"two","binding"));
            assertTrue(first.open(c,"three","binding","read","secret"));
            var expired=new TemplateApproval(service.get(),Clock.offset(clock,window),window);
            assertTrue(expired.form(scope,"task").isEmpty());
            assertEquals(new TemplateApproval.Decision("APPROVAL_EXPIRED",null),expired.claim(c,"three","binding"));
        } finally { pool.shutdownNow(); }
    }

    @Test void hashesRespectParameterTypes() {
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
    @Test void assetScopeIsIndependentOfSharedMetricsAndTemplateText() {
        var entries=new LinkedHashMap<String,TemplateWorkflowDirectory.Entry>();
        for(String name:List.of("CDH-生产","TDH-生产","CDH2-生产","XCDH-生产")) {
            String key=String.format("%064x",entries.size()+1);
            var row=json.createObjectNode().put("templateKey","http:metrics")
                .put("assetName",name).put("title","YARN").put("description","CDH / TDH compatible");
            entries.put(key,new TemplateWorkflowDirectory.Entry(key,key,"private","group","executor",1,"plugin",row));
        }
        var args=json.createObjectNode().put("query","YARN");
        assertEquals(4,TemplateWorkflowMcp.page(entries,"search_assets",args).get("total"));
        args.put("assetName","cdh");
        TemplateWorkflowMcp.validate("search_assets",args);
        var page=TemplateWorkflowMcp.page(entries,"search_assets",args);
        assertEquals(1,page.get("total"));
        assertTrue(page.toString().contains("CDH-生产"));
        assertFalse(page.toString().contains("private"));
        assertEquals(1,TemplateWorkflowMcp.page(entries,"search_assets",args.put("assetName","TDH 生产")).get("total"));
        assertEquals(0,TemplateWorkflowMcp.page(entries,"search_assets",args.put("assetName","absent")).get("total"));
        assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.validate("search_assets",args.put("assetName"," ")));
    }

    @Test void sharedSourceCanBeDiscoveredWithoutTreatingRecordValuesAsAssetNames() {
        String key="1".repeat(64);
        var row=json.createObjectNode().put("templateKey","sql:summary")
            .put("assetName","共享账本").put("title","门店销售").put("description","按门店编号查询，例如 P7");
        var entries=Map.of(key,new TemplateWorkflowDirectory.Entry(key,key,"private","group","executor",1,"plugin",row));
        var args=json.createObjectNode().put("query","销售");
        assertEquals(1,TemplateWorkflowMcp.page(entries,"search_assets",args).get("total"));
        assertEquals(0,TemplateWorkflowMcp.page(entries,"search_assets",args.put("assetName","P7")).get("total"));
        assertEquals(1,TemplateWorkflowMcp.page(entries,"search_assets",args.put("assetName","共享账本")).get("total"));
    }

    @Test void authorizedDirectoryShowsSkillPreviewAndSearchesFullDescription() {
        var row=json.createObjectNode().put("templateKey","sql:orders").put("assetName","门店")
                .put("title","订单").put("description","查".repeat(255)+"🔍按日期");
        var e=new TemplateWorkflowDirectory.Entry("id","store","private","group","executor",1,"plugin",row);
        var args=json.createObjectNode().put("assetId","store").put("query","日期");
        var result=json.valueToTree(TemplateWorkflowMcp.page(Map.of("id",e),"list_templates",args));
        assertEquals("orders",result.at("/items/0/code").asText());
        assertEquals("查".repeat(255)+"🔍",result.at("/items/0/description").asText());
        assertTrue(result.at("/items/0/hasMoreDescription").asBoolean());
        assertEquals(0,TemplateWorkflowMcp.page(Map.of("id",e),"list_templates",args.put("assetId","other")).get("total"));
    }

    @Test void largeDirectoryOnlyRendersTheRequestedPreviews() {
        var entries=new TreeMap<String,TemplateWorkflowDirectory.Entry>();
        var row=json.createObjectNode().put("templateKey","sql:source").put("revision","1")
                .put("assetName","source").put("description","😀".repeat(300));
        for(int i=100000;i<200000;i++) {
            var key=Integer.toString(i);
            entries.put(key,new TemplateWorkflowDirectory.Entry(key,key,"private","group","executor",1,"plugin",row));
        }
        var args=json.createObjectNode().put("limit",2).put("type","sql").put("offset",99998);
        TemplateWorkflowMcp.validate("list_templates",args);
        var result=json.valueToTree(TemplateWorkflowMcp.page(entries,"list_templates",args));
        assertEquals(100000,result.path("total").asInt());
        assertEquals(2,result.path("items").size());
        assertEquals("199999",result.at("/items/1/templateId").asText());
        assertEquals("😀".repeat(256),result.at("/items/0/description").asText());
        assertEquals(-1,result.path("nextOffset").asInt());
        assertEquals(0,TemplateWorkflowMcp.page(entries,"list_templates",args.put("type","api")).get("total"));
        for(int size:new int[]{-1,0,21}) assertThrows(IllegalArgumentException.class,
                ()->TemplateWorkflowMcp.validate("list_templates",args.put("limit",size)));
    }

    @Test void assignedTemplatesAreTraversableWithoutRediscoveringAssets() {
        var entries=new TreeMap<String,TemplateWorkflowDirectory.Entry>();
        for(int i=0;i<47;i++) {
            String key=String.format("%064x",i);
            var row=json.createObjectNode().put("templateKey","sql:example_"+i).put("revision","7")
                    .put("assetName","来源_"+i).put("title","名称").put("description","字段粒度");
            entries.put(key,new TemplateWorkflowDirectory.Entry(key,key,"private","group","executor",1,"plugin",row));
        }
        var args=json.createObjectNode();
        var ids=new HashSet<String>();
        String snapshot="a".repeat(64);
        do {
            TemplateWorkflowMcp.validate("list_templates",args);
            var result=json.valueToTree(TemplateWorkflowMcp.scopedPage(entries,"list_templates",args,snapshot));
            for (var item:result.get("items")) {
                assertTrue(ids.add(item.get("templateId").asText()));
                assertEquals("7",item.get("revision").asText());
                assertEquals("sql",item.get("type").asText());
            }
            if (!result.has("nextCursor")) break;
            args.put("cursor",result.path("nextCursor").asText());
            assertThrows(SecurityException.class,()->TemplateWorkflowMcp.scopedPage(entries,"list_templates",args,"b".repeat(64)));
        } while(true);
        assertEquals(entries.keySet(),ids);
    }

    @Test void noRowsDeliveredDoesNotImplyACompleteSource() throws Exception {
        for (boolean complete : List.of(true, false)) {
            var response = json.createObjectNode().put("success", true);
            response.putObject("dataCompleteness").put("complete", complete);
            response.putObject("data").putArray("rows");
            var receipt = new HashMap<String,Object>();
            TemplateWorkflowMcp.businessPayload(response, receipt);
            assertEquals(0, receipt.get("deliveredRowCount"));
            assertEquals(true, receipt.get("skipDataRead"));
            assertEquals(complete, receipt.get("complete"));
        }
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
