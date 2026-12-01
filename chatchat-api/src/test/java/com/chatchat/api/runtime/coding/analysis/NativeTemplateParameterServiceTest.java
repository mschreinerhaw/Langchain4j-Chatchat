package com.chatchat.api.runtime.coding.analysis;

import com.chatchat.agents.orchestration.retrieval.ClineDiscoveryPort;
import com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.Selection;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeTemplateParameterServiceTest {
    @Test void activePlanningCheckpointPreventsASecondNativeTask() {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), new ObjectMapper(), "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        when(coding.hasActivePlanningCheckpoint(scope)).thenReturn(true);

        assertThatThrownBy(() -> service.propose(scope, "model", 7, "Read published data.",
            List.of(Map.of("templateId", "published")), Selection.MATCHING_CANDIDATES, () -> false))
            .isInstanceOf(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.ContinuationRequiredException.class);

        verify(coding).hasActivePlanningCheckpoint(scope);
        verifyNoMoreInteractions(coding);
        verifyNoInteractions(assets);
    }

    @Test void handsClineTheOriginalQuestionSeparatelyFromLongTemplateDescriptors() throws Exception {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), json, "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var captured = new LinkedHashMap<String, byte[]>();
        String question = "Show current positions for portfolio 004271.";
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.empty());
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        when(assets.store(any(), any(), eq("task"), eq("run"), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                captured.put(name, bytes);
                return file(name, bytes);
            });
        when(coding.submit(eq(scope), anyString(), anyList(), anyString(), eq("model"), anyList(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("task", "run", null));
        var argument = Map.of("value", "004271", "source", "user_query", "evidence", Map.of("quote", "004271"));
        var proposal = Map.<String, Object>of(
            "protocol_version", "template_parameter_protocol_v2", "template_id", "portfolio-template",
            "arguments", Map.of("portfolio", argument), "unresolved_parameters", List.of("asOf"));
        byte[] result = json.writeValueAsBytes(Map.of("parameterProtocols", List.of(proposal)));
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("template-parameters.json", result))));
        when(assets.readTask(scope, "task", "template-parameters.json")).thenReturn(result);
        var template = Map.<String, Object>of("templateId", "portfolio-template",
            "description", "Long published catalog metadata. ".repeat(150));

        assertThat(service.propose(scope, "model", 7, question, List.of(template),
            Selection.ALL_PUBLISHED, () -> false)).containsExactly(proposal);

        var questionPayload = json.readTree(captured.get("user-question.json"));
        assertThat(questionPayload.path("question").asText()).isEqualTo(question);
        byte[] templateBytes = captured.get("template-input.json");
        assertThat(templateBytes).hasSizeGreaterThan(2400);
        var templatePayload = json.readTree(templateBytes);
        assertThat(templatePayload.has("question")).isFalse();
        assertThat(templatePayload.path("templates").get(0).path("templateId").asText()).isEqualTo("portfolio-template");
        verify(coding).submit(eq(scope), startsWith("template-parameter-extraction-question-file-v1-"),
            eq(List.of("user-question.json", "template-input.json", "SKILL.md")),
            argThat(instruction -> instruction.contains("first from input/data/0/user-question.json")
                && instruction.contains("input/data/1/template-input.json")
                && instruction.contains("input/data/2/SKILL.md")
                && !instruction.contains(question)),
            eq("model"), eq(List.of("RESULT")), anyMap());
    }

    @Test void deliversTheWholeCatalogAsTypeGroupedFilesInOneNativeTask() throws Exception {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), json, "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var captured = new LinkedHashMap<String, byte[]>();
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.empty());
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        when(assets.store(any(), any(), eq("task"), eq("run"), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                captured.put(name, bytes);
                return file(name, bytes);
            });
        when(coding.submit(eq(scope), anyString(), anyList(), anyString(), eq("model"), anyList(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("task", "run", null));
        byte[] selection = json.writeValueAsBytes(Map.of(
            "selectedAssetIds", List.of("asset-149"), "selectionStatus", "MATCHED"));
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("asset-discovery.json", selection))));
        when(assets.readTask(scope, "task", "asset-discovery.json")).thenReturn(selection);
        var cards = IntStream.range(0, 150)
            .mapToObj(i -> Map.of("assetId", "asset-" + i, "type", i < 110 ? "ssh_host" : "sql_datasource",
                "name", i == 149 ? "LiveData\u6d4b\u8bd5\u5e93_223" : "Fixture " + i))
            .toList();

        assertThat(service.propose(scope, "model", 7, ClineDiscoveryPort.Stage.CONFIRM_ASSETS,
            Map.of("question", "Inspect LiveData\u6d4b\u8bd5\u5e93_223 InnoDB", "catalogVersion", "v1", "candidates", cards), () -> false))
            .containsEntry("selectedAssetIds", List.of("asset-149"));

        var manifest = json.readTree(captured.get("discovery-input.json"));
        assertThat(manifest.path("authorizedAssetCount").asInt()).isEqualTo(150);
        assertThat(manifest.has("candidates")).isFalse();
        var ids = new java.util.LinkedHashSet<String>();
        for (var part : manifest.path("catalogFiles")) {
            byte[] bytes = captured.get(part.path("fileName").asText());
            assertThat(UserAssetService.hash(bytes)).isEqualTo(part.path("sha256").asText());
            var rows = json.readTree(bytes);
            assertThat(rows.size()).isEqualTo(part.path("count").asInt());
            for (var row : rows) {
                assertThat(row.path("type").asText()).isEqualTo(part.path("assetType").asText());
                assertThat(ids.add(row.path("assetId").asText())).isTrue();
                if ("asset-149".equals(row.path("assetId").asText()))
                    assertThat(row.path("name").asText()).isEqualTo("LiveData\u6d4b\u8bd5\u5e93_223");
            }
        }
        assertThat(ids).hasSize(150).contains("asset-149");
        verify(coding).submit(eq(scope), anyString(), argThat(files -> files.size() == 6),
            anyString(), eq("model"), anyList(), anyMap());
    }

    @Test void rejectsTamperedOrAmbiguousNativeProposalsBeforeAdmission() {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), new ObjectMapper(), "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.of(Map.of()));
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        String fileName = "asset-discovery.json";
        byte[] sealed = "{\"selectionStatus\":\"MATCHED\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] changed = "{\"selectionStatus\":\"UNKNOWN\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file(fileName, sealed))));
        when(assets.readTask(scope, "task", fileName)).thenReturn(changed);
        var input = Map.<String, Object>of("question", "inspect authorized asset");

        assertThatThrownBy(() -> service.propose(scope, "model", 1,
            ClineDiscoveryPort.Stage.CONFIRM_ASSETS, input, () -> false))
            .isInstanceOf(SecurityException.class).hasMessageContaining("integrity");

        byte[] duplicate = "{\"selectionStatus\":\"MATCHED\",\"selectionStatus\":\"UNKNOWN\"}"
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file(fileName, duplicate))));
        when(assets.readTask(scope, "task", fileName)).thenReturn(duplicate);
        assertThatThrownBy(() -> service.propose(scope, "model", 1,
            ClineDiscoveryPort.Stage.CONFIRM_ASSETS, input, () -> false))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("Invalid Cline parameter artifact");
    }

    @Test void exposesEvidencePublicationFailureWithoutAdmittingAnyProposal() {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), new ObjectMapper(), "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.of(Map.of()));
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "FAILED", "reasonCode", "EVIDENCE_COMMIT_FAILED"));

        assertThatThrownBy(() -> service.propose(scope, "model", 1, ClineDiscoveryPort.Stage.CONFIRM_ASSETS,
            Map.of("question", "inspect authorized asset"), () -> false))
            .isInstanceOf(com.chatchat.agents.orchestration.tool.ClineTemplateParameterPort.EvidencePublicationException.class);
        verifyNoInteractions(assets);
    }

    @Test void normalizesExtraEvidenceOnlyForAnAuthorizedParameterlessProposal() throws Exception {
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(
            mock(NativeCodingTasks.class), mock(UserAssetService.class), new CodingInvocationContext(), json, "");
        var authorized = List.of(Map.<String, Object>of("templateId", "published-check"));
        var proposal = json.readTree("""
            {"parameterProtocols":[{
              "protocol_version":"template_parameter_protocol_v2",
              "template_id":"published-check",
              "arguments":{},
              "unresolved_parameters":[],
              "evidence":{"source":"catalog"}
            }]}
            """);
        assertThat(service.protocols(proposal, authorized, Selection.ALL_PUBLISHED)).singleElement()
            .satisfies(item -> assertThat(item).containsEntry("template_id", "published-check")
                .containsEntry("arguments", Map.of()).doesNotContainKey("evidence"));

        assertThatThrownBy(() -> service.protocols(proposal, List.of(), Selection.ALL_PUBLISHED))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unauthorized");
        var row = (com.fasterxml.jackson.databind.node.ObjectNode) proposal.path("parameterProtocols").get(0);
        row.putObject("arguments").putObject("resource").put("value", "unverified");
        assertThatThrownBy(() -> service.protocols(proposal, authorized, Selection.ALL_PUBLISHED))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid");
    }

    private static UserAssetService.File file(String name, byte[] bytes) {
        return new UserAssetService.File(name, "CONTEXT", name, "application/json",
            UserAssetService.hash(bytes), bytes.length, "READY", "task", "run", name, 0);
    }
}
