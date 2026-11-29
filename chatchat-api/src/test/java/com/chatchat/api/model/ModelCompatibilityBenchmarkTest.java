package com.chatchat.api.model;

import com.chatchat.agents.model.ConfigurableChatModelFactory;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelCompatibilityBenchmarkTest {
    @Test
    void recordsProviderFailureAndLeavesLaterCapabilitiesUnverified() throws Exception {
        var catalog = mock(PlatformModelCatalogService.class);
        var factory = mock(ConfigurableChatModelFactory.class);
        var model = mock(ChatModel.class);
        var config = new ModelsConfig.ModelConnectionConfig();
        config.setModelName("provider-test");
        var connection = new ModelsConfig.ResolvedModelConnection("test", "test", config,
            ModelsConfig.ModelMatchType.CONFIG_KEY);
        when(catalog.capabilityPublicationVersion("test")).thenReturn(12L);
        when(catalog.resolveChatModel("test")).thenReturn(connection);
        when(factory.createResolved(connection, Duration.ofSeconds(30), 512)).thenReturn(model);
        when(model.chat(any(ChatRequest.class)))
            .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("benchmark-ok")).build())
            .thenThrow(new IllegalStateException("synthetic upstream failure"));
        var result = new ModelCompatibilityBenchmark(factory, catalog, new ObjectMapper()).run("test");
        assertThat(result.publicationVersion()).isEqualTo(12L);
        assertThat(result.capabilities().get("chat").status()).isEqualTo("PASS");
        assertThat(result.capabilities().get("json").status()).isEqualTo("ERROR");
        assertThat(result.capabilities().get("nativeTools").status()).isEqualTo("UNVERIFIED");
        assertThat(result.capabilities().get("reportDelivery").status()).isEqualTo("UNVERIFIED");
        verify(model, times(2)).chat(any(ChatRequest.class));
        verify(catalog).saveCapabilityProfile(eq("test"), eq(12L), any(String.class));
    }
}
