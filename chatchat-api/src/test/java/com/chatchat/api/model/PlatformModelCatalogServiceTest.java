package com.chatchat.api.model;

import com.chatchat.common.config.ModelResourceRegistry;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.knowledgebase.search.config.SearchProperties;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PlatformModelCatalogServiceTest {
    @Test void reasoningDraftAndPublishedMappingHaveSeparateLifecycles() throws Exception {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:reasoning-catalog;DB_CLOSE_DELAY=-1","sa",""));
        var registry=new ModelsConfig();
        var service=new PlatformModelCatalogService(jdbc,registry,new SearchProperties(),new MockEnvironment(),mock(McpModelSyncClient.class));
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        String fields="{\"name\":\"test-model\",\"type\":\"chat\",\"baseUrl\":\"https://model.example/v1\",\"protocol\":\"openai\"";
        var draftType=PlatformModelCatalogService.ModelDraft.class;
        var settings=new ModelReasoningConfig(true,"deepseek-thinking",Map.of("low","low","medium","high","xhigh","max"));
        String draft=fields+",\"codingReasoning\":"+json.writeValueAsString(settings)+"}";
        assertThat(service.save(json.readValue(draft,draftType)).codingReasoning()).isEqualTo(settings);
        assertThat(service.publishedReasoning("test-model")).isNull();
        service.publish("chat","test-model");
        assertThat(service.publishedReasoning("test-model")).isEqualTo(settings);
        service.save(json.readValue(fields+"}",draftType));
        assertThat(service.list().get(0).codingReasoning()).isEqualTo(settings);
        service.save(json.readValue(fields+",\"codingReasoning\":{\"enabled\":false}}",draftType));
        assertThat(service.publishedReasoning("test-model")).isEqualTo(settings);
        service.publish("chat","test-model");
        assertThat(service.publishedReasoning("test-model").enabled()).isFalse();
        assertThat(new ModelReasoningConfig(true,null,null).levels()).containsExactlyInAnyOrderEntriesOf(
            Map.of("low","low","medium","medium","xhigh","xhigh"));
        assertThatThrownBy(()->new ModelReasoningConfig(true,"hunyuan-template",Map.of("medium","xhigh")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void persistsPerInstanceSecondsDefaultsAndPublicationWithoutProviderAliasCollision() throws Exception {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:request-timeout-catalog;DB_CLOSE_DELAY=-1","sa",""));
        var files=new ModelsConfig();var transport=new ModelsConfig.ModelConnectionConfig();
        transport.setContextWindowTokens(65536);transport.setFirstTokenTimeoutSeconds(20);
        files.getChatModels().put("A",transport);
        var service=new PlatformModelCatalogService(jdbc,files,new SearchProperties(),new MockEnvironment(),mock(McpModelSyncClient.class));
        for(var entry:Map.of("A",120,"B",600,"legacy",300).entrySet()) {
            service.save(new PlatformModelCatalogService.ModelDraft(entry.getKey(),null,null,"chat","same-provider-model",
                "http://127.0.0.1:1/v1","openai",null,1,-1,0,null,true,false,
                entry.getKey().equals("legacy")?null:entry.getValue()));
            service.publish("chat",entry.getKey());
        }
        assertThat(service.resolveChatModel("A").config().requestTimeout()).isEqualTo(java.time.Duration.ofSeconds(120));
        assertThat(service.resolveChatModel("A").config().getContextWindowTokens()).isEqualTo(65536);
        assertThat(service.resolveChatModel("A").config().firstTokenTimeout().toSeconds()).isEqualTo(20);
        assertThat(service.resolveChatModel("B").config().requestTimeout()).isEqualTo(java.time.Duration.ofSeconds(600));
        assertThat(service.resolveChatModel("legacy").config().requestTimeout()).isEqualTo(java.time.Duration.ofSeconds(300));
        service.save(new PlatformModelCatalogService.ModelDraft("B",null,null,"chat","same-provider-model",
            "http://127.0.0.1:1/v1","openai",null,1,-1,0,null,true,false,900));
        assertThat(service.resolveChatModel("B").config().requestTimeout().toSeconds()).isEqualTo(600);
        service.publish("chat","B");
        assertThat(service.resolveChatModel("B").config().requestTimeout().toSeconds()).isEqualTo(900);
        var reopened=new PlatformModelCatalogService(jdbc,new ModelsConfig(),new SearchProperties(),new MockEnvironment(),mock(McpModelSyncClient.class));
        assertThat(reopened.list().stream().filter(m->m.name().equals("B")).findFirst().orElseThrow().requestTimeoutSeconds()).isEqualTo(900);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(json.readValue("{}",PlatformModelCatalogService.ModelDraft.class).requestTimeoutSeconds()).isEqualTo(300);
        assertThat(json.readValue("{\"requestTimeoutSeconds\":-1}", PlatformModelCatalogService.ModelDraft.class)
            .requestTimeoutSeconds()).isEqualTo(-1);
        for(String invalid:java.util.List.of("0","-2","1.5","1201","\"600\""))
            assertThatThrownBy(()->json.readValue("{\"requestTimeoutSeconds\":"+invalid+"}",PlatformModelCatalogService.ModelDraft.class)).isInstanceOf(Exception.class);
    }
    @Test void publishesCodingEnginePerModelConfiguration() throws Exception {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:coding-engine-catalog;DB_CLOSE_DELAY=-1", "sa", ""));
        var service = new PlatformModelCatalogService(jdbc, new ModelsConfig(), new SearchProperties(),
            new MockEnvironment(), mock(McpModelSyncClient.class));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var draftType = PlatformModelCatalogService.ModelDraft.class;
        String draft = """
            {"name":"%s","type":"chat","providerModel":"shared-model","baseUrl":"https://example.com/v1"%s}
            """;
        var opencode = com.chatchat.common.runtime.coding.CodingEngineType.OPENCODE;
        var initial = service.save(json.readValue(draft.formatted("default-engine", ",\"maxTokens\":-1"), draftType));
        assertThat(initial.codingEngine()).isEqualTo(opencode);
        assertThat(initial.contextWindowTokens()).isEqualTo(32768);
        assertThat(initial.maxTokens()).isEqualTo(4096);
        service.publish("chat", "default-engine");
        assertThat(service.resolveChatModel("default-engine").config().getCodingEngine()).isEqualTo(opencode);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.save(json.readValue(
            draft.formatted("candidate", ",\"codingEngine\":\"CLINE\""), draftType)))
            .isInstanceOf(IllegalArgumentException.class);
        var candidate = service.save(json.readValue(draft.formatted("candidate",""),draftType));
        assertThat(candidate.codingEngine()).isEqualTo(opencode);
        service.publish("chat","candidate");
        var edited = service.save(json.readValue(draft.formatted("candidate",
            ",\"codingEngine\":\"OPENCODE\",\"contextWindowTokens\":65536,\"maxTokens\":8192"), draftType));
        assertThat(edited.contextWindowTokens()).isEqualTo(65536);
        assertThat(edited.maxTokens()).isEqualTo(8192);
        var stages = json.createObjectNode().put("openCodeRegularTokens",4096).put("openCodeCompactionTokens",8192);
        var update = (com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(draft.formatted("candidate",""));
        update.setAll(stages);
        update.put("contextWindowTokens",65536).put("maxTokens",8192);
        assertThat(service.save(json.treeToValue(update, draftType)).openCodeRegularTokens()).isEqualTo(4096);
        assertThat(service.resolveChatModel("candidate").config().getOpenCodeCompactionTokens()).isNull();
        update.put("openCodeCompactionTokens",8193);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.save(json.treeToValue(update, draftType)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.resolveChatModel("candidate").config().getContextWindowTokens()).isEqualTo(32768);
        service.publish("chat", "candidate");
        assertThat(service.resolveChatModel("candidate").config().getContextWindowTokens()).isEqualTo(65536);
        assertThat(service.resolveChatModel("candidate").config().getMaxTokens()).isEqualTo(8192);
        assertThat(service.resolveChatModel("candidate").config().getOpenCodeCompactionTokens()).isEqualTo(8192);
    }

    @Test
    void importsFileConfigurationEncryptedAndPrefersUserChangesWithoutExposingSecrets() {
        ModelsConfig file = new ModelsConfig();
        file.setDefaultChatModel("configured-chat");
        ModelsConfig.ModelConnectionConfig connection = new ModelsConfig.ModelConnectionConfig();
        connection.setBaseUrl("https://file.example/v1");
        connection.setApiKey("file-secret");
        file.setChatModels(Map.of("configured-chat", connection));
        SearchProperties search = new SearchProperties();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:model-catalog-test;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE platform_model_config ("
            + "model_type VARCHAR(24) NOT NULL,name VARCHAR(128) NOT NULL,"
            + "provider_model VARCHAR(128),base_url VARCHAR(1024) NOT NULL,protocol VARCHAR(40),"
            + "dimension INTEGER,timeout INTEGER,max_tokens INTEGER,max_retries INTEGER,api_key_cipher TEXT,"
            + "enabled BOOLEAN NOT NULL,is_default BOOLEAN NOT NULL,"
            + "source VARCHAR(24) NOT NULL,updated_at BIGINT NOT NULL,PRIMARY KEY(model_type,name))");
        McpModelSyncClient mcpSync = mock(McpModelSyncClient.class);
        PlatformModelCatalogService service = new PlatformModelCatalogService(jdbc, file, search,
            new MockEnvironment().withProperty("chatchat.models.crypto-key", "test-only-encryption-key"), mcpSync);
        ModelResourceRegistry registry = new ModelResourceRegistry(file);
        registry.setCatalog(service);

        assertThat(service.list()).hasSize(1);
        assertThat(service.list().get(0).requestTimeoutSeconds()).isEqualTo(300);
        assertThat(jdbc.queryForObject("SELECT api_key_cipher FROM platform_model_config", String.class))
            .startsWith("ENC(").doesNotContain("file-secret");
        assertThat(service.list().toString()).doesNotContain("file-secret");
        assertThat(registry.defaultChatModel()).isEqualTo("configured-chat");

        service.save(new PlatformModelCatalogService.ModelDraft("new-chat", "通用问答", "适合日常问答与内容总结", "chat", "provider-chat",
            "https://user.example/v1", "openai", null, 180000, 4096, 2,
            "new-secret", true, true));
        assertThat(service.list().stream().filter(model -> "new-chat".equals(model.name())).findFirst().orElseThrow())
            .extracting(PlatformModelCatalogService.ModelView::alias, PlatformModelCatalogService.ModelView::description)
            .containsExactly("通用问答", "适合日常问答与内容总结");
        assertThat(registry.selectableChatModels()).doesNotContain("new-chat");
        service.save(new PlatformModelCatalogService.ModelDraft("new-chat", "分析助手", "适合复杂任务分析", "chat", "provider-chat",
            "https://user.example/v1", "openai", null, 180000, 4096, 2,
            "", true, true));
        assertThat(service.list().stream().filter(model -> "new-chat".equals(model.name())).findFirst().orElseThrow())
            .extracting(PlatformModelCatalogService.ModelView::alias, PlatformModelCatalogService.ModelView::description)
            .containsExactly("分析助手", "适合复杂任务分析");
        service.publish("chat", "new-chat");
        assertThat(registry.defaultChatModel()).isEqualTo("new-chat");
        assertThat(registry.require("new-chat").config().getApiKey()).isEqualTo("new-secret");
        assertThat(registry.selectableChatModels()).contains("new-chat", "configured-chat");
        assertThat(service.list().toString()).doesNotContain("new-secret");
        service.save(new PlatformModelCatalogService.ModelDraft("new-chat", "分析助手", "新版描述",
            "chat", "next-provider", "https://next.example/v1", "openai", null, 180000, 4096, 2,
            "", true, true));
        assertThat(service.list().stream().filter(model -> "new-chat".equals(model.name()))
            .findFirst().orElseThrow().pendingChanges()).isTrue();
        assertThat(registry.require("new-chat").config().getModelName()).isEqualTo("provider-chat");
        service.publish("chat", "new-chat");
        assertThat(registry.require("new-chat").config().getModelName()).isEqualTo("next-provider");

        service.save(new PlatformModelCatalogService.ModelDraft("vector-v2", null, null, "embedding", "vector-provider",
            "https://vector.example/v1/embeddings", "openai", 1536, 120000, null, null,
            "vector-secret", true, true));
        assertThat(search.getOpenSearch().getEmbedding().isEnabled()).isFalse();
        doThrow(new IllegalStateException("MCP unavailable")).doNothing().when(mcpSync)
            .synchronize(anyList(), eq("vector-v2"));
        assertThatThrownBy(() -> service.publish("embedding", "vector-v2"))
            .isInstanceOf(IllegalStateException.class);
        assertThat(service.list().stream().filter(model -> "vector-v2".equals(model.name()))
            .findFirst().orElseThrow().published()).isFalse();
        service.publish("embedding", "vector-v2");
        assertThat(search.getOpenSearch().getEmbedding().getModel()).isEqualTo("vector-provider");
        assertThat(search.getOpenSearch().getEmbedding().getDimension()).isEqualTo(1536);
        verify(mcpSync, times(2)).synchronize(anyList(), eq("vector-v2"));
        service.delete("embedding", "vector-v2");
        assertThat(search.getOpenSearch().getEmbedding().isEnabled()).isFalse();
    }
}
