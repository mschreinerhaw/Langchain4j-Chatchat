package com.chatchat.agents.runtime.stage;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class StageQueryProjectionTest {
    @Test
    void projectsNestedQueryRowsWithBoundedSizeAndCredentialRedaction() {
        var rows = IntStream.range(0, 15).mapToObj(index -> Map.of(
            "name", "service-" + index, "count", 9_007_199_254_740_993L,
            "api_key", "secret-value", "statement", "backend statement")).toList();
        var raw = Map.of("operation", Map.of("rows", List.of(Map.of("internal", "private"))),
            "data", Map.of("data", Map.of("columns", List.of("name", "count", "api_key"), "rows", rows)));
        assertThat(StageQueryProjection.project("查询", raw, false)).singleElement().satisfies(result -> {
            assertThat(result.count()).isEqualTo(15);
            assertThat(result.truncated()).isTrue();
            assertThat(result.columns()).containsExactly("name", "count", "api_key");
            assertThat(result.rows()).hasSize(10);
            assertThat(result.rows().get(0)).containsExactly("service-0", "9007199254740993", "***");
        });
    }

    @Test
    void distinguishesVerifiedEmptyRowsFromFailuresAndSupportsPositionalResults() {
        var empty = Map.of("columns", List.of("Name"), "rows", List.of());
        assertThat(StageQueryProjection.project("查询", empty, false)).singleElement()
            .satisfies(result -> assertThat(result.count()).isZero());
        assertThat(StageQueryProjection.project("查询", Map.of("success", false, "data", empty), false)).isEmpty();
        var positional = Map.of("columns", List.of("Name", "Rows"), "data", List.of(List.of("Table", 4)));
        assertThat(StageQueryProjection.project("查询", positional, false)).singleElement()
            .satisfies(result -> assertThat(result.rows()).containsExactly(List.of("Table", "4")));
    }

    @Test
    void preparesDocumentExcerptsAndPublicSourcesWithSafeLinks() {
        var hit = Map.of("fileId", "doc-1", "fileName", "运维手册", "content", "查询样例", "url", "javascript:alert(1)");
        var web = Map.of("title", "公开资料", "url", "https://example.com/source", "snippet", "示例");
        assertThat(StageQueryProjection.project("文档", Map.of("results", List.of(hit)), true)).singleElement()
            .satisfies(result -> assertThat(result.sources()).containsExactly(
                new StageQueryResult.Source("运维手册", "查询样例", null, "doc-1")));
        assertThat(StageQueryProjection.project("网页", List.of(web), false)).singleElement()
            .satisfies(result -> assertThat(result.sources()).containsExactly(
                new StageQueryResult.Source("公开资料", "示例", "https://example.com/source", null)));
    }
}
