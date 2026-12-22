package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import java.util.Map;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionArtifactCatalogTest {
    @Test void plainCatalogIsSeparateFromMaintainedAgentAndOtherNamespaces() {
        var original = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
            .put("mode","llm_chat").put("agentId","a").put("skillId","a");
        assertTrue(NativeSessionArtifactCatalog.sameMode(true,"a",original));
        assertFalse(NativeSessionArtifactCatalog.sameMode(false,"a",original));
        assertFalse(NativeSessionArtifactCatalog.sameMode(true,"b",original));
        assertFalse(NativeSessionArtifactCatalog.sameMode(true,"a",original.put("mode","agent_chat")));
        assertFalse(NativeSessionArtifactCatalog.sameMode(true,"a",original.removeAll()));
    }

    @Test void uploadRootsRequireCurrentOriginalAndFrozenDigest() {
        var digest = "a".repeat(64);
        var upload = new UserAssetService.File("id","DOCUMENT","a.xlsx","type",digest,2,"AVAILABLE","","","upload",1);
        assertTrue(NativeSessionArtifactCatalog.uploadedRoot(upload,digest));
        assertFalse(NativeSessionArtifactCatalog.uploadedRoot(upload,"b".repeat(64)));
        assertFalse(NativeSessionArtifactCatalog.uploadedRoot(new UserAssetService.File(
            "id","DOCUMENT","a.xlsx","type",digest,2,"AVAILABLE","task","run","upload",1),digest));
        assertFalse(NativeSessionArtifactCatalog.uploadedRoot(new UserAssetService.File(
            "id","DOCUMENT","a.xlsx","type",digest,2,"DELETED","","","upload",1),digest));
    }

    @Test void outlineIncludesOnlySharedScalarLabels() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var rows = "[{\"group\":\"private\",\"total\":1,\"partial\":2,\"nested\":[]},{\"group\":null,\"total\":3,\"nested\":0}]";
        assertEquals(java.util.List.of("group","total"),NativeSessionArtifactCatalog.recordFields(mapper,rows.getBytes()));
        for (var sample : java.util.List.of("[]","[1]","{}","[{\"x\":1,\"x\":2}]","[{\"x\":1}][]"))
            assertTrue(NativeSessionArtifactCatalog.recordFields(mapper,sample.getBytes()).isEmpty());
    }

    @Test void disabledAgentOrRevokedAccessBlocksDiscoveryAndMountBeforeLookup() {
        var access = mock(EnterpriseAdminService.class);
        var skills = mock(SkillCatalogService.class);
        var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var catalog = new NativeSessionArtifactCatalog(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(),
            access, skills, null, null, null, null, null);
        var skill = mock(SkillDefinition.class);
        when(skill.id()).thenReturn("agent");
        var request = new InteractionRequest();
        request.setUserId("user");
        var context = InteractionContext.builder().conversationId("session").requestId("turn").build();
        assertTrue(catalog.list(request,context,skill).isEmpty());
        when(skills.isPublished("agent")).thenReturn(true);
        when(access.canAccessAgent("user","agent")).thenReturn(false);
        assertThrows(SecurityException.class, () -> catalog.resolve(request,context,skill,java.util.List.of("ref")));
        verify(access).canAccessAgent("user","agent");
        verifyNoInteractions(jdbc);
    }

    @Test void selectionIsNotDeserializable() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var request = json.readValue("{\"sessionArtifactRefs\":[\"forged\"]}",InteractionRequest.class);
        assertNull(request.getSessionArtifactRefs());
        request.setSessionArtifactRefs(java.util.List.of("private"));
        assertFalse(json.writeValueAsString(request).contains("sessionArtifactRefs"));
    }

    @Test void completionNeedsConfirmedDelivery() {
        assertTrue(IndependentNativeCoding.committed(Map.of("status","COMPLETED","fileDeliveryCompleted",true)));
        assertTrue(IndependentNativeCoding.committed(Map.of("status","COMPLETED","consoleDeliveryCompleted",true)));
        assertFalse(IndependentNativeCoding.committed(Map.of("status","COMPLETED")));
        assertFalse(IndependentNativeCoding.committed(Map.of("status","PARTIAL","fileDeliveryCompleted",true)));
        for (String flag : java.util.List.of("reconciliationRequired","cancellationRequested"))
            assertFalse(IndependentNativeCoding.committed(Map.of("status","COMPLETED","fileDeliveryCompleted",true,flag,true)));
    }

    @Test void restrictToBoundedSealedOutputsWithinRun() {
        var file = file("summary.csv", 200, "coding-node:v1:output/summary.csv");
        assertTrue(NativeSessionArtifactCatalog.eligibleFile("run","task",file));
        assertTrue(NativeSessionArtifactCatalog.eligibleFile("run","task",file("derived.parquet",1024,"coding-node:v1:output/result/derived.parquet")));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file("derived.parquet",4194305,"coding-node:v1:output/result/derived.parquet")));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("other","task",file));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","other",file));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file("summary.csv",200,"partial")));
        for (String name : java.util.List.of("../summary.csv","program.py","debug.log"))
            assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file(name,200,"coding-node:v1:"+name)));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file("large.csv",5000000,"coding-node:v1:large.csv")));
    }

    private UserAssetService.File file(String name, long bytes, String source) {
        return new UserAssetService.File("a".repeat(64),"ARTIFACT",name,"text/plain","b".repeat(64),bytes,
            "AVAILABLE","task","run",source,10L);
    }

    @Test void allBranchesReauthorizeAcrossRequestsEvenWithSharedRoots() {
        var calls = new java.util.ArrayList<String>();
        var graph = Map.of("combined",java.util.List.of("a","b"), "a",java.util.List.of("root"),
            "b",java.util.List.of("root"),"root",java.util.List.<String>of());
        assertEquals(3, new NativeSessionArtifactCatalog.Lineage().verify("combined", key -> {
            calls.add(key);
            return graph.get(key);
        }));
        assertEquals(java.util.List.of("combined","a","root","b"),calls);
        for (String revoked : graph.keySet()) {
            assertThrows(SecurityException.class, () -> new NativeSessionArtifactCatalog.Lineage().verify("combined",key -> {
                if (key.equals(revoked)) throw new SecurityException();
                return graph.get(key);
            }));
        }
    }

    @Test void cyclesAndUnboundedGraphsFailClosed() {
        var graph = new NativeSessionArtifactCatalog.Lineage();
        assertThrows(SecurityException.class, () -> graph.verify("a",key -> java.util.List.of(key.equals("a")?"b":"a")));
        assertThrows(SecurityException.class, () -> graph.verify("0",key -> java.util.List.of(key+"1")));
        assertEquals(1, graph.verify("a",key -> java.util.List.of()));
    }

    private UserAssetService.File input(String id,String ref) {
        return new UserAssetService.File(id,"DATASET","snapshot","application/json","hash",20,
            "AVAILABLE","task","run",ref,10);
    }

    @Test void rejectsPartialCoverageMixedSourcesAndHashSubstitution() {
        var files = new java.util.ArrayList<>(java.util.List.of(input("data","native-runtime-data:req:src:hash"),
            input("meta","native-runtime-context:data"),input("manifest","native-supply-inventory:hash")));
        var snapshot = Map.of("file","data","sha256","hash");
        var snapshots = java.util.List.of(snapshot);
        assertEquals(snapshots, WorkflowSnapshotLineage.sources("task","run",files,snapshots));
        assertThrows(SecurityException.class, () -> WorkflowSnapshotLineage.sources("task","other",files,snapshots));
        assertThrows(SecurityException.class, () -> WorkflowSnapshotLineage.sources("task","run",files,
            java.util.List.of(Map.of("file","data","sha256","changed"))));
        assertThrows(SecurityException.class, () -> WorkflowSnapshotLineage.sources("task","run",files,
            java.util.List.of(snapshot,snapshot)));
        files.add(input("attachment","user-upload:unknown"));
        assertThrows(SecurityException.class, () -> WorkflowSnapshotLineage.sources("task","run",files,snapshots));
        files.remove(3);
        files.add(input("extra","native-runtime-data:req:other:hash"));
        files.add(input("context","native-runtime-context:extra"));
        assertThrows(SecurityException.class, () -> WorkflowSnapshotLineage.sources("task","run",files,snapshots));
    }

    @Test void businessSnapshotRequiresLiveBindingReadPolicyAndNoAdditionalFetch() {
        var scope = new com.chatchat.common.kernel.KernelDataScope("tenant","user","run","session","run",null,Map.of());
        var task = mock(com.chatchat.common.runtime.coding.CodingTaskContract.class);
        var auth = mock(com.chatchat.common.runtime.coding.CodingTaskContract.Authorization.class);
        when(task.authorization()).thenReturn(auth);
        when(task.scope()).thenReturn(scope);
        when(task.taskId()).thenReturn("task");
        var files = java.util.List.of(input("data","native-runtime-data:req:src:hash"),
            input("meta","native-runtime-context:data"),input("manifest","native-supply-inventory:hash"));
        var snapshot = Map.of("file","data","sha256","hash","executor","executor","target","bound-db","template","example");
        when(task.runtimeContext()).thenReturn(Map.of("workflowSnapshots",java.util.List.of(snapshot)));
        var directory = mock(TemplateWorkflowDirectory.class);
        var business = mock(NativeBusinessResources.class);
        var tasks = mock(com.chatchat.agents.runtime.coding.DurableCodingTaskService.class);
        var registry = mock(com.chatchat.agents.tool.ToolRegistry.class);
        var policy = mock(com.chatchat.api.runtime.tool.EnterpriseToolRuntimePolicyProvider.class);
        when(directory.business()).thenReturn(business);
        when(directory.registry()).thenReturn(registry);
        when(business.tasks()).thenReturn(tasks);
        when(business.policy()).thenReturn(policy);
        var row = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
            .put("templateKey","database_query:example").put("operationLevel","read");
        var entry = new TemplateWorkflowDirectory.Entry("id","asset","bound-db","group","executor",1,"sql-template-workflow.v1",row);
        when(directory.historical(task,"agent")).thenReturn(Map.of("id",entry));
        var metadata = com.chatchat.common.tool.ToolMetadata.builder().runtimeLevel("readonly").operationType("read").build();
        when(registry.getToolMetadata("executor")).thenReturn(metadata);
        var allowed = com.chatchat.agents.runtime.tool.ToolRuntimePolicy.builder().allowed(true).build();
        var approval = com.chatchat.agents.runtime.tool.ToolRuntimePolicy.builder().allowed(true)
            .executionAction(com.chatchat.agents.runtime.tool.ToolRuntimeAction.ASK_BEFORE_EXECUTE).build();
        when(policy.resolve(any(),eq(metadata))).thenReturn(allowed,approval,null);
        Runnable verify = () -> WorkflowSnapshotLineage.require(task,"agent",files,directory);
        verify.run();
        assertThrows(SecurityException.class,verify::run);
        assertThrows(SecurityException.class,verify::run);
        when(policy.resolve(any(),eq(metadata))).thenReturn(allowed);
        when(directory.historical(task,"agent")).thenReturn(Map.of());
        assertThrows(SecurityException.class,verify::run);
        when(directory.historical(task,"agent")).thenReturn(Map.of("id",entry));
        when(tasks.startedDataRounds(scope,"task")).thenReturn(1L);
        assertThrows(SecurityException.class,verify::run);
    }
    @Test void duplicateReportsDoNotCrowdOutOlderDistinctInputs() {
        var names = new java.util.ArrayList<String>();
        for (int i=20; i>0; i--) names.add("report:" + i);
        names.add("table:1");
        var visible = NativeSessionArtifactCatalog.catalogWindow(names, item -> item.split(":")[0]);
        assertEquals(16, visible.size());
        assertEquals(java.util.List.of("report:20", "table:1", "report:19"), visible.subList(0, 3));
    }

    @Test void reserveBothEndsOfEachVersionHistoryBeforeIntermediateCopies() {
        var names = new java.util.ArrayList<String>();
        names.add("data:2");
        for (int i=20; i>0; i--) names.add("report:" + i);
        names.add("data:1");
        var visible = NativeSessionArtifactCatalog.catalogWindow(names, item -> item.split(":")[0]);
        assertEquals(16, visible.size());
        assertEquals(true, visible.containsAll(java.util.List.of("data:2", "data:1", "report:20", "report:1")));
    }

    @Test void onlyLinkCompleteVisibleInputSets() {
        var refs = java.util.Map.of("id1", "a", "id2", "b");
        assertEquals(java.util.List.of("b", "a"),
            NativeSessionArtifactCatalog.visibleInputs(java.util.List.of("id2", "id1"), refs));
        assertTrue(NativeSessionArtifactCatalog.visibleInputs(java.util.List.of("id2", "hidden"), refs).isEmpty());
        assertTrue(NativeSessionArtifactCatalog.visibleInputs(java.util.List.of("id1"),
            java.util.Map.of("id1","same","id2","same")).isEmpty());
    }
}
