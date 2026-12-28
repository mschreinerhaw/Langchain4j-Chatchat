package com.chatchat.api.controller.agent;

import com.chatchat.agents.runtime.coding.*;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LightCodingMonitorControlTest {
    @Test void workerInventoryRequiresTaskManager(){
        assertThatThrownBy(()->controller.workers(request("tenant","owner")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                ex->assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }
    final DurableCodingTaskService tasks=mock(DurableCodingTaskService.class);
    final CodingAgentSPI coding=mock(CodingAgentSPI.class);
    final CodingInvocationContext identity=new CodingInvocationContext();
    final KernelDataScope owner=new KernelDataScope("tenant","owner",null,null,"run",null,Map.of());
    @SuppressWarnings("unchecked") final ObjectProvider<UserAssetService> assets=mock(ObjectProvider.class);
    @SuppressWarnings("unchecked") final LightCodingMonitorController controller=new LightCodingMonitorController(
        tasks,identity,null,null,mock(ObjectProvider.class),mock(ObjectProvider.class),assets,coding);
    MockHttpServletRequest request(String tenant,String user){var r=new MockHttpServletRequest();if(tenant!=null)r.setAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID,tenant);if(user!=null)r.setAttribute(ApiAuthenticationFilter.CURRENT_USER_ID,user);return r;}
    void contract(){var c=mock(CodingTaskContract.class);when(c.scope()).thenReturn(owner);when(tasks.contract(any(),eq("task"))).thenReturn(c);}
    CodingTaskOutcome outcome(CodingTaskOutcome.Status status){var o=mock(CodingTaskOutcome.class);when(o.status()).thenReturn(status);return o;}
    private UserAssetService.File input(String id,String kind,String name,long size,String hash,String source){
        return new UserAssetService.File(id,kind,name,"text/plain",hash,size,"AVAILABLE","task","run",source,1L);
    }
    private Map<?,?> inventory(List<UserAssetService.File> originals,List<UserAssetService.File> mounts){
        contract();
        var result=outcome(CodingTaskOutcome.Status.RUNNING);
        when(result.validationStatus()).thenReturn(CodingTaskOutcome.ValidationStatus.NOT_RUN);
        when(tasks.get(any(),eq("task"))).thenReturn(result);
        var service=mock(UserAssetService.class);
        when(assets.getIfAvailable()).thenReturn(service);
        when(service.list(any(),eq(UserAssetService.Kind.CONTEXT),eq("task"),eq(100))).thenReturn(originals);
        when(service.list(any(),eq(UserAssetService.Kind.DATASET),eq("task"),eq(100))).thenReturn(mounts);
        return (Map<?,?>)controller.artifacts(request("tenant","owner"),"run","task").getData();
    }
    @Test void studioInputsAreCountedOnceAndKeepTheirMountedDownloads(){
        var context=input("ctx","CONTEXT","studio-context.txt",1752,"a","studio-source-context:task");
        var source=input("src","CONTEXT","query.sql",10835,"b","studio-source:task:1");
        var mounts=List.of(input("m1","DATASET","query.sql",10835,"b","coding-node-input:src:epoch"),
            input("m2","DATASET","studio-context.txt",1752,"a","coding-node-input:ctx"));
        var view=inventory(List.of(context,source),mounts);
        assertThat(view.get("dataSupplyFiles")).isEqualTo(2);
        assertThat(view.get("dataSupplyBytes")).isEqualTo(12587L);
        assertThat(view.get("duplicateAssetRegistrations")).isEqualTo(2);
        assertThat(view.get("files")).isEqualTo(mounts);
    }
    @Test void matchingBytesWithoutProvenanceOrMismatchedHashesAreNotFolded(){
        var source=input("src","CONTEXT","script.py",42,"a","studio-python:task");
        var view=inventory(List.of(source),List.of(
            input("m1","DATASET","script.py",42,"a","coding-node-input:other:epoch"),
            input("m2","DATASET","script.py",42,"b","coding-node-input:src:epoch")));
        assertThat(view.get("dataSupplyFiles")).isEqualTo(3);
        assertThat(view.get("duplicateAssetRegistrations")).isEqualTo(0);
    }
    @Test void ownerStopRoutesThroughSpiAndReconcilesWithoutSubmittingAnotherTask(){
        contract();var running=outcome(CodingTaskOutcome.Status.RUNNING);var cancelled=outcome(CodingTaskOutcome.Status.CANCELLED);
        when(tasks.get(any(),eq("task"))).thenReturn(running,running,cancelled);
        when(coding.cancel(any(),eq("task"),anyString())).thenAnswer(call->{identity.require(call.getArgument(0),CodingTaskAccess.Action.STOP);return running;});
        var result=(Map<?,?>)controller.cancel(request("tenant","owner"),"run","task").getData();
        assertThat(result.get("stopState")).isEqualTo("TERMINAL");assertThat(result.get("outcome")).isSameAs(cancelled);
        verify(coding).resume(any(),eq("task"));verify(coding,never()).submit(any());
    }
    @Test void unknownStopRemainsPendingEvenWhenNodeRecoveryFails(){
        contract();var running=outcome(CodingTaskOutcome.Status.RUNNING);when(tasks.get(any(),eq("task"))).thenReturn(running);
        when(coding.resume(any(),eq("task"))).thenThrow(new IllegalStateException("Node unavailable"));
        var result=(Map<?,?>)controller.cancel(request("tenant","owner"),"run","task").getData();
        assertThat(result.get("stopState")).isEqualTo("STOPPING");verify(coding).cancel(any(),eq("task"),anyString());
    }
    @Test void alreadyTerminalTaskIsIdempotentAndNeverTouchesNode(){
        contract();var completed=outcome(CodingTaskOutcome.Status.COMPLETED);when(tasks.get(any(),eq("task"))).thenReturn(completed);
        controller.cancel(request("tenant","owner"),"run","task");verifyNoInteractions(coding);
    }
    @Test void tenantUserAndRunMismatchAreDeniedBeforeAnyCancellation(){
        contract();
        for(var pair:List.of(List.of("other","owner","run"),List.of("tenant","other","run"),List.of("tenant","owner","other")))
            assertThatThrownBy(()->controller.cancel(request(pair.get(0),pair.get(1)),pair.get(2),"task")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->controller.cancel(request(null,null),"run","task")).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(coding);verify(tasks,never()).get(any(),anyString());
    }

    @Test
    void historicalModelErrorRemainsOriginalAndOwnerScoped() throws Exception {
        var contract=mock(CodingTaskContract.class);
        when(contract.scope()).thenReturn(owner);
        when(contract.runtimeContext()).thenReturn(Map.of());
        when(contract.schemaVersion()).thenReturn(CodingProtocol.WORKSPACE_VERSION);
        when(contract.metadataRefs()).thenReturn(List.of(com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.PROFILE));
        var output=mock(CodingTaskContract.OutputContract.class);
        when(output.resultFormat()).thenReturn(CodingTaskContract.ResultFormat.WORKSPACE_FILES);
        when(contract.outputContract()).thenReturn(output);
        when(contract.objective()).thenReturn(new CodingTaskContract.Objective("Analyze",List.of("RESULT"),List.of("criterion")));
        when(tasks.contract(any(),eq("task"))).thenReturn(contract);
        var failed=outcome(CodingTaskOutcome.Status.FAILED);
        when(tasks.get(owner,"task")).thenReturn(failed);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        when(tasks.nativeTelemetry(owner,"task","model")).thenReturn(List.of(mapper.readTree(
            "{\"status\":\"FAILED\",\"httpStatus\":400,\"providerRequestId\":\"provider-id\"}")));
        var projection=mock(com.chatchat.api.runtime.coding.monitor.CodingMonitorProjection.class);
        when(projection.recentClineErrors(owner,"task")).thenReturn(List.of(
            Map.of("detailAssetId","error-asset","sequence",4,"sessionId","cline-session")));
        @SuppressWarnings("unchecked") ObjectProvider<UserAssetService> provider=mock(ObjectProvider.class);
        var assets=mock(UserAssetService.class);
        when(provider.getIfAvailable()).thenReturn(assets);
        byte[] bytes=mapper.writeValueAsBytes(Map.of("eventType","model.error","payload",Map.of("error",Map.of(
            "message","Custom upstream message\nhttps://example.test/help Authorization: Bearer secret-token",
            "stack","private stack"))));
        when(assets.get(UserAssetService.Owner.of(owner),"error-asset")).thenReturn(new UserAssetService.File(
            "error-asset","LOG","receipt.json","application/octet-stream","",bytes.length,"AVAILABLE","task","run",null,0));
        when(assets.readTask(owner,"task","error-asset")).thenReturn(bytes);
        var monitor=new LightCodingMonitorController(tasks,identity,projection,null,mock(ObjectProvider.class),
            mock(ObjectProvider.class),provider,coding);
        assertThatThrownBy(()->monitor.task(request("other","owner"),"run","task")).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(assets);
        var result=(Map<?,?>)monitor.task(request("tenant","owner"),"run","task").getData();
        assertThat(mapper.writeValueAsString(result.get("clineModelErrors")))
            .contains("Custom upstream message","https://example.test/help","cline-session","[REDACTED]")
            .doesNotContain("secret-token","private stack");
        assertThat(mapper.writeValueAsString(result.get("modelReceipts"))).contains("provider-id");
    }

    @Test
    void monitorBlocksRawNativeJournalsEvenForTheTaskOwner() {
        contract();
        @SuppressWarnings("unchecked") ObjectProvider<UserAssetService> provider=mock(ObjectProvider.class);
        var assets=mock(UserAssetService.class);
        when(provider.getIfAvailable()).thenReturn(assets);
        when(assets.get(UserAssetService.Owner.of(owner),"journal")).thenReturn(new UserAssetService.File(
            "journal","LOG","native-core-events.json","application/json","",100,"AVAILABLE","task","run",null,0));
        var monitor=new LightCodingMonitorController(tasks,identity,null,null,mock(ObjectProvider.class),
            mock(ObjectProvider.class),provider,coding);
        assertThatThrownBy(()->monitor.content(request("tenant","owner"),"run","task","journal",false,null,null))
            .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void terminalPagesRedactBeforeSlicingAndPreserveSurrogatePairs() throws Exception {
        contract();
        @SuppressWarnings("unchecked") ObjectProvider<UserAssetService> provider=mock(ObjectProvider.class);
        var assets=mock(UserAssetService.class);
        when(provider.getIfAvailable()).thenReturn(assets);
        String prefix="x".repeat(16_383);
        String log=prefix+"🚀\napi_key=private-test-value\nlast line";
        byte[] bytes=log.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(assets.get(UserAssetService.Owner.of(owner),"stdout")).thenReturn(new UserAssetService.File(
            "stdout","LOG","command-record-stdout.txt","text/plain","",bytes.length,"AVAILABLE","task","run",null,0));
        when(assets.readTask(any(),eq("task"),eq("stdout"))).thenReturn(bytes);
        var monitor=new LightCodingMonitorController(tasks,identity,null,null,mock(ObjectProvider.class),
            mock(ObjectProvider.class),provider,coding);
        var first=monitor.content(request("tenant","owner"),"run","task","stdout",false,"terminal",0);
        assertThat(first.getHeaders().getFirst("X-Terminal-Next-Offset")).isEqualTo("16383");
        var second=monitor.content(request("tenant","owner"),"run","task","stdout",false,"terminal",16_383);
        var output=new java.io.ByteArrayOutputStream();
        second.getBody().writeTo(output);
        assertThat(output.toString(java.nio.charset.StandardCharsets.UTF_8))
            .isEqualTo("🚀\napi_key=[REDACTED]\nlast line");
    }

    @Test
    void htmlArtifactCanBePreviewedButCannotBeDownloadedFromMonitor() {
        contract();
        @SuppressWarnings("unchecked") ObjectProvider<UserAssetService> provider = mock(ObjectProvider.class);
        var assets = mock(UserAssetService.class);
        when(provider.getIfAvailable()).thenReturn(assets);
        when(assets.get(UserAssetService.Owner.of(owner), "html")).thenReturn(new UserAssetService.File(
            "html", "ARTIFACT", "analysis.bin", "text/html ; charset=UTF-8", "", 100,
            "AVAILABLE", "task", "run", null, 0));
        var monitor = new LightCodingMonitorController(tasks, identity, null, null, mock(ObjectProvider.class),
            mock(ObjectProvider.class), provider, coding);
        var request = request("tenant", "owner");

        assertThatThrownBy(() -> monitor.content(request, "run", "task", "html", true,null,null))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(monitor.content(request, "run", "task", "html", false,null,null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void sealedNativeCodingHtmlIsAnOwnerScopedAttachment() {
        var contract=mock(CodingTaskContract.class);
        when(contract.scope()).thenReturn(owner);
        when(contract.runtimeContext()).thenReturn(Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC"));
        when(contract.schemaVersion()).thenReturn(CodingProtocol.WORKSPACE_VERSION);
        when(contract.metadataRefs()).thenReturn(List.of(com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.PROFILE));
        var output=mock(CodingTaskContract.OutputContract.class);
        when(output.resultFormat()).thenReturn(CodingTaskContract.ResultFormat.WORKSPACE_FILES);
        when(contract.outputContract()).thenReturn(output);
        when(tasks.contract(any(),eq("task"))).thenReturn(contract);
        @SuppressWarnings("unchecked") ObjectProvider<UserAssetService> provider=mock(ObjectProvider.class);
        var assets=mock(UserAssetService.class);
        when(provider.getIfAvailable()).thenReturn(assets);
        when(assets.get(UserAssetService.Owner.of(owner),"html")).thenReturn(new UserAssetService.File(
            "html","ARTIFACT","index.html","text/html","",6_000_000,
            "AVAILABLE","task","run","coding-node:v1:output/index.html",0));
        var monitor=new LightCodingMonitorController(tasks,identity,null,null,mock(ObjectProvider.class),
            mock(ObjectProvider.class),provider,coding);
        var response=monitor.content(request("tenant","owner"),"run","task","html",true,null,null);
        assertThat(response.getHeaders().getContentDisposition().getType()).isEqualTo("attachment");
        assertThat(response.getHeaders().getContentType()).isEqualTo(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM);
        assertThatThrownBy(()->monitor.content(request("tenant","other"),"run","task","html",true,null,null))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error->assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }
}
