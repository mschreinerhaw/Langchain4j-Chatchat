package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.tool.ToolRuntimeExecution;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HarnessToolAccessTest {
    @Test void workflowToolsAreNeitherAdvertisedNorExecutedByAnalysisHarness() {
        var invocations = new AtomicInteger();
        for (var role : List.of(com.chatchat.common.tool.ToolWorkflowRole.ASSET_DISCOVERY,
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_DISCOVERY,
                com.chatchat.common.tool.ToolWorkflowRole.TEMPLATE_EXECUTION)) {
            when(registry.getToolMetadata("arbitrary_name")).thenReturn(ToolMetadata.builder()
                .agentCompatible(true).operationType("read").metadata(Map.of("workflowContract",
                    com.chatchat.common.tool.ToolWorkflowContract.declaration(role, "configured", "typed"))).build());
            var access = new HarnessToolAccess(registry, List.of("arbitrary_name"), (name,args) -> {
                invocations.incrementAndGet(); return null;
            }, evidence, Map.of(), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
            assertThat(access.capabilities()).doesNotContain("arbitrary_name");
            assertThatThrownBy(() -> access.call(Map.of("toolName", "arbitrary_name", "arguments", Map.of()),
                new LinkedHashMap<>())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not authorized");
        }
        assertThat(invocations).hasValue(0);
    }

    @Test void workflowRoleChangesRevokePreviouslyAdvertisedCapability() {
        when(registry.getToolMetadata("reader")).thenReturn(ToolMetadata.builder()
            .agentCompatible(true).operationType("read").metadata(Map.of("inputSchema", Map.of("type", "object"))).build());
        var access = new HarnessToolAccess(registry, List.of("reader"), (name,args) -> {
            throw new AssertionError("Revoked tool must not execute");
        }, evidence, Map.of(), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
        assertThat(access.capabilities()).contains("reader");
        when(registry.getToolMetadata("reader")).thenReturn(ToolMetadata.builder()
            .agentCompatible(true).operationType("read").metadata(Map.of("workflowContract",
                com.chatchat.common.tool.ToolWorkflowContract.declaration(
                    com.chatchat.common.tool.ToolWorkflowRole.ASSET_DISCOVERY, "configured", "typed"))).build());
        assertThat(access.capabilities()).doesNotContain("reader");
        assertThatThrownBy(() -> access.call(Map.of("toolName", "reader", "arguments", Map.of()),
            new LinkedHashMap<>())).isInstanceOf(IllegalArgumentException.class);
    }
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final AnalysisEvidenceCoordinator evidence = mock(AnalysisEvidenceCoordinator.class);
    private final GovernanceIsolationScope scope = GovernanceIsolationScope.runtime("tenant", "user", "run", "request", "conversation");
    private final Map<String,Object> metadata = new LinkedHashMap<>();

    @Test void taskMarkerCannotOpenExecutionToolsInAnalysisContinuation() {
        when(registry.getToolMetadata("registered_executor")).thenReturn(ToolMetadata.builder()
            .agentCompatible(true).operationType("execute").build());
        var invocations = new java.util.concurrent.atomic.AtomicInteger();
        var access = new HarnessToolAccess(registry, List.of("registered_executor"), (name,args) -> {
            invocations.incrementAndGet();
            return new ToolRuntimeExecution(ToolOutput.success(Map.of()), null, null, "success", Map.of());
        }, evidence, Map.of("modelNativeTask", true), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> access.call(
            Map.of("toolName", "registered_executor", "arguments", Map.of()), new LinkedHashMap<>()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not authorized");
        assertThat(invocations).hasValue(0);
    }

    @Test void acquiredEvidenceRemainsBoundAfterAnInvalidAccessRequest() {
        when(registry.getToolMetadata("discovery")).thenReturn(ToolMetadata.builder()
            .agentCompatible(true).operationType("read").build());
        when(evidence.project(any(), anyMap())).thenReturn(new AnalysisEvidenceCoordinator.Projection(List.of(), List.of()));
        var access = new HarnessToolAccess(registry, List.of("discovery"), (name, args) ->
            new ToolRuntimeExecution(ToolOutput.success(Map.of("asset", "authorized-asset-A")), null, null, "success", Map.of()),
            evidence, Map.of(), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
        var sources = new LinkedHashMap<String, AnalysisEvidenceCoordinator.Dataset>();
        var receipt = access.call(Map.of("toolName", "discovery", "arguments", Map.of()), sources);
        assertThat(receipt).containsEntry("status", "SUCCESS");
        var firstReferences = List.copyOf(sources.keySet());
        assertThatThrownBy(() -> access.call(Map.of("toolName", "unregistered", "arguments", Map.of()), sources))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not authorized");
        assertThat(sources.keySet()).containsExactlyElementsOf(firstReferences);
        assertThat(sources.values()).anySatisfy(source -> assertThat(source.handle().readPage(0, 1).rows().toString())
            .contains("authorized-asset-A"));
        assertThat(metadata).containsEntry("harnessToolCalls", 1);
    }

    @Test void approvedToolResultCanBeReadThroughItsScopedQueryableHandle() {
        when(registry.getToolMetadata("read_tool")).thenReturn(ToolMetadata.builder().agentCompatible(true).operationType("read")
            .metadata(Map.of("inputSchema", Map.of("type", "object"))).build());
        when(evidence.project(any(), anyMap())).thenReturn(new AnalysisEvidenceCoordinator.Projection(
            List.of(new AnalysisEvidenceCoordinator.Dataset("provider_result", Map.of(), List.of(Map.of("value", 7)))), List.of()));
        var calls = new AtomicInteger();
        var access = new HarnessToolAccess(registry, List.of("read_tool"), (name, args) -> {
            calls.incrementAndGet();
            assertThat(args).containsEntry("dataset", "registered");
            return new ToolRuntimeExecution(ToolOutput.success(Map.of("rows", List.of(Map.of("value", 7)))), null, null, "success", Map.of());
        }, evidence, Map.of(), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
        var sources = new LinkedHashMap<String, AnalysisEvidenceCoordinator.Dataset>();
        sources.put("initial", new AnalysisEvidenceCoordinator.Dataset("initial", Map.of(), List.of(Map.of("seed", 1))));
        var receipt = access.call(Map.of("toolName", "read_tool", "arguments", Map.of("dataset", "registered")), sources);
        var result = sources.values().stream().filter(dataset -> !dataset.reference().equals("initial")).findFirst().orElseThrow();
        assertThat(receipt).containsEntry("status", "SUCCESS");
        assertThat(result.handle().readPage(0, 1).rows()).singleElement().satisfies(row ->
            assertThat(((Number) row.get("value")).intValue()).isEqualTo(7));
        assertThat(metadata).containsEntry("harnessToolCalls", 1);
        assertThat(calls).hasValue(1);
    }

    @Test void unauthorizedWritesAndBudgetOverflowNeverInvokeExecution() {
        when(registry.getToolMetadata("read_tool")).thenReturn(ToolMetadata.builder().agentCompatible(true).operationType("read").build());
        when(registry.getToolMetadata("write_tool")).thenReturn(ToolMetadata.builder().agentCompatible(true).operationType("write").build());
        AtomicInteger calls = new AtomicInteger();
        var access = new HarnessToolAccess(registry, List.of("read_tool", "write_tool"), (name,args) -> {
            calls.incrementAndGet(); throw new AssertionError("No execution permitted");
        }, evidence, Map.of("mcpWorkflow", Map.of("executionStrategy", Map.of("maxSteps", 2))), metadata,
            scope, AnalysisEvidenceSpillStore.disabled(), 2);
        assertThatThrownBy(() -> access.call(Map.of("toolName", "unregistered", "arguments", Map.of()), new LinkedHashMap<>()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not authorized");
        assertThatThrownBy(() -> access.call(Map.of("toolName", "write_tool", "arguments", Map.of()), new LinkedHashMap<>()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not authorized");
        assertThatThrownBy(() -> access.call(Map.of("toolName", "read_tool", "arguments", Map.of()), new LinkedHashMap<>()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("budget exhausted");
        assertThat(calls).hasValue(0);
    }

    @Test void approvedDifferentParametersUseIndependentToolCallsWhileOldEvidenceRemainsReadable() {
        when(registry.getToolMetadata("read_tool")).thenReturn(ToolMetadata.builder().agentCompatible(true).operationType("read").build());
        when(evidence.project(any(), anyMap())).thenReturn(new AnalysisEvidenceCoordinator.Projection(
            List.of(new AnalysisEvidenceCoordinator.Dataset("result", Map.of(), List.of(Map.of("value", 7)))), List.of()));
        var arguments = new ArrayList<Map<String, Object>>();
        var access = new HarnessToolAccess(registry, List.of("read_tool"), (name, args) -> {
            arguments.add(args);
            return new ToolRuntimeExecution(ToolOutput.success(Map.of("value", 7)), null, null, "success", Map.of());
        }, evidence, Map.of(), metadata, scope, AnalysisEvidenceSpillStore.disabled(), 0);
        var sources = new LinkedHashMap<String, AnalysisEvidenceCoordinator.Dataset>();
        var seed = new AnalysisEvidenceCoordinator.Dataset("initial", Map.of(), List.of(Map.of("seed", 1)));
        sources.put(seed.reference(), seed);
        for (int sample : List.of(1, 2)) {
            var receipt = access.call(Map.of("toolName", "read_tool", "arguments", Map.of("sample", sample)), sources);
            assertThat(receipt).containsEntry("status", "SUCCESS");
            assertThat(sources.get("initial").handle().readPage(0, 1).rows()).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("seed", 1));
        }
        assertThat(arguments).containsExactly(Map.of("sample", 1), Map.of("sample", 2));
        assertThat(metadata).containsEntry("harnessToolCalls", 2).doesNotContainKey("publicationState");
    }
}
