package com.chatchat.agents.protocol;

import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanPayloadNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StructuredModelOutputTest {
    @Test
    void extractsOneObjectWithoutMistakingQuotedBracesForDelimiters() {
        String json = """
            {"text":"a } and [ inside the string","value":[{"valid":true}]}""";
        assertThat(ModelProtocolJson.extractUniqueObject("Result:\n```json\n" + json + "\n```\nDone."))
            .isEqualTo(json);
    }

    @Test
    void rejectsAmbiguousAndDuplicateValues() {
        assertThatThrownBy(() -> ModelProtocolJson.extractUniqueObject("{\"a\":1}\n{\"a\":2}"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelProtocolJson.extractUniqueObject("[{\"a\":1}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelProtocolJson.strictTreeReader(new ObjectMapper())
            .readTree("{\"a\":1,\"a\":2}"))
            .hasMessageContaining("Duplicate field 'a'");
    }

    @Test
    void convertsDeclaredPlanIntegersAndDispositionsWithoutChangingToolInputs() {
        var normalizer = new InterpretationPlanPayloadNormalizer(null);
        var input = Map.of("assetId", "0017");
        var normalized = normalizer.normalize(Map.of(
            "plan", Map.of("steps", List.of(Map.of("id", "2", "depends_on", List.of("1"), "input", input))),
            "review", Map.of("optional_tool_decisions",
                List.of(Map.of("tool", "synthetic_read", "decision", " select ")))));
        assertThat(normalized.get("plan")).isEqualTo(Map.of("steps",
            List.of(Map.of("id", 2, "depends_on", List.of(1), "input", input))));
        assertThat(normalized.get("review")).isEqualTo(Map.of("optional_tool_decisions",
            List.of(Map.of("tool_name", "synthetic_read", "decision", "SELECT"))));
        assertThatThrownBy(() -> normalizer.normalize(Map.of("plan",
            Map.of("steps", List.of(Map.of("id", 1.5))))))
            .hasMessageContaining("Expected a lossless integer");
    }
}
