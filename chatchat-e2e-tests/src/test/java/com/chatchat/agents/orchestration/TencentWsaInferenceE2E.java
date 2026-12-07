package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;


import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.runtime.news.config.NewsRuntimeProperties;
import com.chatchat.runtime.news.search.provider.TencentWebSearchClient;
import com.chatchat.runtime.news.store.NewsDocumentStore;
import com.chatchat.runtime.news.tool.executor.WebSearchToolExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Opt-in production integration test proving that Tencent WSA evidence crosses
 * the complete retrieval -> governed tool -> Agent observation/synthesis path.
 * Credentials are loaded from runtime-news application.yml and never printed.
 */
@EnabledIfSystemProperty(named = "chatchat.e2e.tencent-wsa.live", matches = "true")
class TencentWsaInferenceE2E {

    @Test
    void realTencentEvidenceIsActuallyUsedByAgentReasoning() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        NewsRuntimeProperties news = loadNewsProperties();
        assertThat(news.getWebSearch().isEnabled()).as("Tencent WSA must be enabled").isTrue();
        assertThat(news.getWebSearch().getSecretId()).as("Tencent SecretId must be configured").isNotBlank();
        assertThat(news.getWebSearch().getSecretKey()).as("Tencent SecretKey must be configured").isNotBlank();

        // A release verification must prove a provider call, not a cache hit or local-news fallback.
        news.getOpenSearch().setEnabled(false);
        news.getWebSearch().getCache().setEnabled(false);
        news.getWebSearch().getCache().setForceExternal(true);
        TencentWebSearchClient client = new TencentWebSearchClient(mapper, news);
        WebSearchToolExecutor webSearch = new WebSearchToolExecutor(
            mock(NewsDocumentStore.class), news, client);

        String query = System.getProperty(
            "chatchat.e2e.tencent-wsa.query",
            "2026年8月最新人工智能行业动态与官方发布");
        ToolOutput liveOutput = webSearch.execute(ToolInput.builder()
            .requestId("wsa-live-e2e")
            .conversationId("wsa-live-e2e-conversation")
            .userId("wsa-live-e2e-user")
            .context(Map.of("tenantId", "wsa-live-e2e-tenant"))
            .parameters(Map.of("query", query, "num_results", 5))
            .build());

        assertThat(liveOutput.isSuccess())
            .as("real Tencent WSA call must succeed: %s", liveOutput.getErrorMessage()).isTrue();
        assertThat(liveOutput.getData()).isInstanceOf(Map.class);
        Map<String, Object> liveData = data(liveOutput);
        assertThat(liveData)
            .containsEntry("mode", "external_web_search")
            .containsEntry("externalProvider", "tencent-wsa")
            .containsEntry("webSearchCacheHit", false);
        assertThat(String.valueOf(liveData.get("externalRequestId"))).isNotBlank();
        assertThat(number(liveData.get("externalWebCount"))).isGreaterThan(0);
        List<Map<String, Object>> pages = results(liveData);
        assertThat(pages).isNotEmpty();
        assertThat(pages).allSatisfy(page -> {
            assertThat(String.valueOf(page.get("retrievalSource"))).isEqualTo("tencent_wsa");
            assertThat(String.valueOf(page.get("url"))).startsWith("http");
        });

        String firstUrl = String.valueOf(pages.get(0).get("url"));
        var trace = com.chatchat.common.interaction.InteractionToolTrace.builder()
            .toolName("web_search").success(true).output(mapper.writeValueAsString(liveOutput)).build();
        var result = new AgentAnswerFinalizer().finishExecution(
            "Tencent WSA evidence [Source](" + firstUrl + ")", List.of(trace),
            new LinkedHashMap<>(), List.of("Tencent WSA " + firstUrl));

        assertThat(result.answer()).contains(firstUrl);
        assertThat(result.toolTraces()).containsExactly(trace);
    }

    private NewsRuntimeProperties loadNewsProperties() throws Exception {
        String root = System.getProperty("chatchat.e2e.repository-root", ".");
        Path config = Path.of(root, "chatchat-runtime-news", "src", "main", "resources", "application.yml")
            .toAbsolutePath().normalize();
        ConfigurableEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("runtime-news", new FileSystemResource(config))
            .forEach(environment.getPropertySources()::addLast);
        return Binder.get(environment)
            .bind("chatchat.runtime.news", Bindable.of(NewsRuntimeProperties.class))
            .orElseThrow(() -> new IllegalStateException("Missing chatchat.runtime.news configuration"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(ToolOutput output) {
        return (Map<String, Object>) output.getData();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> results(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.getOrDefault("results", List.of());
    }

    private int number(Object value) {
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }


}
