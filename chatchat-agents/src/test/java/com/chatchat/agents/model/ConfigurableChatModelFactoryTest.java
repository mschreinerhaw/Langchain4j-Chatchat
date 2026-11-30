package com.chatchat.agents.model;

import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigurableChatModelFactoryTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"openai", "dashscope-multimodal"})
    void productionJavaModelHandleCannotDispatchToAnyProvider(String protocol) {
        var models = new ModelsConfig();
        var config = new ModelsConfig.ModelConnectionConfig();
        config.setApiKey("synthetic-key");
        config.setProtocol(protocol);
        config.setBaseUrl("http://127.0.0.1:1/v1");
        config.setModelName("registered-provider");
        models.getChatModels().put("published-model", config);

        ChatModel model = new ConfigurableChatModelFactory(models, new ObjectMapper()).create("published-model");

        assertThatThrownBy(() -> model.chat("test"))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("Native Cline model transport is required")
            .hasMessageContaining("registered-provider");
    }

    @Test
    void reportsSelectedAndConfiguredModelsWhenConnectionIsMissing() {
        ModelsConfig config = new ModelsConfig();
        ModelsConfig.ModelConnectionConfig dedicated = new ModelsConfig.ModelConnectionConfig();
        dedicated.setApiKey("test-key");
        dedicated.setBaseUrl("http://127.0.0.1:31005/v1");
        config.getChatModels().put("DeepSeek-V4.1-Flash", dedicated);

        ConfigurableChatModelFactory factory = new ConfigurableChatModelFactory(config, new ObjectMapper());

        assertThatThrownBy(() -> factory.create("unknown-model"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unknown-model")
            .hasMessageContaining("DeepSeek-V4.1-Flash");
    }

    @Test
    void reportsMatchedConfigKeyWhenBaseUrlIsBlank() {
        ModelsConfig config = new ModelsConfig();
        ModelsConfig.ModelConnectionConfig dedicated = new ModelsConfig.ModelConnectionConfig();
        dedicated.setApiKey("test-key");
        config.getChatModels().put("[DeepSeek-V4.1-Flash]", dedicated);

        ConfigurableChatModelFactory factory = new ConfigurableChatModelFactory(config, new ObjectMapper());

        assertThatThrownBy(() -> factory.create("DeepSeek-V4.1-Flash"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("DeepSeek-V4.1-Flash")
            .hasMessageContaining("matched config key='DeepSeek-V4.1-Flash'");
    }
}
