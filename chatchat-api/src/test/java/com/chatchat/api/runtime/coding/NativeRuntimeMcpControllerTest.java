package com.chatchat.api.runtime.coding;

import com.chatchat.api.controller.agent.NativeRuntimeMcpController;
import com.chatchat.api.enterprise.service.TokenQuotaLedger;
import com.chatchat.api.runtime.coding.nativecline.*;
import com.chatchat.api.runtime.coding.knowledge.CodingInternetAccess;
import com.chatchat.agents.runtime.coding.*;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class NativeRuntimeMcpControllerTest {
    @TempDir Path directory;
    ObjectMapper json=new ObjectMapper();DurableCodingTaskService tasks=mock(DurableCodingTaskService.class);
    CodingInternetAccess internet=mock(CodingInternetAccess.class);CodingSkillReader skills=mock(CodingSkillReader.class);
    final com.chatchat.enterprise.service.EnterpriseAdminService enterprise=
        mock(com.chatchat.enterprise.service.EnterpriseAdminService.class);
    CodingTaskContract contract=mock(CodingTaskContract.class,RETURNS_DEEP_STUBS);
    CodingTaskOutcome outcome=mock(CodingTaskOutcome.class,RETURNS_DEEP_STUBS);
    final com.chatchat.api.enterprise.service.TokenQuotaLedger quota=mock(com.chatchat.api.enterprise.service.TokenQuotaLedger.class);
    MockMvc mvc;NativeS3Settings settings;String token;
    com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess documents=mock(com.chatchat.api.runtime.coding.knowledge.CodingDocumentSearchAccess.class);
    @BeforeEach void setup()throws Exception{
        var file=directory.resolve("private.json");Files.writeString(file,json.writeValueAsString(Map.of("issuerKey","k".repeat(64),"endpoint","http://127.0.0.1:1","defaultModel","model","modelProfiles",Map.of("model","fixed"))));
        settings=new NativeS3Settings(file.toString(),json);token=grant(System.currentTimeMillis()+60000,"run");
        when(contract.schemaVersion()).thenReturn(CodingProtocol.WORKSPACE_VERSION);
        when(contract.outputContract().resultFormat()).thenReturn(CodingTaskContract.ResultFormat.WORKSPACE_FILES);
        when(contract.metadataRefs()).thenReturn(List.of(NativeSiloTaskService.PROFILE));
        when(contract.authorization().allowedTools()).thenReturn(List.of("web_search","web_download"));
        when(contract.budget().deadlineAt()).thenReturn(Instant.now().plusSeconds(60));
        when(tasks.contract(any(),eq("task"))).thenReturn(contract);
        when(tasks.privateState(any(),eq("task"),eq("native-s3:binding"))).thenReturn(json.valueToTree(Map.of("grant",token)));
        when(tasks.get(any(),eq("task"))).thenReturn(outcome);
        when(outcome.executionControl().stopReason()).thenReturn(null);
        when(contract.taskId()).thenReturn("task");when(outcome.status()).thenReturn(CodingTaskOutcome.Status.RUNNING);
        when(contract.scope()).thenReturn(new com.chatchat.common.kernel.KernelDataScope("tenant","user",null,null,"run",null,Map.of()));
        when(enterprise.isActiveIdentity("tenant","user")).thenReturn(true);
        mvc=standaloneSetup(new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,mock(NativeS3Evidence.class),enterprise,quota)).setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)).build();
    }
    String grant(long expiry,String run){return settings.client.signGrant(Map.of("version",2,"tenantId","tenant","userId","user","taskId","task","expiresAt",expiry,"deliveryBinding",Map.of("runId",run)),settings.issuerKey);}
    @Test void validationUsesASeparateOutputCeilingWhenTheModelDoesNotPublishOne() {
        when(contract.runtimeContext()).thenReturn(
            Map.of(CodingRuntimeContext.NATIVE_TASK_KIND, CodingRuntimeContext.INTERPRETATION_PLANNING));
        when(contract.budget().maxModelTokens()).thenReturn(600_000L);
        when(contract.budget().maxModelCalls()).thenReturn(32L);
        var connection = new LinkedHashMap<String, Object>();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            NativeRuntimeMcpController.class, "boundModelOutput", contract, connection, true);
        Assertions.assertEquals(18_750L, connection.get("maxTokens"));

        connection.put("maxTokens", 32_768);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            NativeRuntimeMcpController.class, "boundModelOutput", contract, connection, true);
        Assertions.assertEquals(32_768L, connection.get("maxTokens"));
    }
    @Test void referenceAllocationDoesNotLoadSkillContentAndClineCanExplicitlyReadIt()throws Exception{
        var evidence=mock(NativeS3Evidence.class);when(evidence.bytes(any())).thenAnswer(call->json.writeValueAsBytes(call.getArgument(0)));
        mvc=standaloneSetup(new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,evidence,enterprise,quota)).setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)).build();
        when(contract.authorization().allowedTools()).thenReturn(List.of("skills","agent_skill_read"));
        when(contract.runtimeContext()).thenReturn(Map.of("skills",Map.of("skills",List.of(Map.of("id","method","version","ON_DEMAND","name","Method")))));
        mvc.perform(post("/internal/runtime/native-coding/skills").header("Authorization","Bearer "+token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.packages[0].version").value("ON_DEMAND"));
        verifyNoInteractions(skills);
        when(skills.read(any(),any(),eq("method"),eq("SKILL.md"))).thenReturn(Map.of("instructions","SELECTED_METHOD"));
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"agent_skill_read\",\"arguments\":{\"skillId\":\"method\",\"path\":\"SKILL.md\"}}}")
            .andExpect(status().isOk()).andExpect(jsonPath("$.result.isError").value(false));
        verify(skills).read(eq(contract),any(),eq("method"),eq("SKILL.md"));
    }
    @Test void openCodeReceivesOnlyTheSelectedSkillPackageThroughTheSignedTask() throws Exception {
        when(contract.runtimeContext()).thenReturn(Map.of(
            "model", Map.of("codingEngine", "OPENCODE"),
            "skills", Map.of("skills", List.of(Map.of("id", "selected", "version", "ON_DEMAND", "name", "Selected")))));
        var path = "/internal/runtime/native-coding/skills";
        mvc.perform(post(path).header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.packages.length()").value(0));
        verifyNoInteractions(skills);
        when(contract.authorization().allowedTools()).thenReturn(List.of("skills"));
        when(skills.read(eq(contract), any(), eq("selected"), eq(""))).thenReturn(Map.of(
            "instructions", "NATIVE_SKILL_BODY", "version", "v2", "contentSha256", "a".repeat(64),
            "resources", List.of(Map.of("path", "references/example.md"))));
        when(skills.read(eq(contract), any(), eq("selected"), eq("references/example.md"))).thenReturn(Map.of(
            "path", "references/example.md", "content", "example", "sha256", "b".repeat(64), "encoding", "utf8"));
        mvc.perform(post(path).header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.packages.length()").value(1))
            .andExpect(jsonPath("$.packages[0].version").value("v2"))
            .andExpect(jsonPath("$.packages[0].files[0].content").value("NATIVE_SKILL_BODY"))
            .andExpect(jsonPath("$.packages[0].files[1].path").value("references/example.md"));
    }
    ResultActions request(String bearer,String body)throws Exception{return mvc.perform(post("/internal/runtime/native-coding/mcp").header("Authorization","Bearer "+bearer).contentType("application/json").content(body));}
    @Test void reusedMcpMessageNumberDoesNotCollideWithDifferentStudioArguments() throws Exception {
        var evidence=mock(NativeS3Evidence.class);
        when(evidence.hash(any())).thenAnswer(call -> com.chatchat.api.assets.UserAssetService.hash(json.writeValueAsBytes(call.getArgument(0))));
        var controller=new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,evidence,enterprise,quota);
        var grant=json.valueToTree(Map.of("sessionId","session"));
        var rpc=json.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"params\":{}}");
        var list=Map.of("operation","LIST_BINDINGS");
        var inspect=Map.of("operation","LIST_TABLES");
        String first=org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"studioOperation",grant,rpc,"workspace_metadata",list);
        String next=org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"studioOperation",grant,rpc,"workspace_metadata",inspect);
        String replay=org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller,"studioOperation",grant,rpc,"workspace_metadata",list);
        Assertions.assertNotEquals(first,next);
        Assertions.assertEquals(first,replay);
    }
    @Test void nativeDocumentToolUsesTheExistingDocumentAdapterWithoutEnablingInternet()throws Exception{
        var evidence=mock(NativeS3Evidence.class);when(evidence.bytes(any())).thenAnswer(call->json.writeValueAsBytes(call.getArgument(0)));
        var controller=new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,evidence,enterprise,quota);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"documents",documents);
        mvc=standaloneSetup(controller).setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)).build();
        when(contract.authorization().allowedTools()).thenReturn(List.of("document_search"));
        when(contract.runtimeContext()).thenReturn(Map.of("documentSearch",Map.of("agentId","agent")));
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").andExpect(status().isOk()).andExpect(jsonPath("$.result.tools[0].name").value("document_search")).andExpect(jsonPath("$.result.tools.length()").value(1));
        when(documents.read(eq(contract),eq("native-mcp-2"),any())).thenReturn(new LinkedHashMap<>(Map.of("status","MATCHES","results",List.of(Map.of("fileId","assigned-doc","content","Real source text")))));
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"document_search\",\"arguments\":{\"query\":\"terms\"}}}")
            .andExpect(status().isOk()).andExpect(jsonPath("$.result.isError").value(false)).andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("assigned-doc")));
        verifyNoInteractions(internet);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.CANCELLED);
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"document_search\",\"arguments\":{\"query\":\"terms\"}}}").andExpect(status().isConflict());
        verify(documents,times(1)).read(any(),anyString(),any());
    }
    @Test void openCodeSqlStudioAdvertisesCollectedMetadataAndRejectsLiveOperations() throws Exception {
        when(contract.metadataRefs()).thenReturn(List.of(NativeSiloTaskService.PROFILE,NativeSiloTaskService.STUDIO_PROFILE));
        when(contract.authorization().allowedTools()).thenReturn(List.of("workspace_metadata","workspace_validate"));
        when(contract.runtimeContext()).thenReturn(Map.of("model",Map.of("codingEngine","OPENCODE")));
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
            .andExpect(status().isOk()).andExpect(jsonPath("$.result.tools.length()").value(2))
            .andExpect(jsonPath("$.result.tools[0].name").value("workspace_metadata"));
        for (String operation : List.of("REFRESH","VERIFY_LIVE_SCHEMA")) {
            request(token,json.writeValueAsString(Map.of("jsonrpc","2.0","id",2,"method","tools/call",
                "params",Map.of("name","workspace_metadata","arguments",Map.of("operation",operation)))))
                .andExpect(status().isForbidden());
        }
        verify(tasks,never()).ownership(any(),anyString());
    }
    @Test void invalidAndExpiredTaskCapabilitiesCannotReachAnyRuntimeTool()throws Exception{
        request("invalid","{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").andExpect(status().isUnauthorized());
        request(grant(System.currentTimeMillis()-1,"run"),"{}").andExpect(status().isUnauthorized());
        verifyNoInteractions(tasks,internet,skills);
    }
    @Test void existingGrantCannotStartAnotherModelRequestAfterIdentityExpires()throws Exception{
        var path="/internal/runtime/native-coding/model-admission";
        var body="{\"requestId\":\"model-1\",\"inputUpperBound\":20,\"outputUpperBound\":80}";
        when(quota.reserve(any(),eq("task"),eq("model-1"),eq(20L),eq(80L)))
            .thenReturn(com.chatchat.api.enterprise.service.TokenQuotaLedger.Decision.ADMITTED);
        mvc.perform(post(path).header("Authorization","Bearer "+token).contentType("application/json").content(body))
            .andExpect(status().isNoContent());
        when(enterprise.isActiveIdentity("tenant","user")).thenReturn(false);
        mvc.perform(post(path).header("Authorization","Bearer "+token).contentType("application/json").content(body))
            .andExpect(status().isForbidden());
        verify(quota,times(1)).reserve(any(),eq("task"),eq("model-1"),eq(20L),eq(80L));
        verifyNoInteractions(internet,skills);
    }
    @Test void terminalTaskCanSettleAReceiptFromItsOriginalBoundGrant()throws Exception{
        String expired=grant(System.currentTimeMillis()-1000,"run");
        when(tasks.privateState(any(),eq("task"),eq("native-s3:binding"))).thenReturn(json.valueToTree(Map.of("grant",expired)));
        when(enterprise.isActiveIdentity("tenant","user")).thenReturn(false);
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.CANCELLED);
        mvc.perform(post("/internal/runtime/native-coding/model-settlement").header("Authorization","Bearer "+expired)
            .contentType("application/json").content("{\"requestId\":\"model-1\",\"providerTokens\":42}"))
            .andExpect(status().isNoContent());
        verify(quota).settleNative(any(),eq("task"),eq("model-1"),eq(42L),eq(false));
    }
    @Test void retiredWorkerMaySettleItsExistingReceiptButCannotAdmitAnotherCall()throws Exception{
        String retired=settings.client.signGrant(Map.of("version",2,"tenantId","tenant","userId","user","taskId","task",
            "analysisModelBudget",true,"sessionId","old-session","expiresAt",System.currentTimeMillis()+60000,
            "deliveryBinding",Map.of("runId","run")),settings.issuerKey);
        when(tasks.privateState(any(),eq("task"),eq("native-s3:retired:old-session")))
            .thenReturn(json.valueToTree(Map.of("grant",retired)));
        mvc.perform(post("/internal/runtime/native-coding/model-settlement").header("Authorization","Bearer "+retired)
            .contentType("application/json").content("{\"requestId\":\"model-1\",\"providerTokens\":42}"))
            .andExpect(status().isNoContent());
        mvc.perform(post("/internal/runtime/native-coding/model-admission").header("Authorization","Bearer "+retired)
            .contentType("application/json").content("{\"requestId\":\"model-2\",\"inputUpperBound\":20,\"outputUpperBound\":80}"))
            .andExpect(status().isForbidden());
        String oldReceipt=com.chatchat.api.enterprise.service.TokenQuotaLedger.nativeReceiptId("old-session","model-1");
        verify(quota).settleNative(any(),eq("task"),eq(oldReceipt),eq(42L),eq(false));
        verifyNoMoreInteractions(quota);
    }
    @Test void retiredCodingWorkerCannotDispatchToolsOrSubmitExecutionReceipts()throws Exception{
        String retired=settings.client.signGrant(Map.of("version",2,"tenantId","tenant","userId","user","taskId","task",
            "codingModelBudget",true,"sessionId","old-coding-session","expiresAt",System.currentTimeMillis()+60000,
            "deliveryBinding",Map.of("runId","run")),settings.issuerKey);
        when(tasks.privateState(any(),eq("task"),eq("native-s3:retired:old-coding-session")))
            .thenReturn(json.valueToTree(Map.of("grant",retired)));
        request(retired,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").andExpect(status().isForbidden());
        mvc.perform(post("/internal/runtime/native-coding/execution-mcp/receipt")
            .header("Authorization","Bearer "+retired).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(post("/internal/runtime/native-coding/model-settlement").header("Authorization","Bearer "+retired)
            .contentType("application/json").content("{\"requestId\":\"old-receipt\",\"providerTokens\":42}"))
            .andExpect(status().isNoContent());
        String receipt=TokenQuotaLedger.nativeReceiptId("old-coding-session","old-receipt");
        verify(quota).settleNative(any(),eq("task"),eq(receipt),eq(42L),eq(false));
        verifyNoMoreInteractions(quota);
        verifyNoInteractions(internet,skills);
    }
    @Test void frozenAnalysisModelBudgetDenialRequestsTheBudgetTerminalReason()throws Exception{
        when(contract.runtimeContext()).thenReturn(Map.of("analysisMetadataPath","input/data/1/data-supply-manifest.json"));
        when(contract.budget().maxModelCalls()).thenReturn(1L);
        when(contract.budget().maxModelTokens()).thenReturn(-1L);
        when(quota.reserve(any(),eq("task"),eq("model-2"),eq(20L),eq(80L),eq(1L),eq(-1L),eq(-1L)))
            .thenReturn(com.chatchat.api.enterprise.service.TokenQuotaLedger.Decision.TASK_BUDGET_EXHAUSTED);
        mvc.perform(post("/internal/runtime/native-coding/model-admission").header("Authorization","Bearer "+token)
            .contentType("application/json").content("{\"requestId\":\"model-2\",\"inputUpperBound\":20,\"outputUpperBound\":80}"))
            .andExpect(status().isTooManyRequests()).andExpect(header().string("X-Runtime-Model-Rejection","RUNTIME_TASK_MODEL_BUDGET_EXHAUSTED"));
        verify(tasks).requestNativeModelBudgetStop(any(),eq("task"),eq(token));
    }
    @Test void personalQuotaExhaustionStopsNativeTask()throws Exception{
        when(contract.runtimeContext()).thenReturn(Map.of("analysisMetadataPath","input/data/1/data-supply-manifest.json"));
        when(contract.budget().maxModelCalls()).thenReturn(1L);
        when(contract.budget().maxModelTokens()).thenReturn(-1L);
        when(quota.reserve(any(),eq("task"),eq("model-2"),eq(20L),eq(80L),eq(1L),eq(-1L),eq(-1L)))
            .thenReturn(com.chatchat.api.enterprise.service.TokenQuotaLedger.Decision.QUOTA_EXHAUSTED);
        mvc.perform(post("/internal/runtime/native-coding/model-admission").header("Authorization","Bearer "+token)
            .contentType("application/json").content("{\"requestId\":\"model-2\",\"inputUpperBound\":20,\"outputUpperBound\":80}"))
            .andExpect(status().isTooManyRequests()).andExpect(header().string("X-Runtime-Model-Rejection","RUNTIME_TOKEN_QUOTA_EXHAUSTED"));
        verify(tasks).requestNativeModelBudgetStop(any(),eq("task"),eq(token));
    }
    @Test void signedCrossRunCapabilityStillNeedsExactDurableBinding()throws Exception{
        request(grant(System.currentTimeMillis()+60000,"other"),"{}").andExpect(status().isForbidden());verifyNoInteractions(internet,skills);
    }
    @Test void listsOnlyTaskAuthorizedToolsAndHandlesNotificationWithoutFakeReceipt()throws Exception{
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").andExpect(status().isOk()).andExpect(jsonPath("$.result.tools.length()").value(2));
        request(token,"{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").andExpect(status().isAccepted());
        verifyNoInteractions(internet,skills);
    }
    @Test void closedTasksAndUnknownToolsCannotDispatch()throws Exception{
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"private_sql\",\"arguments\":{}}}").andExpect(status().isForbidden());
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.CANCELLED);
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").andExpect(status().isConflict());
        verifyNoInteractions(internet,skills);
    }
    @Test void anUnknownScopedTaskIsAnAuthorizationDenialNotAServerFailure()throws Exception{
        when(tasks.contract(any(),eq("task"))).thenThrow(new CodingContractException(CodingErrorCode.NOT_FOUND,"Fixture task not found"));
        request(token,"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").andExpect(status().isForbidden());
        verifyNoInteractions(internet,skills);
    }

    @Test void dynamicModelAuthorityRequiresBoundLiveGrantAndNeverCachesCredentials()throws Exception{
        var file=directory.resolve("dynamic.json");Files.writeString(file,json.writeValueAsString(Map.of("issuerKey","k".repeat(64),"endpoint","http://127.0.0.1:1","defaultModel","model","dynamicModels",true)));
        settings=new NativeS3Settings(file.toString(),json);
        var catalog=mock(com.chatchat.api.model.PlatformModelCatalogService.class);settings.setCatalog(catalog);
        var config=new com.chatchat.common.config.ModelsConfig.ModelConnectionConfig();config.setModelName("actual-provider");config.setBaseUrl("https://provider.example/v1/chat/completions");config.setProtocol("openai");config.setApiKey("fixture-only-secret");
        when(catalog.chatModelNames()).thenReturn(List.of("selected"));when(catalog.resolveChatModel("selected")).thenReturn(new com.chatchat.common.config.ModelsConfig.ResolvedModelConnection("selected","selected",config,com.chatchat.common.config.ModelsConfig.ModelMatchType.CONFIG_KEY));
        var inputs=mock(NativeSiloTaskService.class);when(inputs.requireAuthorized(contract)).thenReturn(Map.of("selectedModel","selected"));
        var controller=new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,mock(NativeS3Evidence.class),enterprise,quota);org.springframework.test.util.ReflectionTestUtils.setField(controller,"modelInputs",inputs);
        mvc=standaloneSetup(controller).setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)).build();
        var values=new LinkedHashMap<String,Object>();values.put("version",2);values.put("tenantId","tenant");values.put("userId","user");values.put("taskId","task");values.put("expiresAt",System.currentTimeMillis()+60000);values.put("deliveryBinding",Map.of("runId","run"));values.put("modelProfile",settings.profile("selected"));values.put("runtimeModel",settings.descriptor("selected"));
        token=settings.client.signGrant(values,settings.issuerKey);when(tasks.privateState(any(),eq("task"),eq("native-s3:binding"))).thenReturn(json.valueToTree(Map.of("grant",token)));
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer invalid")).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer "+token)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.model").value("actual-provider")).andExpect(jsonPath("$.baseUrl").value("https://provider.example/v1"));
        config.setMaxTokens(-1);
        when(contract.runtimeContext()).thenReturn(Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,CodingRuntimeContext.INTERPRETATION_PLANNING));
        when(contract.budget().maxModelCalls()).thenReturn(8L);
        when(contract.budget().maxModelTokens()).thenReturn(96000L);
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer "+token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.maxTokens").value(12000));
        config.setMaxTokens(4000);
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer "+token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.maxTokens").value(4000));
        values.put("runtimeModel",Map.of("logicalName","selected","providerModel","other"));token=settings.client.signGrant(values,settings.issuerKey);when(tasks.privateState(any(),eq("task"),eq("native-s3:binding"))).thenReturn(json.valueToTree(Map.of("grant",token)));
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
        when(outcome.status()).thenReturn(CodingTaskOutcome.Status.CANCELLED);
        mvc.perform(post("/internal/runtime/native-coding/model").header("Authorization","Bearer "+token)).andExpect(status().isConflict());
    }


    @Test void invalidPageIsAnArchivedMcpErrorAndNeverReachesTheReader() throws Exception {
        var evidence=mock(NativeS3Evidence.class);
        when(evidence.bytes(any())).thenAnswer(call->json.writeValueAsBytes(call.getArgument(0)));
        var file=mock(com.chatchat.api.assets.UserAssetService.File.class);
        when(file.id()).thenReturn("receipt-file");
        when(file.sha256()).thenReturn("a".repeat(64));
        when(evidence.archive(eq(contract),anyString(),anyString(),any())).thenReturn(file);
        var scopes=mock(com.chatchat.common.retrieval.AgentResourceScopePort.class);
        var reader=mock(com.chatchat.api.runtime.coding.knowledge.CodingResourceReader.class);
        var market=new com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess(scopes,reader,json);
        when(scopes.resolve("tenant","user","agent",true)).thenReturn(Set.of(com.chatchat.common.retrieval.AgentResourcePolicy.MARKET));
        var profile=market.snapshot(contract.scope(),"agent",true);
        when(contract.runtimeContext()).thenReturn(Map.of("model",Map.of("codingEngine","OPENCODE"),
            com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess.PROFILE,profile));
        when(contract.authorization().allowedTools()).thenReturn(List.of("market_get_history"));
        var controller=new NativeRuntimeMcpController(settings,json,new CodingInvocationContext(),tasks,internet,skills,evidence,enterprise,quota);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"market",market);
        var rpc=json.valueToTree(Map.of("id",7,"jsonrpc","2.0","method","tools/call","params",
            Map.of("name","market_get_history","arguments",Map.of("limit",30,"dataset","private_input"))));
        var result=json.valueToTree(controller.mcp("Bearer "+token,rpc).getBody()).path("result");
        org.junit.jupiter.api.Assertions.assertTrue(result.path("isError").asBoolean());
        var detail=json.readTree(result.at("/content/0/text").asText());
        org.junit.jupiter.api.Assertions.assertEquals(20,detail.at("/issue/maximum").asInt());
        org.junit.jupiter.api.Assertions.assertEquals(30,detail.at("/issue/actual").asInt());
        org.junit.jupiter.api.Assertions.assertEquals("INVALID_REQUEST",result.at("/_meta/analysisReceipt/code").asText());
        org.junit.jupiter.api.Assertions.assertFalse(result.toString().contains("private_input"));
        verifyNoInteractions(reader);
        verify(evidence).archive(eq(contract),anyString(),anyString(),any());
    }
}
