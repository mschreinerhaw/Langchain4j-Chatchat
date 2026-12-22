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
    @Test void explicitReferencesAreRestrictedToTheSuppliedCatalog() {
        var coding=mock(NativeCodingTasks.class);
        var assets=mock(UserAssetService.class);
        var service=new NativeTemplateParameterService(coding,assets,new CodingInvocationContext(),new ObjectMapper(),"");
        var scope=new KernelDataScope("tenant","user","request","conversation","run",null,Map.of());
        var candidate=Map.<String,Object>of("templateId","published");
        var context=Map.<String,Object>of("scope","runtime-capabilities");
        assertThat(service.selectTemplates(scope,"model",0,"read\ntoolId=published",List.of(candidate),context,()->false,null))
            .containsExactly(candidate);
        for(String invalid:List.of("toolId=other","toolId=published\ntoolId=other"))
            assertThatThrownBy(()->service.selectTemplates(scope,"model",0,invalid,List.of(candidate),context,()->false,null))
                .isInstanceOf(IllegalArgumentException.class);
        var input=new LinkedHashMap<String,Object>(Map.of("question","assetId=target","catalogVersion","1",
            "candidates",List.of(Map.of("assetId","target"))));
        assertThat(service.propose(scope,"model",0,ClineDiscoveryPort.Stage.CONFIRM_ASSETS,input,()->false))
            .containsEntry("selectedAssetIds",List.of("target"));
        input.put("question","assetId=other");
        assertThatThrownBy(()->service.propose(scope,"model",0,ClineDiscoveryPort.Stage.CONFIRM_ASSETS,input,()->false))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(coding,assets);
    }


    @Test void doesNotStartClineWhenPublishedTemplatesAcceptNoParameters() {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), new ObjectMapper(), "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var noParameters = Map.of("type", "object", "properties", Map.of(), "required", List.of());

        assertThat(service.proposeFromCatalog(scope, "model", 7, "Show status",
            List.of(Map.of("templateId", "status", "parameterSchema", noParameters)), Map.of(),
            Selection.ALL_PUBLISHED, () -> false)).containsExactly(
                Map.of("protocol_version", "template_parameter_protocol_v2", "template_id", "status",
                    "arguments", Map.of(), "unresolved_parameters", List.of()));
        verifyNoInteractions(coding, assets);
    }

    @Test void bindsOnlySelectedTemplatesInAnIndependentNativeTask() throws Exception {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), json, "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var captured = new LinkedHashMap<String, byte[]>();
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.empty());
        when(coding.taskIdentity(eq(scope), startsWith("catalog-selection-"))).thenReturn("selection-task");
        when(coding.taskIdentity(eq(scope), startsWith("template-parameter-extraction-"))).thenReturn("binding-task");
        when(assets.store(any(), any(), anyString(), eq("run"), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                captured.put(call.getArgument(2) + "/" + name, bytes);
                return file(name, bytes);
            });
        when(coding.submit(eq(scope), startsWith("catalog-selection-"), anyList(), anyString(), eq("model"), anyList(), anyMap(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("selection-task", "run", null));
        when(coding.submit(eq(scope), startsWith("template-parameter-extraction-"), anyList(), anyString(), eq("model"), anyList(), anyMap(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("binding-task", "run", null));
        byte[] selection = json.writeValueAsBytes(Map.of("selectedTemplateIds", List.of("position-template", "parameterless-template")));
        when(coding.await(eq(scope), eq("selection-task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("catalog-selection.json", selection))));
        when(assets.readTask(scope, "selection-task", "catalog-selection.json")).thenReturn(selection);
        var proposal = Map.<String, Object>of("protocol_version", "template_parameter_protocol_v2",
            "template_id", "position-template", "arguments", Map.of(), "unresolved_parameters", List.of("portfolio"));
        byte[] parameters = json.writeValueAsBytes(Map.of("parameterProtocols", List.of(proposal)));
        when(coding.await(eq(scope), eq("binding-task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("template-parameters.json", parameters))));
        when(assets.readTask(scope, "binding-task", "template-parameters.json")).thenReturn(parameters);
        var templates = new java.util.ArrayList<>(List.of(Map.<String, Object>of("templateId", "position-template"),
            Map.<String, Object>of("templateId", "activity-template"),
            Map.<String, Object>of("templateId", "parameterless-template", "parameterSchema",
                Map.of("type", "object", "properties", Map.of(), "required", List.of()))));
        for (int i = 0; i < 24; i++) {
            templates.add(Map.of("templateId", "other-template-" + i, "description", "Catalog description. ".repeat(250)));
        }
        var workflow = List.of(Map.<String,Object>of("tool","position-template","required",true,"dependsOnTools",List.of()));
        var context = Map.<String, Object>of("selectedAssets", List.of(Map.of("assetId", "target")), "workflow", workflow);

        assertThat(service.proposeFromCatalog(scope, "model", 7, "Show positions", templates, context,
            Selection.MATCHING_CANDIDATES, () -> false)).containsExactly(proposal,
                Map.of("protocol_version", "template_parameter_protocol_v2", "template_id", "parameterless-template",
                    "arguments", Map.of(), "unresolved_parameters", List.of()));
        var manifest = json.readTree(captured.get("selection-task/catalog-manifest.json"));
        assertThat(manifest.path("authorizedTemplateCount").asInt()).isEqualTo(templates.size());
        assertThat(manifest.path("catalogFiles").size()).isGreaterThan(1);
        var delivered = new java.util.ArrayList<String>();
        for (var page : manifest.path("catalogFiles")) {
            byte[] bytes = captured.get("selection-task/" + page.path("fileName").asText());
            assertThat(page.path("sha256").asText()).isEqualTo(UserAssetService.hash(bytes));
            var rows = json.readTree(bytes);
            assertThat(rows.size()).isEqualTo(page.path("count").asInt());
            if ("workflow".equals(page.path("catalogType").asText())) {
                assertThat(rows).isEqualTo(json.valueToTree(workflow));
            } else {
                rows.forEach(row -> delivered.add(row.path("templateId").asText()));
            }
        }
        assertThat(captured).containsKey("selection-task/catalog-read.py");
        assertThat(manifest.path("catalogReader").asText()).endsWith("/catalog-read.py");
        assertThat(delivered).containsExactlyElementsOf(templates.stream().map(row -> (String) row.get("templateId")).toList());
        var binding = json.readTree(captured.get("binding-task/template-input.json"));
        assertThat(binding.path("templates")).hasSize(1);
        assertThat(binding.path("templates").get(0).path("templateId").asText()).isEqualTo("position-template");

        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.of(Map.of()));
        var injected = new LinkedHashMap<>(proposal);
        injected.put("template_id", "activity-template");
        byte[] unselected = json.writeValueAsBytes(Map.of("parameterProtocols", List.of(injected)));
        when(coding.await(eq(scope), eq("binding-task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("template-parameters.json", unselected))));
        when(assets.readTask(scope, "binding-task", "template-parameters.json")).thenReturn(unselected);
        assertThatThrownBy(() -> service.proposeFromCatalog(scope, "model", 7, "Show positions", templates, context,
            Selection.MATCHING_CANDIDATES, () -> false)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unauthorized");

        byte[] invalid = json.writeValueAsBytes(Map.of("selectedTemplateIds", List.of("unknown-template")));
        when(coding.await(eq(scope), eq("selection-task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("catalog-selection.json", invalid))));
        when(assets.readTask(scope, "selection-task", "catalog-selection.json")).thenReturn(invalid);
        assertThatThrownBy(() -> service.proposeFromCatalog(scope, "model", 7, "Show positions", templates, context,
            Selection.MATCHING_CANDIDATES, () -> false)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unauthorized");
        verify(coding, times(2)).await(eq(scope), eq("binding-task"), any());
        verify(coding, times(1)).submit(eq(scope), startsWith("catalog-selection-"), anyList(), anyString(), anyString(), anyList(), anyMap(), anyMap());
        verify(coding, times(1)).submit(eq(scope), startsWith("template-parameter-extraction-"), anyList(), anyString(), anyString(), anyList(), anyMap(), anyMap());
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
        when(coding.submit(eq(scope), anyString(), anyList(), anyString(), eq("model"), anyList(), anyMap(), anyMap()))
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

        var context = Map.<String, Object>of("selectedAssets", List.of(Map.of("assetId", "target")),
            "workflowDescription", "Read the published position snapshot");
        assertThat(service.proposeFromCatalog(scope, "model", 7, question, List.of(template), context,
            Selection.ALL_PUBLISHED, () -> false)).containsExactly(proposal);

        var questionPayload = json.readTree(captured.get("user-question.json"));
        assertThat(questionPayload.path("question").asText()).isEqualTo(question);
        byte[] templateBytes = captured.get("template-input.json");
        var templatePayload = json.readTree(templateBytes);
        assertThat(templatePayload.has("question")).isFalse();
        assertThat(captured).containsOnlyKeys("user-question.json", "template-input.json", "SKILL.md");
        assertThat(templatePayload.path("templates").size()).isEqualTo(1);
        assertThat(templatePayload.path("templates").get(0).path("templateId").asText()).isEqualTo("portfolio-template");
        assertThat(templatePayload.toString()).doesNotContain("Long published catalog metadata", "selectedAssets");
        verify(coding).submit(eq(scope), startsWith("template-parameter-extraction-question-file-v2-"),
            eq(List.of("user-question.json", "template-input.json", "SKILL.md")),
            argThat(instruction -> instruction.contains("first from input/data/0/user-question.json")
                && instruction.contains("input/data/1/template-input.json")
                && instruction.contains("input/data/2/SKILL.md")
                && instruction.contains("output/template-parameters.json with the Native editor, relative to /workspace")
                && instruction.contains("submit_and_exit to validate the saved JSON")
                && !instruction.contains(question)),
            eq("model"), eq(List.of("RESULT")), anyMap(), anyMap());
    }

    @Test void searchProjectsOnlyRequestedFieldsBeforeToolBinding() throws Exception {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), json, "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var captured = new LinkedHashMap<String, byte[]>();
        when(coding.usesOpenCode("model")).thenReturn(true);
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.empty());
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        when(assets.store(any(), any(), eq("task"), eq("run"), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                captured.put(name, bytes);
                return file(name, bytes);
            });
        when(coding.submit(eq(scope), anyString(), anyList(), anyString(), eq("model"), anyList(), anyMap(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("task", "run", null));
        byte[] selection = json.writeValueAsBytes(Map.of("queryTerms", List.of("source"), "financial_data_required", true, "explanation", "unused", "selectedAssetIds", List.of("other")));
        when(coding.await(eq(scope), eq("task"), any())).thenReturn(Map.of(
            "status", "COMPLETED", "artifacts", List.of(file("asset-discovery.json", selection))));
        when(assets.readTask(scope, "task", "asset-discovery.json")).thenReturn(selection);
        assertThat(service.propose(scope,"model",1,ClineDiscoveryPort.Stage.SEARCH_TERMS,
            Map.of("maximumTerms",4),()->false)).isEqualTo(Map.of("queryTerms",List.of("source")));
        verify(coding).submit(eq(scope), anyString(), anyList(), contains("as its only field."),
            eq("model"), anyList(), anyMap(), anyMap());
    }

    @Test void deliversTheWholeCatalogAsTypeGroupedFilesInOneNativeTask() throws Exception {
        var coding = mock(NativeCodingTasks.class);
        var assets = mock(UserAssetService.class);
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(coding, assets, new CodingInvocationContext(), json, "");
        var scope = new KernelDataScope("tenant", "user", "request", "conversation", "run", null, Map.of());
        var captured = new LinkedHashMap<String, byte[]>();
        when(coding.usesOpenCode("model")).thenReturn(true);
        when(coding.snapshot(eq(scope), anyString())).thenReturn(Optional.empty());
        when(coding.taskIdentity(eq(scope), anyString())).thenReturn("task");
        when(assets.store(any(), any(), eq("task"), eq("run"), anyString(), anyString(), anyString(), any(byte[].class)))
            .thenAnswer(call -> {
                String name = call.getArgument(5);
                byte[] bytes = call.getArgument(7);
                captured.put(name, bytes);
                return file(name, bytes);
            });
        when(coding.submit(eq(scope), anyString(), anyList(), anyString(), eq("model"), anyList(), anyMap(), anyMap()))
            .thenReturn(new NativeCodingTasks.Submitted("task", "run", null));
        byte[] selection = json.writeValueAsBytes(Map.of(
            "selectedAssetIds", List.of("asset-149"), "selectionStatus", "MATCHED", "comment", "unused"));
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
            argThat(prompt -> prompt.contains("input/data/5/SKILL.md")
                && prompt.contains("input/data/4/discovery-input.json")
                && prompt.contains("output/asset-discovery.json")
                && prompt.contains("Finish the turn after saving the JSON")
                && !prompt.contains("submit_and_exit")),
            eq("model"), anyList(), anyMap(), anyMap());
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

    @Test void acceptsTheDockerDeliveryEnvelopeWithoutUsingItsMetadataAsParameterEvidence() throws Exception {
        var json = new ObjectMapper();
        var service = new NativeTemplateParameterService(
            mock(NativeCodingTasks.class), mock(UserAssetService.class), new CodingInvocationContext(), json, "");
        var top = json.createObjectNode();
        top.put("protocol_version", "template_parameter_protocol_v2");
        top.putObject("metadata").put("total_templates_selected", 8);
        var protocols = top.putArray("parameterProtocols");
        var ids = List.of("CHECK_CONTAINER_RUNTIME_OVERVIEW", "CHECK_DOCKER_IMAGES",
            "CHECK_DOCKER_NETWORKS", "CHECK_DOCKER_OVERVIEW", "CHECK_DOCKER_PS_ALL",
            "CHECK_DOCKER_STATS", "CHECK_DOCKER_SYSTEM_DF", "CHECK_DOCKER_VOLUMES");
        var authorized = ids.stream().map(id -> Map.<String, Object>of("templateId", id)).toList();
        ids.forEach(id -> {
            var item = protocols.addObject();
            item.put("template_id", id);
            item.putObject("arguments");
            item.putArray("unresolved_parameters");
        });

        var accepted = service.protocols(top, authorized, Selection.MATCHING_CANDIDATES);
        assertThat(accepted).extracting(item -> item.get("template_id")).containsExactlyElementsOf(ids);
        assertThat(accepted).allSatisfy(item -> assertThat(item)
            .containsEntry("protocol_version", "template_parameter_protocol_v2")
            .containsEntry("arguments", Map.of())
            .doesNotContainKey("metadata"));
        assertThat(protocols.get(0).has("protocol_version")).isFalse();
        assertThatThrownBy(() -> service.protocols(top, authorized.subList(1, ids.size()), Selection.MATCHING_CANDIDATES))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unauthorized");

        ((com.fasterxml.jackson.databind.node.ObjectNode) protocols.get(0)).put("protocol_version", "unsupported");
        assertThatThrownBy(() -> service.protocols(top, authorized, Selection.MATCHING_CANDIDATES))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid");
        top.put("protocol_version", "unsupported");
        assertThatThrownBy(() -> service.protocols(top, authorized, Selection.MATCHING_CANDIDATES))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("envelope");
    }

    private static UserAssetService.File file(String name, byte[] bytes) {
        return new UserAssetService.File(name, "CONTEXT", name, "application/json",
            UserAssetService.hash(bytes), bytes.length, "READY", "task", "run", name, 0);
    }
}
