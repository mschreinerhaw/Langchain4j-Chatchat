package com.chatchat.agents.model;

import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** A model identity handle for Java contracts. Native Cline owns provider transport. */
@Component
public class ConfigurableChatModelFactory {
    private final ModelResourceRegistry modelResources;

    @Autowired
    public ConfigurableChatModelFactory(ModelResourceRegistry modelResources) {
        this.modelResources = modelResources;
    }

    public ConfigurableChatModelFactory(ModelResourceRegistry modelResources, ObjectMapper json) {
        this(modelResources);
    }

    public ConfigurableChatModelFactory(ModelsConfig modelsConfig, ObjectMapper json) {
        this(new ModelResourceRegistry(modelsConfig));
    }

    public ChatModel create(String modelName) {
        return create(modelName, null, null);
    }

    public ChatModel create(String modelName, Duration maximumTimeout, Integer maximumOutputTokens) {
        if (modelName == null || modelName.isBlank()) throw new IllegalArgumentException("Chat model name must not be blank");
        return createResolved(modelResources.require(modelName), maximumTimeout, maximumOutputTokens);
    }

    public ChatModel createRuntime(ModelsConfig.ResolvedModelConnection resolved) {
        return createResolved(resolved, null, null);
    }

    public ChatModel createResolved(ModelsConfig.ResolvedModelConnection resolved,
            Duration maximumTimeout, Integer maximumOutputTokens) {
        if (maximumTimeout != null && (maximumTimeout.isZero() || maximumTimeout.isNegative())) {
            throw new IllegalArgumentException("Model invocation budget has expired");
        }
        return new NativeClineModel(resolved.providerModelName());
    }

    private record NativeClineModel(String model) implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            throw new UnsupportedOperationException("Native Cline model transport is required for " + model);
        }
    }
}
