package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.chatchat.common.runtime.coding.CodingTaskContract;

class WorkflowCatalogIndexTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void cursorIsBoundToPrincipalTaskAndFiltersAndDoesNotExposeSnapshotCounts() {
        var task=mock(CodingTaskContract.class);
        var auth=mock(CodingTaskContract.Authorization.class);
        when(task.authorization()).thenReturn(auth);
        when(auth.allowedTools()).thenReturn(List.of("list_templates"));
        when(task.scope()).thenReturn(new com.chatchat.common.kernel.KernelDataScope("tenant","user","trace",null,"run",null,Map.of()));
        when(task.taskId()).thenReturn("task");
        when(task.runtimeContext()).thenReturn(Map.of("model",Map.of("codingEngine","OPENCODE"),
                "businessResources",Map.of("agentId","agent","releaseId","release","resources",Map.of(
                TemplateWorkflowDirectory.PIN,"scope",TemplateWorkflowDirectory.POLICY,"policy"))));
        var directory=mock(TemplateWorkflowDirectory.class);
        var service=new TemplateWorkflowMcp(directory,null,null,new NativeS3Evidence(null,null,json),null,json,null);
        var args=json.createObjectNode().put("limit",1);
        var entries=new TreeMap<String,TemplateWorkflowDirectory.Entry>();
        var hits=new ArrayList<WorkflowCatalogIndex.Hit>();
        for(String id:List.of("a".repeat(64),"b".repeat(64))) {
            var row=json.createObjectNode().put("templateKey","sql:item");
            entries.put(id,new TemplateWorkflowDirectory.Entry(id,"asset","internal","d","e",1,"p",row));
            hits.add(new WorkflowCatalogIndex.Hit(id,"sql:item"));
        }
        when(directory.select(task,args,"")).thenReturn(new TemplateWorkflowDirectory.Selection(entries,hits));
        var result=service.call(task,"list_templates",args);
        assertFalse(result.containsKey("total"));
        assertEquals(1,result.get("nextOffset"));
        var next=args.deepCopy().put("cursor",(String)result.get("nextCursor"));
        var last=hits.get(1);
        when(directory.select(task,next,hits.get(0).id())).thenReturn(new TemplateWorkflowDirectory.Selection(
                Map.of(last.id(),entries.get(last.id())),List.of(last)));
        assertEquals(-1,service.call(task,"list_templates",next).get("nextOffset"));
        String denied="AUTHORIZATION_DENIED_OR_RELEASE_CHANGED";
        var semantic=args.deepCopy().put("semantic",true).put("query","natural language");
        var ordered=List.of(last,hits.get(0));
        when(directory.select(task,semantic,"")).thenReturn(new TemplateWorkflowDirectory.Selection(entries,ordered,"d".repeat(64)));
        var firstRanked=service.call(task,"list_templates",semantic);
        assertEquals("semantic",firstRanked.get("searchMode"));
        assertEquals(last.id(),json.valueToTree(firstRanked).at("/items/0/templateId").asText());
        var resume=semantic.deepCopy().put("cursor",(String)firstRanked.get("nextCursor"));
        when(directory.select(task,resume,last.id())).thenReturn(new TemplateWorkflowDirectory.Selection(
                Map.of(hits.get(0).id(),entries.get(hits.get(0).id())),List.of(hits.get(0)),"d".repeat(64)));
        assertEquals(-1,service.call(task,"list_templates",resume).get("nextOffset"));
        assertEquals(denied,service.call(task,"list_templates",resume.deepCopy().put("semantic",false)).get("error"));
        assertThrows(IllegalArgumentException.class,()->TemplateWorkflowMcp.validate("list_templates",args.deepCopy().put("semantic",true)));
        var unavailable=args.deepCopy().put("query","item").put("semantic",true);
        when(directory.select(task,unavailable,"")).thenReturn(new TemplateWorkflowDirectory.Selection(entries,hits));
        assertEquals("literal",service.call(task,"list_templates",unavailable).get("searchMode"));
        assertEquals(denied,service.call(task,"list_templates",next.deepCopy().put("query","new")).get("error"));
        when(task.taskId()).thenReturn("other");
        assertEquals(denied,service.call(task,"list_templates",next).get("error"));
        when(task.taskId()).thenReturn("task");
        when(task.scope()).thenReturn(new com.chatchat.common.kernel.KernelDataScope("tenant","other","trace",null,"run",null,Map.of()));
        assertEquals(denied,service.call(task,"list_templates",next).get("error"));
        org.mockito.Mockito.verify(directory,never()).live(any());
    }

    @Test void semanticInputContainsOnlyTheAuthoredFields() {
        var row=json.createObjectNode().put("title","中文简称").put("description","Skills 描述")
                .put("templateKey","sql:english_name").put("assetName","internal")
                .put("sqlTemplate","not for embedding").put("password","protected");
        var entry=new TemplateWorkflowDirectory.Entry("item","asset","internal","d","e",1,"p",row);
        assertEquals("中文简称\nenglish_name\nSkills 描述",WorkflowCatalogVectors.input(entry));
    }

    @Test void projectedWindowsAreIsolatedOrderedAndLiteral() throws Exception {
        var db=new DriverManagerDataSource("jdbc:h2:mem:catalog-"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1","sa","");
        verify(new JdbcTemplate(db),1030);
    }

    @Test void checksReleasePolicyAnchorCurrentPageAndLookahead() {
        var entries=new TreeMap<String,TemplateWorkflowDirectory.Entry>();
        var hits=new ArrayList<WorkflowCatalogIndex.Hit>();
        for(String id:List.of("anchor","item","more")) {
            var key="sql:"+id;
            var row=json.createObjectNode().put("templateKey",key);
            entries.put(id,new TemplateWorkflowDirectory.Entry(id,"asset","internal","d","e",1,"p",row));
            hits.add(new WorkflowCatalogIndex.Hit(id,key));
        }
        var page=new WorkflowCatalogIndex.Window("policy",hits.get(0),hits.subList(1,3),"d".repeat(64));
        var d=new TemplateWorkflowDirectory.Directory("release",entries,"policy");
        assertEquals(Set.of("item","more"),TemplateWorkflowDirectory.verifySelection(d,"release","policy",page).entries().keySet());
        assertThrows(SecurityException.class,()->TemplateWorkflowDirectory.verifySelection(d,"changed","policy",page));
        assertThrows(SecurityException.class,()->TemplateWorkflowDirectory.verifySelection(d,"release","changed",page));
        for(var hit:hits) {
            var removed=entries.remove(hit.id());
            assertThrows(SecurityException.class,()->TemplateWorkflowDirectory.verifySelection(d,"release","policy",page));
            entries.put(hit.id(),removed);
        }
    }

    void verify(JdbcTemplate jdbc,int size) throws Exception {
        var index=new WorkflowCatalogIndex(jdbc,new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        var data=new ArrayList<TemplateWorkflowDirectory.Entry>();
        for(int i=size-1;i>=0;i--) {
            var row=json.createObjectNode().put("templateKey","sql:measure_"+i).put("assetName","source")
                    .put("description",i==size-1?"A%_😊'":"measure").put("title","测试");
            String id=String.format("%064x",i);
            data.add(new TemplateWorkflowDirectory.Entry(id,"a".repeat(64),"internal","d","e",1,"p",row));
        }
        String scope="1".repeat(64),policy="2".repeat(64);
        index.publish(scope,policy,data);
        index.publish(scope,policy,List.of(data.get(0)));
        var args=json.createObjectNode().put("limit",2);
        assertNull(index.select("3".repeat(64),args,""));
        var first=index.select(scope,args,"");
        assertEquals(policy,first.policy());
        assertEquals(3,first.hits().size());
        assertEquals("sql:measure_0",first.hits().get(0).key());
        var next=index.select(scope,args,first.hits().get(1).id());
        assertEquals(first.hits().get(2),next.hits().get(0));
        assertEquals(first.hits().get(1),next.anchor());
        assertEquals(next.hits(),index.select(scope,args.put("offset",2),"").hits());
        args.remove("offset");
        args.put("type","sql").put("assetId","a".repeat(64)).put("query","a%_😊'");
        assertThrows(SecurityException.class,()->index.select(scope,args,first.hits().get(1).id()));
        assertEquals(List.of(new WorkflowCatalogIndex.Hit(data.get(0).id(),"sql:measure_"+(size-1))),
                index.select(scope,args,"").hits());
        assertTrue(index.select(scope,args.put("type","api"),"").hits().isEmpty());
        assertTrue(index.select(scope,args.put("type","sql").put("assetId","b".repeat(64)),"").hits().isEmpty());
        assertEquals(1,index.select(scope,json.createObjectNode().put("templateId",data.get(0).id()),"").hits().size());
        jdbc.update("update workflow_catalog_snapshot set expires_ms=0 where scope_id=?",scope);
        assertNull(index.select(scope,args,""));
        index.publish(scope,policy,List.of(data.get(0)));
        assertEquals(1,index.select(scope,json.createObjectNode(),"").hits().size());
    }
}
