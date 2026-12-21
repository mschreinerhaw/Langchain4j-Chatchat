package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DirectModelGatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void strictOpenCodeModeUsesNativeTextForRouting() {
        var models = mock(ModelResourceRegistry.class);
        var port = mock(NativeModelTurnPort.class);
        var gateway = new DirectModelGateway(models, JSON);
        var request = InteractionRequest.builder().modelName("published").query("Analyze the workbook")
            .toolInput(Map.of("__userAssetIds", List.of("owned-workbook"))).build();
        var context = InteractionContext.builder().build();
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "nativeDialogEnabled", true);
        assertThatThrownBy(() -> gateway.submit(request, context, null, true))
            .isInstanceOf(DirectModelGateway.Unavailable.class);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "nativeDialog", port);
        when(port.run(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.eq(context),
            org.mockito.ArgumentMatchers.eq("published"), org.mockito.ArgumentMatchers.anyList(),
            org.mockito.ArgumentMatchers.eq("route"), org.mockito.ArgumentMatchers.eq(java.time.Duration.ZERO),
            org.mockito.ArgumentMatchers.eq(0))).thenReturn(new NativeModelTurnPort.Turn(
                "{\"runtimeRoute\":{\"type\":\"FILE_ANALYSIS\",\"attachments\":true,\"execution\":false}}", Map.of("requestCount", 1)));
        assertThat(gateway.submit(request, context, null, true).route().type()).isEqualTo(TaskRouter.Type.FILE_ANALYSIS);
        org.mockito.Mockito.verifyNoInteractions(models);
    }

    @Test
    void recoveryBypassesStoppedNativeWorker() throws Exception {
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(List.of(
                "{\"choices\":[{\"delta\":{\"content\":\"Advice\"},\"finish_reason\":\"stop\"}]}"), captured)) {
            org.springframework.test.util.ReflectionTestUtils.setField(fixture.gateway, "nativeDialogEnabled", true);
            var reply = fixture.gateway.submitFallback(InteractionRequest.builder().query("Help").build(),
                InteractionContext.builder().build(), java.time.Duration.ofSeconds(12), 768);
            assertThat(reply.response().getAnswer()).isEqualTo("Advice");
            var body = JSON.readTree(captured.get());
            assertThat(body.has("tools")).isFalse();
            assertThat(body.path("max_tokens").asInt()).isEqualTo(768);
        }
    }

    @Test
    void usesOneStreamingModelRequestAndNoToolOrAttachmentForPlainText() throws Exception {
        var response = List.of(
            "{\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}",
            "{\"choices\":[{\"delta\":{\"content\":\" there\"},\"finish_reason\":\"stop\"}]}",
            "{\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}}");
        var rendered = new ArrayList<String>();
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(response, captured)) {
            var request = InteractionRequest.builder().query("Say hello").toolInput(Map.of(
                "clientTimeZone", "Asia/Shanghai",
                InteractionExecution.ANSWER_DELTA, (java.util.function.Consumer<String>) rendered::add)).build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), null, false);
            var body = JSON.readTree(captured.get());
            assertThat(body.path("model").asText()).isEqualTo("provider-model");
            assertThat(body.has("tools")).isFalse();
            assertThat(body.path("messages").get(0).path("content").asText()).contains("Asia/Shanghai");
            assertThat(rendered).containsExactly("Hello", " there");
            assertThat(reply.response().getAnswer()).isEqualTo("Hello there");
            assertThat(reply.route().type()).isEqualTo(TaskRouter.Type.CHAT);
            assertThat(reply.modelReceipt().get("usage")).isEqualTo(Map.of("inputTokens",12L,"outputTokens",3L,"totalTokens",15L));
        }
    }

    @Test
    void streamsPublishedSummaryAndAnswerWithoutForwardingRawReasoning() throws Exception {
        var packets = List.of(
            JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta",
                Map.of("reasoning_content", "internal computation", "reasoning_summary", "Public summary"))))),
            JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", "<thi"))))),
            JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", "nk>private</th"))))),
            JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", "ink>Public answer"),
                "finish_reason", "stop")))));
        var sent = new AtomicReference<String>();
        var progress = new ArrayList<Map<String,String>>();
        var answer = new ArrayList<String>();
        try (var fixture = new Fixture(packets, sent)) {
            org.springframework.test.util.ReflectionTestUtils.setField(fixture.gateway, "reasoning",
                (DirectModelReasoningPort) (model, selection) -> Map.of("reasoning_effort", selection));
            var request = InteractionRequest.builder().query("Explain the rule").modelProgressObserver(progress::add)
                .toolInput(Map.of("codingReasoningEffort", "low",
                    InteractionExecution.ANSWER_DELTA, (java.util.function.Consumer<String>) answer::add)).build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), null, false);
            assertThat(progress).containsExactly(Map.of("phase", "REQUEST_SENT"), Map.of("phase", "GENERATING"),
                Map.of("phase", "PUBLIC_SUMMARY", "text", "Public summary"));
            assertThat(answer).containsExactly("Public answer");
            assertThat(reply.response().getAnswer()).isEqualTo("Public answer");
            assertThat(JSON.readTree(sent.get()).path("reasoning_effort").asText()).isEqualTo("low");
        }
    }

    @Test
    void treatsModelToolCallAsRouteProposalAndDoesNotSendFileBytesDuringClassification() throws Exception {
        var call = Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "delta", Map.of("tool_calls", List.of(
            Map.of("index", 0, "function", Map.of("name", "request_runtime_route", "arguments",
                "{\"type\":\"FILE_ANALYSIS\",\"attachments\":true,\"execution\":false}")))))));
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(List.of(JSON.writeValueAsString(call)), captured)) {
            var request = InteractionRequest.builder().query("Summarize my attachment")
                .toolInput(Map.of("__userAssetIds", List.of("test-private-asset-id"))).build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), null, true);
            assertThat(reply.response()).isNull();
            assertThat(reply.route().type()).isEqualTo(TaskRouter.Type.FILE_ANALYSIS);
            assertThat(reply.route().execution()).isFalse();
            assertThat(reply.route().mcp()).isFalse();
            assertThat(captured.get()).doesNotContain("test-private-asset-id");
        }
    }

    @Test
    void usesTheNativeFileWorkflowEvenWhenTheClassifierSuggestsTextOnly() throws Exception {
        var coding = mock(CodingAnswerPort.class);
        var workflow = new DirectAnswerWorkflow(coding);
        var request = InteractionRequest.builder().query("Analyze the attachment")
            .toolInput(Map.of("__userAssetIds", List.of("owned-file"))).build();
        var context = InteractionContext.builder().build();
        var route = new TaskRouter.Route(TaskRouter.Type.FILE_ANALYSIS, true, false, false, false, "fixture", 0, 0);
        var expected = InteractionResponse.builder().answer("Analyzed by the file workflow").build();
        when(coding.answer(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(""))).thenAnswer(call -> {
                InteractionContext routed = call.getArgument(1);
                assertThat(routed.taskType())
                    .isEqualTo(com.chatchat.common.runtime.capability.ProblemAnalysisPlan.TaskType.DATA_ANALYSIS);
                return expected;
            });
        assertThat(workflow.analyzeFiles(request, context, null, route)).isSameAs(expected);
    }

    @Test
    void routesAnUploadedSpreadsheetToFileExecutionWhenTheModelOnlyExplainsItsRoutingDecision() throws Exception {
        var packet = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "stop",
            "delta", Map.of("content", "I should call request_runtime_route with FILE_ANALYSIS.")))));
        var rendered = new ArrayList<String>();
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(List.of(packet), captured)) {
            var coding = mock(CodingAnswerPort.class);
            var direct = new DirectAnswerWorkflow(coding);
            org.springframework.test.util.ReflectionTestUtils.setField(direct, "gateway", fixture.gateway);
            var request = InteractionRequest.builder().query("Analyze this spreadsheet")
                .toolInput(Map.of("__userAssetIds", List.of("owned-spreadsheet"), "reportMode", "visual",
                    InteractionExecution.ANSWER_DELTA, (java.util.function.Consumer<String>) rendered::add)).build();
            when(coding.answer(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(""))).thenAnswer(call -> {
                    InteractionContext selected = call.getArgument(1);
                    assertThat(selected.taskType()).isEqualTo(
                        com.chatchat.common.runtime.capability.ProblemAnalysisPlan.TaskType.DATA_ANALYSIS);
                    assertThat(TaskRouter.currentAttachments(request)).containsExactly("owned-spreadsheet");
                    return InteractionResponse.builder().answer("Validated file result").metadata(Map.of()).build();
                });
            var response = new InteractionWorkflowCoordinator(null, direct, null)
                .execute(request, InteractionContext.builder().build(), null,
                    (planned, understanding) -> { throw new AssertionError("Do not enter MCP planning for file fallback"); });
            assertThat(response.getAnswer()).isEqualTo("Validated file result");
            var route = (TaskRouter.Route) response.getMetadata().get("taskRoute");
            assertThat(route).isEqualTo(new TaskRouter.Route(TaskRouter.Type.FILE_ANALYSIS, true, false, true, true,
                "CURRENT_ATTACHMENT_ROUTE_FALLBACK", route.routingMs(), 1));
            assertThat(rendered).isEmpty();
            assertThat(captured.get()).doesNotContain("owned-spreadsheet");
            org.mockito.Mockito.verify(coding).answer(org.mockito.ArgumentMatchers.eq(request),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(""));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{", "null", "{\"type\":\"MCP_ANALYSIS\",\"attachments\":true,\"execution\":true}"})
    void usesFileRouteOnlyWhenTheStructuredDecisionIsUnusable(String arguments) throws Exception {
        var packet = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "tool_calls",
            "delta", Map.of("tool_calls", List.of(Map.of("index", 0, "function", Map.of(
                "name", "request_runtime_route", "arguments", arguments))))))));
        try (var fixture = new Fixture(List.of(packet), new AtomicReference<>())) {
            var request = InteractionRequest.builder().query("Use my supplied file")
                .toolInput(Map.of("__userAssetIds", List.of("owned-spreadsheet"))).build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), null, true);
            assertThat(reply.route().type()).isEqualTo(arguments.startsWith("{\"type\"")
                ? TaskRouter.Type.MCP_ANALYSIS : TaskRouter.Type.FILE_ANALYSIS);
            assertThat(reply.route().attachments()).isTrue();
            assertThat(reply.response()).isNull();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FILE_ANALYSIS", "MCP_ANALYSIS"})
    void asksForMissingAttachmentWithoutStartingExecution(String type) throws Exception {
        var arguments = JSON.writeValueAsString(Map.of("type", type, "attachments", true, "execution", true));
        var packet = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "tool_calls",
            "delta", Map.of("tool_calls", List.of(Map.of("index", 0, "function", Map.of(
                "name", "request_runtime_route", "arguments", arguments))))))));
        try (var fixture = new Fixture(List.of(packet), new AtomicReference<>())) {
            var coding = mock(CodingAnswerPort.class);
            var direct = new DirectAnswerWorkflow(coding);
            org.springframework.test.util.ReflectionTestUtils.setField(direct, "gateway", fixture.gateway);
            var request = InteractionRequest.builder().query("Analyze the named report").build();
            var skill = org.mockito.Mockito.mock(SkillDefinition.class);
            var response = new InteractionWorkflowCoordinator(null, direct, null)
                .execute(request, InteractionContext.builder().build(), skill,
                    (planned, understanding) -> { throw new AssertionError("No MCP calls for missing input"); });
            assertThat(response.getAnswer()).contains("上传").contains("附件");
            var outcome = (com.chatchat.common.runtime.capability.WorkflowOutcome) response.getMetadata().get("workflowOutcome");
            assertThat(outcome.publicStatus()).isEqualTo("INPUT_REQUIRED");
            assertThat(((TaskRouter.Route) response.getMetadata().get("taskRoute")).routingModelRequests()).isEqualTo(1);
            org.mockito.Mockito.verifyNoInteractions(coding);
        }
    }

    @Test
    void preservesSearchTermsFromTheRoutingCallWithoutPuttingThemInTheModelReceipt() throws Exception {
        var routing = Map.of("type", "PUBLIC_WEB_SEARCH",
            "searchQuery", "central bank press releases");
        var packet = Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "delta", Map.of("tool_calls", List.of(
            Map.of("index", 0, "function", Map.of("name", "request_runtime_route", "arguments",
                JSON.writeValueAsString(routing))))))));
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(List.of(JSON.writeValueAsString(packet)), captured)) {
            var request = InteractionRequest.builder().query("Search for recent releases").toolInput(Map.of("webSearch", true)).build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), null, true);
            assertThat(reply.route().reason()).isEqualTo("PUBLIC_WEB_SEARCH");
            assertThat(reply.publicQuery()).isEqualTo("central bank press releases");
            assertThat(reply.response()).isNull();
            assertThat(reply.modelReceipt()).doesNotContainValue(reply.publicQuery());
            assertThat(JSON.readTree(captured.get()).path("tool_choice").path("function").path("name").asText())
                .isEqualTo("request_runtime_route");
        }
    }

    @Test
    void handsAnUnexpectedToolCallToGovernedPlanningForAnMcpBoundAgent() throws Exception {
        var packet = Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "delta", Map.of("tool_calls", List.of(
            Map.of("index", 0, "function", Map.of("name", "foreign_lookup", "arguments", "{\"untrusted\":true}")))))));
        var captured = new AtomicReference<String>();
        var skill = mock(SkillDefinition.class);
        when(skill.boundMcpToolNames()).thenReturn(List.of("configured_lookup"));
        try (var fixture = new Fixture(List.of(JSON.writeValueAsString(packet)), captured)) {
            var request = InteractionRequest.builder().query("Find authorized examples").build();
            var reply = fixture.gateway.submit(request, InteractionContext.builder().build(), skill, true);
            assertThat(reply.route().type()).isEqualTo(TaskRouter.Type.MCP_ANALYSIS);
            assertThat(reply.route().reason()).isEqualTo("ROUTING_TOOL_CALL_REQUIRES_GOVERNED_PLAN");
            assertThat(reply.route().attachments()).isFalse();
            assertThat(reply.route().routingModelRequests()).isEqualTo(1);
            assertThat(reply.response()).isNull();
            assertThat(request.getToolName()).isNull();
            assertThat(captured.get()).doesNotContain("foreign_lookup", "configured_lookup");
            request.setToolInput(Map.of("__userAssetIds", List.of("current-file")));
            assertThat(fixture.gateway.submit(request, InteractionContext.builder().build(), skill, true).route().type())
                .isEqualTo(TaskRouter.Type.FILE_ANALYSIS);
        }
    }

    @Test
    void aDirectTextRequestCannotInvokeTheRoutingFunction() throws Exception {
        var packet = Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "delta", Map.of("tool_calls", List.of(
            Map.of("index", 0, "function", Map.of("name", "request_runtime_route", "arguments",
                "{\"type\":\"MCP_ANALYSIS\",\"attachments\":false,\"execution\":true}")))))));
        try (var fixture = new Fixture(List.of(JSON.writeValueAsString(packet)), new AtomicReference<>())) {
            var request = InteractionRequest.builder().query("Explain the term").build();
            assertThatThrownBy(() -> fixture.gateway.submit(request, InteractionContext.builder().build(), null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("本轮无法使用所请求的工具");
        }
    }

    @Test
    void sendsRecentPlainTextWithoutReplayingProtectedAttachmentOrSummary() throws Exception {
        var captured = new AtomicReference<String>();
        try (var fixture = new Fixture(List.of("{\"choices\":[{\"delta\":{\"content\":\"Next answer\"},\"finish_reason\":\"stop\"}]}"), captured)) {
            var request = InteractionRequest.builder().query("Continue").build();
            var context = InteractionContext.builder().conversationSummary("source in older summary").history(List.of(
                new ConversationMemoryService.MessageSnapshot("user", "plain earlier question", 1L),
                new ConversationMemoryService.MessageSnapshot("assistant", "protected file excerpt", 2L,
                    Map.of("protectedTurn", true, "turnAttachmentIds", List.of("owned-asset"))))).build();
            fixture.gateway.submit(request, context, null, false);
            assertThat(captured.get()).contains("plain earlier question")
                .doesNotContain("source in older summary", "protected file excerpt", "owned-asset");
        }
    }

    @Test
    void fallbackUsesBoundedToolFreeHttpStreamingWithoutSendingToolInputs() throws Exception {
        var captured = new AtomicReference<String>();
        var rendered = new ArrayList<String>();
        try (var fixture = new Fixture(List.of(
            "{\"choices\":[{\"delta\":{\"content\":\"Provide the start and end dates.\"},\"finish_reason\":\"stop\"}]}"), captured)) {
            var input = InteractionRequest.builder().userId("employee").tenantId("tenant-a").query("Calculate return")
                .systemPrompt("private agent implementation prompt")
                .toolInput(Map.of("apiKey", "private-tool-key", InteractionExecution.ANSWER_DELTA,
                    (java.util.function.Consumer<String>) rendered::add)).build();
            var context = InteractionContext.builder().requestId("task-a").history(List.of(
                new ConversationMemoryService.MessageSnapshot("assistant", "protected other turn", 1L,
                    Map.of("protectedTurn", true)))).build();
            var fallback = new AnalysisAnswerFallback(fixture.gateway, fixture.models);
            var result = fallback.recover(input, context, input.getQuery(), null,
                new DirectModelGateway.Unavailable("Transport error"));
            assertThat(result.getAnswer()).contains("Provide the start and end dates.");
            assertThat(rendered).containsExactly("Provide the start and end dates.");
            var body = JSON.readTree(captured.get());
            assertThat(body.has("tools")).isFalse();
            assertThat(body.path("max_tokens").asInt()).isEqualTo(768);
            assertThat(captured.get()).contains("Calculate return", "never as zero")
                .doesNotContain("private agent", "private-tool-key", "protected other turn");
            assertThat(result.getMetadata().get("analysisFallback").toString()).contains("requestCount=1");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final DirectModelGateway gateway;
        private final ModelResourceRegistry models;

        private Fixture(List<String> packets, AtomicReference<String> captured) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                captured.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = (String.join("", packets.stream().map(packet -> "data: " + packet + "\n\n").toList())
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
            });
            server.start();
            models = mock(ModelResourceRegistry.class);
            var config = new ModelsConfig.ModelConnectionConfig();
            config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setApiKey("test");
            var selected = mock(ModelsConfig.ResolvedModelConnection.class);
            when(selected.config()).thenReturn(config);
            when(selected.providerModelName()).thenReturn("provider-model");
            when(models.defaultChatModel()).thenReturn("published");
            when(models.require("published")).thenReturn(selected);
            gateway = new DirectModelGateway(models, JSON);
        }

        @Override public void close() { server.stop(0); }
    }

    @org.junit.jupiter.api.Test
    void historySelectionIsBoundToOfferedRefsAndStandaloneRoute() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var items = java.util.List.of(new SessionArtifactCatalog.Item("a","summary.csv",20,1));
        var route = json.createObjectNode().put("type","CODING").put("attachments",false);
        var selected = route.putArray("historyFiles").add("a");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("a"),DirectModelGateway.selection(route,items));
        selected.add("a");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->DirectModelGateway.selection(route,items));
        selected.removeAll().add("forged");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->DirectModelGateway.selection(route,items));
        selected.removeAll().add("a");
        route.put("type","FILE_ANALYSIS").put("attachments",true).put("execution",true);
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("a"),DirectModelGateway.selection(route,items));
        route.put("type","MCP_ANALYSIS");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->DirectModelGateway.selection(route,items));
    }

    @org.junit.jupiter.api.Test
    void readOnlyHistoryNeedsAnIsolatedWorkspaceAndExplicitSelection() {
        var route = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
            .put("type", "FILE_ANALYSIS").put("attachments", true).put("execution", false);
        var items = java.util.List.of(new SessionArtifactCatalog.Item("a", "table.csv", 20, 1));
        var refs = route.putArray("historyFiles");
        org.junit.jupiter.api.Assertions.assertTrue(DirectModelGateway.workspaceSelection(route, items).isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals("FILE_ANALYSIS", route.path("type").asText());
        refs.add("a");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("a"), DirectModelGateway.workspaceSelection(route, items));
        org.junit.jupiter.api.Assertions.assertEquals("CODING", route.path("type").asText());
        org.junit.jupiter.api.Assertions.assertTrue(route.path("execution").asBoolean());
        org.junit.jupiter.api.Assertions.assertFalse(route.path("attachments").asBoolean());
        route.put("type", "PUBLIC_WEB_SEARCH");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> DirectModelGateway.workspaceSelection(route, items));
        route.put("type", "CODING").put("execution", "false");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> DirectModelGateway.workspaceSelection(route, items));
    }

    @Test void routingIncludesOnlyAvailableFieldHints() {
        var hint = new SessionArtifactCatalog.Item("a","a.json",50,5,"",List.of(),1,List.of("key","total"));
        var files = DirectModelGateway.historyVersions(List.of(hint,new SessionArtifactCatalog.Item("b","b.json",50,4)));
        assertThat(files.get(0)).containsEntry("resultFields",List.of("key","total"));
        assertThat(files.get(1)).doesNotContainKey("resultFields");
    }

    @Test void visibleVersionsAreGroupedAndNeverGrantAccess() {
        var older = new SessionArtifactCatalog.Item("old","a.csv",15,1,"0000000000000000");
        var latest = new SessionArtifactCatalog.Item("new","a.csv",15,2,"1111111111111111");
        var other = new SessionArtifactCatalog.Item("other","b.csv",15,3);
        var files = List.of(older,other,latest);
        var items = DirectModelGateway.historyVersions(files);
        assertThat(items.get(0)).containsEntry("ref","new").containsEntry("latest",true)
            .containsEntry("visibleVersion",2).containsEntry("sha256Prefix",latest.sha256Prefix());
        assertThat(items.get(1)).containsEntry("ref","old").containsEntry("latest",false).containsEntry("earliest",true);
        assertThat(items.get(2)).doesNotContainKey("visibleVersion");
        var route = JSON.createObjectNode().put("type","CODING");
        var refs = route.putArray("historyFiles").add(latest.sha256Prefix());
        assertThatThrownBy(() -> DirectModelGateway.selection(route,files)).isInstanceOf(IllegalArgumentException.class);
        refs.removeAll().add("old");
        assertThat(DirectModelGateway.selection(route,files)).containsExactly("old");
        route.put("execution", true).put("attachments", false);
        assertThatThrownBy(() -> DirectModelGateway.workspaceSelection(route, files))
            .isInstanceOf(IllegalArgumentException.class);
        route.put("historyFileCount", 1);
        assertThat(DirectModelGateway.workspaceSelection(route, files)).containsExactly("old");
    }

    @Test
    void excessVersionsRequireClarificationWithoutChoosingASubset() {
        var items = java.util.stream.IntStream.rangeClosed(1, 4)
            .mapToObj(i -> new SessionArtifactCatalog.Item("v" + i, "a.csv", 20, i)).toList();
        var route = JSON.createObjectNode().put("type", "FILE_ANALYSIS").put("attachments", true).put("execution", false);
        var refs = route.putArray("historyFiles").add("v1").add("v2").add("v3").add("v4");
        assertThatThrownBy(() -> DirectModelGateway.workspaceSelection(route, items))
            .isInstanceOf(DirectModelGateway.SelectionLimit.class).hasMessageContaining("最多使用 3 份");
        assertThat(route.path("execution").asBoolean()).isFalse();
        refs.add("unknown");
        assertThatThrownBy(() -> DirectModelGateway.workspaceSelection(route, items))
            .isExactlyInstanceOf(IllegalArgumentException.class);
        refs.removeAll().add("v1").add("v4");
        assertThat(DirectModelGateway.workspaceSelection(route, items)).containsExactly("v1", "v4");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nativeIncompleteOrInsufficientSelectionNeverBecomesAnAnswerOrAnExecution() {
        var gateway = new DirectModelGateway(mock(ModelResourceRegistry.class), JSON);
        var port = mock(NativeModelTurnPort.class);
        var catalog = mock(SessionArtifactCatalog.class);
        org.springframework.beans.factory.ObjectProvider<SessionArtifactCatalog> provider =
            mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(catalog);
        var request = InteractionRequest.builder().modelName("published").query("Compare versions").build();
        var context = InteractionContext.builder().history(List.of(
            new ConversationMemoryService.MessageSnapshot("assistant", "protected", 2L,
                Map.of("protectedTurn", true, "turnAttachmentIds", List.of("owned-asset"))))).build();
        when(catalog.list(request, context, null)).thenReturn(List.of(
            new SessionArtifactCatalog.Item("0123456789abcdef1234", "file.csv", 10, 1),
            new SessionArtifactCatalog.Item("b", "file.csv", 10, 2)));
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "history", provider);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "nativeDialogEnabled", true);
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "nativeDialog", port);
        String candidate = """
            {"runtimeRoute":{"type":"CODING","attachments":false,"execution":true,"historyFileCount":2,"historyFiles":["0123456789abcdef1234"]}}
            """;
        when(port.run(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.eq(context),
            org.mockito.ArgumentMatchers.eq("published"), org.mockito.ArgumentMatchers.anyList(),
            org.mockito.ArgumentMatchers.eq("route"), org.mockito.ArgumentMatchers.eq(java.time.Duration.ZERO),
            org.mockito.ArgumentMatchers.eq(0))).thenReturn(
                new NativeModelTurnPort.Turn("```json\n" + candidate, Map.of()),
                new NativeModelTurnPort.Turn(candidate, Map.of()),
                new NativeModelTurnPort.Turn("metadata 0123456789abcdef1234", Map.of()),
                new NativeModelTurnPort.Turn("""
                    {"type":"FILE_ANALYSIS","execution":true,"attachments":false,"searchQuery":"","historyFileCount":2,
                     "historyFiles":["0123456789abcdef1234","b"]}
                    """, Map.of()));
        for (var message : List.of("未能确认", "实际选中 1", "未能确认")) {
            var reply = gateway.submit(request, context, null, true);
            assertThat(reply.route().type()).isEqualTo(TaskRouter.Type.CHAT);
            assertThat(reply.response().getAnswer()).contains(message).doesNotContain("runtimeRoute");
            assertThat(request.getSessionArtifactRefs()).isNullOrEmpty();
        }
        var selected = gateway.submit(request, context, null, true);
        assertThat(selected.route().type()).isEqualTo(TaskRouter.Type.CODING);
        assertThat(request.getSessionArtifactRefs()).containsExactly("0123456789abcdef1234", "b");
    }

    @Test void bareRouteCannotAuthorizeOtherOperationsOrIncludeExtraFields() {
        var route = JSON.createObjectNode().put("type", "CODING").put("execution", true)
            .put("attachments", false).put("searchQuery", "").put("historyFileCount", 1);
        route.putArray("historyFiles").add("live");
        assertThat(DirectModelGateway.bareFileRoute(route)).isTrue();
        assertThat(DirectModelGateway.bareFileRoute(route.deepCopy().put("extra", true))).isFalse();
        assertThat(DirectModelGateway.bareFileRoute(route.deepCopy().put("type", "PUBLIC_WEB_SEARCH"))).isFalse();
        assertThat(DirectModelGateway.bareFileRoute(route.deepCopy().put("execution", false))).isFalse();
        assertThat(DirectModelGateway.bareFileRoute(route.deepCopy().put("attachments", true))).isFalse();
        assertThatThrownBy(() -> DirectModelGateway.workspaceSelection(route, List.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void latestDeliveryIsIndependentOfFilenameAndCoversTheWholeBatch() {
        var items = DirectModelGateway.historyVersions(List.of(
            new SessionArtifactCatalog.Item("x", "old.json", 1, 100, "", List.of(), 2),
            new SessionArtifactCatalog.Item("y", "new.json", 2, 101, "", List.of("x"), 1),
            new SessionArtifactCatalog.Item("z", "notes.md", 3, 102, "", List.of("x"), 1)));
        assertThat(items.get(0)).containsEntry("deliveryRank", 2).doesNotContainKey("latestDelivery");
        for (var item : items.subList(1, 3))
            assertThat(item).containsEntry("latestDelivery", true).containsEntry("taskInputRefs", List.of("x"));
    }
}
