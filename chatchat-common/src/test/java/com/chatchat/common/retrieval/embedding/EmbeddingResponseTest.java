package com.chatchat.common.retrieval.embedding;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingResponseTest {
    @Test
    void embeddingConfigurationRejectsKnownIncompatibleEndpoints() {
        assertThat(EmbeddingSpace.acceptsEndpoint("https://model.example/v1/embeddings")).isTrue();
        assertThat(EmbeddingSpace.acceptsEndpoint("https://model.example/custom/inference")).isTrue();
        assertThat(EmbeddingSpace.acceptsEndpoint("https://model.example/v1/chat/completions/")).isFalse();
        assertThat(EmbeddingSpace.acceptsEndpoint("https://model.example/v1/responses")).isFalse();
        assertThat(EmbeddingSpace.acceptsEndpoint("https://model.example/v1/rerank")).isFalse();
        assertThat(EmbeddingSpace.identity("https://model.example/v1/embeddings", "a", 8))
            .isNotEqualTo(EmbeddingSpace.identity("https://model.example/v1/embeddings", "b", 8));
    }

    private final ObjectMapper mapper = new ObjectMapper();

    @Test void mapsUnorderedIndicesBackToTheirInputs() throws Exception {
        assertThat(decode("""
            {"data":[{"index":1,"embedding":[3,4]},{"index":0,"embedding":[1,2]}]}
            """)).containsExactly(List.of(1f, 2f), List.of(3f, 4f));
        assertThat(decode("""
            {"output":{"embeddings":[{"text_index":1,"embedding":[3,4]},{"text_index":0,"embedding":[1,2]}]}}
            """)).containsExactly(List.of(1f, 2f), List.of(3f, 4f));
    }

    @ParameterizedTest @ValueSource(strings = {
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]}]}",
        "{\"data\":[{\"embedding\":[1,2]},{\"embedding\":[3,4]}]}",
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":0,\"embedding\":[3,4]}]}",
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":2,\"embedding\":[3,4]}]}",
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":1,\"embedding\":[\"bad\",3,4]}]}",
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":1,\"embedding\":[1e39,4]}]}",
        "{\"data\":[{\"index\":0,\"embedding\":[1,2]},{\"index\":1.0,\"embedding\":[3,4]}]}"
    }) void rejectsTheWholeBatch(String response) throws Exception {
        assertThat(decode(response)).isEmpty();
    }

    private List<List<Float>> decode(String json) throws Exception {
        return EmbeddingResponse.decode(mapper.readValue(json, Object.class), 2, 2);
    }
}
