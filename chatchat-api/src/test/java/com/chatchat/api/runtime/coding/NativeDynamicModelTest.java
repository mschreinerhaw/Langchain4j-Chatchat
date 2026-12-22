package com.chatchat.api.runtime.coding;

import com.chatchat.api.runtime.coding.nativecline.NativeS3Settings;
import com.chatchat.api.model.PlatformModelCatalogService;
import com.chatchat.common.config.ModelsConfig;
import com.chatchat.common.runtime.coding.CodingEngineType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class NativeDynamicModelTest {
    @TempDir Path dir;
    final PlatformModelCatalogService catalog=mock(PlatformModelCatalogService.class);
    NativeS3Settings settings;
    @BeforeEach void setup() throws Exception {
        var p=dir.resolve("connection.json");Files.writeString(p,new ObjectMapper().writeValueAsString(Map.of("issuerKey","x".repeat(64),"endpoint","http://localhost:18360","defaultModel","old","dynamicModels",true)));
        settings=new NativeS3Settings(p.toString(),new ObjectMapper());settings.setCatalog(catalog);
    }
    ModelsConfig.ModelConnectionConfig model(String actual,String key){
        var c=new ModelsConfig.ModelConnectionConfig();c.setModelName(actual);c.setApiKey(key);c.setBaseUrl("https://provider.example/compatible-mode/v1/chat/completions/");c.setProtocol("openai");return c;
    }
    void published(String name,ModelsConfig.ModelConnectionConfig config){
        when(catalog.chatModelNames()).thenReturn(List.of(name));when(catalog.resolveChatModel(name)).thenReturn(new ModelsConfig.ResolvedModelConnection(name,name,config,ModelsConfig.ModelMatchType.CONFIG_KEY));
    }
    @Test void modelsAddedAfterStartupResolveWithoutStaticWhitelist(){
        published("chosen",model("actual-chosen","secret-a"));assertThat(settings.profile("chosen")).startsWith("runtime-");assertThat(settings.descriptor("chosen")).containsEntry("providerModel","actual-chosen");
        var first=settings.connection("chosen", CodingEngineType.CLINE);assertThat(first).containsEntry("baseUrl","https://provider.example/compatible-mode/v1");
        published("chosen",model("actual-chosen","secret-b"));assertThat(settings.connection("chosen", CodingEngineType.CLINE)).containsEntry("apiKey","secret-b");assertThat(first).containsEntry("apiKey","secret-a");
        var firstProfile=settings.profile("chosen");published("another",model("actual-other","secret-c"));assertThat(settings.profile("another")).isNotEqualTo(firstProfile);
    }
    @Test void unpublishedAndDisabledModelsAreNotReplacedWithDefault(){
        when(catalog.chatModelNames()).thenReturn(List.of());assertThatThrownBy(()->settings.profile("missing")).isInstanceOf(IllegalArgumentException.class);verify(catalog,never()).resolveChatModel(anyString());
    }
    @Test void defaultTracksPublishedCatalogAndProtocolCannotSilentlyChange(){
        when(catalog.defaultChatModel()).thenReturn("new-default");assertThat(settings.defaultModel()).isEqualTo("new-default");
        var c=model("actual","key");c.setProtocol("anthropic");published("chosen",c);assertThatThrownBy(()->settings.connection("chosen", CodingEngineType.CLINE)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void legacyLimitsAreBoundOnlyForTheSelectedOpenCodeEngine() {
        var c = model("actual", "key");
        published("chosen", c);
        assertThat(settings.connection("chosen", CodingEngineType.CLINE))
            .containsEntry("maxTokens", -1).doesNotContainKey("contextWindow");
        assertThat(settings.connection("chosen", CodingEngineType.OPENCODE))
            .containsEntry("contextWindow", 32768).containsEntry("maxTokens", 4096);
        c.setContextWindowTokens(8192);
        assertThat(settings.connection("chosen", CodingEngineType.OPENCODE))
            .containsEntry("contextWindow", 8192).containsEntry("maxTokens", 4096);
        c.setContextWindowTokens(2048);
        assertThat(settings.connection("chosen", CodingEngineType.OPENCODE))
            .containsEntry("contextWindow", 2048).containsEntry("maxTokens", 1024);
        c.setContextWindowTokens(131072);
        c.setMaxTokens(10000);
        assertThat(settings.connection("chosen", CodingEngineType.OPENCODE))
            .containsEntry("contextWindow", 131072).containsEntry("maxTokens", 10000);
        c.setContextWindowTokens(10000);
        assertThatThrownBy(() -> settings.connection("chosen", CodingEngineType.OPENCODE))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("context window");
    }
    @Test void dedicatedOpenCodeSelectionLeavesTheExistingClineNodeInPlace() throws Exception {
        assertThat(settings.nodeId(CodingEngineType.CLINE)).isEqualTo(settings.nodeId(CodingEngineType.OPENCODE));
        var config=dir.resolve("dedicated-connection.json");
        var mapper=new ObjectMapper();
        var node=mapper.createObjectNode().put("issuerKey","x".repeat(64))
            .put("endpoint","http://localhost:18360").put("dynamicModels",true).put("openCodeNodeId","bounded");
        var bounded=node.putObject("nodes").putObject("bounded").put("endpoint","http://localhost:18361");
        Files.writeString(config,node.toString());
        assertThatThrownBy(()->new NativeS3Settings(config.toString(),mapper)).isInstanceOf(IllegalArgumentException.class);
        bounded.put("recoveryEndpoint","http://localhost:18362");
        Files.writeString(config,node.toString());
        var dedicated=new NativeS3Settings(config.toString(),mapper);
        assertThat(dedicated.nodeId(CodingEngineType.CLINE)).isEqualTo("default");
        assertThat(dedicated.nodeId(CodingEngineType.OPENCODE)).isEqualTo("bounded");
        assertThat(dedicated.client("bounded")).isNotSameAs(dedicated.client("default"));
    }
}
