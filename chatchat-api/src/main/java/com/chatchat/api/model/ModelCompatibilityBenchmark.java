package com.chatchat.api.model;

import com.chatchat.agents.model.ConfigurableChatModelFactory;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;

@Service
@RequiredArgsConstructor
class ModelCompatibilityBenchmark {
    static final String VERSION = "model_compatibility.v1";
    private static final List<String> DIMENSIONS = List.of("chat", "json", "schema", "dag", "nativeTools",
        "multiTools", "toolContinuation", "longContext", "codeGeneration", "codeRepair", "streaming",
        "reportDelivery", "taskRecovery");
    private final ConfigurableChatModelFactory models;
    private final PlatformModelCatalogService catalog;
    private final ObjectMapper json;
    private final Semaphore slot = new Semaphore(1);

    record Probe(String status, Long elapsedMs, Integer providerTokens, String errorType) {}
    record Profile(String contractVersion, String source, String model, String providerModel,
                   long publicationVersion, Long testedAt, Map<String, Probe> capabilities) {}

    JsonNode profile(String name) throws Exception {
        long version = catalog.capabilityPublicationVersion(name);
        String stored = catalog.capabilityProfile(name, version);
        if (stored != null) return json.readTree(stored);
        var model = catalog.resolveChatModel(name);
        return json.valueToTree(new Profile(VERSION, "UNVERIFIED", name,
            model == null ? null : model.providerModelName(), version, null, emptyProbes()));
    }

    Profile run(String name) throws Exception {
        if (!slot.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有模型测试正在运行");
        try {
            long version = catalog.capabilityPublicationVersion(name);
            var connection = catalog.resolveChatModel(name);
            if (connection == null || !name.equals(connection.configuredKey())
                || catalog.capabilityPublicationVersion(name) != version) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "模型发布版本已变化");
            }
            ChatModel model = models.createResolved(connection, Duration.ofSeconds(30), 512);
            Map<String, Probe> probes = emptyProbes();
            Probe chat = run(model, request("Reply exactly with: benchmark-ok"), response ->
                response.aiMessage().text() != null && response.aiMessage().text().trim().equals("benchmark-ok"));
            probes.put("chat", chat);
            if (chat.errorType() == null) testStructuredAndTools(model, probes);
            Profile profile = new Profile(VERSION, "AUTOMATED_SYNTHETIC", name, connection.providerModelName(),
                version, System.currentTimeMillis(), probes);
            catalog.saveCapabilityProfile(name, version, json.writeValueAsString(profile));
            return profile;
        } finally {
            slot.release();
        }
    }

    private void testStructuredAndTools(ChatModel model, Map<String, Probe> probes) {
        JsonNode[] document = {null};
        Probe structured = run(model, request("""
            Return only a JSON object with key steps. Give two steps in order.
            Produce step id 1 with no dependencies and step id 2 with dependency 1.
            For each step use keys id (integer) and depends_on (array of integers).
            """), response -> {
            document[0] = readExact(response.aiMessage().text());
            return document[0] != null && document[0].isObject();
        });
        probes.put("json", structured);
        if (structured.errorType() != null) return;
        var steps = document[0] == null ? null : document[0].get("steps");
        boolean schema = steps != null && steps.isArray() && steps.size() == 2
            && document[0].size() == 1
            && validStep(steps.get(0)) && validStep(steps.get(1));
        probes.put("schema", derived(schema));
        probes.put("dag", derived(schema && steps.get(0).path("id").intValue() == 1
            && steps.get(1).path("id").intValue() == 2 && steps.get(0).path("depends_on").isEmpty()
            && steps.get(1).path("depends_on").size() == 1
            && steps.get(1).path("depends_on").get(0).intValue() == 1));
        var tool = ToolSpecification.builder().name("benchmark_echo").description("Echo a synthetic value")
            .parameters(JsonObjectSchema.builder().addStringProperty("value").required("value").build()).build();
        var request = ChatRequest.builder().messages(UserMessage.from("Call benchmark_echo with value sample-17."))
            .toolSpecifications(List.of(tool)).build();
        probes.put("nativeTools", run(model, request, response -> {
            var calls = response.aiMessage().toolExecutionRequests();
            if (calls == null || calls.size() != 1 || !"benchmark_echo".equals(calls.get(0).name())) return false;
            JsonNode input = readExact(calls.get(0).arguments());
            return input != null && input.isObject() && input.size() == 1
                && "sample-17".equals(input.path("value").asText());
        }));
    }

    private boolean validStep(JsonNode step) {
        return step.isObject() && step.size() == 2 && step.path("id").isInt() && step.path("depends_on").isArray()
            && java.util.stream.StreamSupport.stream(step.path("depends_on").spliterator(), false)
                .allMatch(JsonNode::isInt);
    }

    private JsonNode readExact(String text) {
        if (text == null) return null;
        try { return ModelProtocolJson.strictTreeReader(json).readTree(text); }
        catch (java.io.IOException invalid) { return null; }
    }

    private static ChatRequest request(String message) {
        return ChatRequest.builder().messages(UserMessage.from(message)).build();
    }

    private static Probe run(ChatModel model, ChatRequest request, Predicate<ChatResponse> verify) {
        long started = System.nanoTime();
        try {
            ChatResponse response = model.chat(request);
            return new Probe(response != null && response.aiMessage() != null && verify.test(response) ? "PASS" : "FAIL",
                Duration.ofNanos(System.nanoTime() - started).toMillis(),
                response == null || response.tokenUsage() == null ? null : response.tokenUsage().totalTokenCount(), null);
        } catch (RuntimeException ex) {
            return new Probe("ERROR", Duration.ofNanos(System.nanoTime() - started).toMillis(), null,
                ex.getClass().getSimpleName());
        }
    }

    private static Probe derived(boolean passed) {
        return new Probe(passed ? "PASS" : "FAIL", null, null, null);
    }

    private static Map<String, Probe> emptyProbes() {
        Map<String, Probe> probes = new LinkedHashMap<>();
        DIMENSIONS.forEach(name -> probes.put(name, new Probe("UNVERIFIED", null, null, null)));
        return probes;
    }
}
