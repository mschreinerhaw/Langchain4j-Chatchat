package com.chatchat.agents.protocol;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
}
