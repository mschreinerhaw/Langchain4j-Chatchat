package com.chatchat.agents.runtime.plan.review;

import com.chatchat.agents.runtime.plan.selection.EvidenceBasedAssetCandidateEvaluator;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CanonicalAssetReferenceReviewerTest {
    @Test void restoresTheUniqueLiteralSpacingWithoutTreatingPrefixesAsAssets() {
        assertThat(CanonicalAssetReferenceReviewer.preserveLiteralSpacing("Read the \"node alpha\" status", "nodealpha"))
            .isEqualTo("node alpha");
        assertThat(CanonicalAssetReferenceReviewer.preserveLiteralSpacing("Read node alphabeta", "nodealpha"))
            .isEqualTo("nodealpha");
        assertThat(CanonicalAssetReferenceReviewer.preserveLiteralSpacing("Read node alpha and no dealpha", "nodealpha"))
            .isEqualTo("nodealpha");
    }
    @Test void verifiesExplicitPlanEnvironmentAndRejectsUnqualifiedAmbiguity() {
        var dev = Map.of("asset", Map.of("id", "dev", "name", "db-alpha", "environment", "DEV", "enabled", true));
        var prod = Map.of("asset", Map.of("id", "prod", "name", "db-alpha", "environment", "PROD", "enabled", true));
        var page = Map.of("schemaVersion", "asset_query_result.v1", "success", true, "possiblyTruncated", false,
            "returnedCount", 2, "assets", List.of(dev, prod));

        assertThat(CanonicalAssetReferenceReviewer.reviewPlanBinding(
            Map.of("filters", Map.of("assetName", "db-alpha", "env", "DEV")), page).orElseThrow().metadata())
            .containsEntry("selectedAssetIds", List.of("dev"));
        assertThat(CanonicalAssetReferenceReviewer.reviewPlanBinding(
            Map.of("filters", Map.of("assetName", "db-alpha")), page)).isEmpty();
        assertThat(CanonicalAssetReferenceReviewer.reviewPlanBinding(
            Map.of("filters", Map.of("assetName", "db")), page)).isEmpty();
    }

    private Map<String,Object> candidate(String id,String name) {
        return Map.of("asset",Map.of("id",id,"name",name,"enabled",true));
    }
    private Map<String,Object> page(Map<String,Object>... candidates) {
        return new LinkedHashMap<>(Map.of("schemaVersion","asset_query_result.v1","success",true,
            "possiblyTruncated",false,"returnedCount",candidates.length,"assets",List.of(candidates)));
    }
    @Test void resolvesOnlyTheExplicitCanonicalNameAndProjectsTheReturnedId() {
        var page=page(candidate("a","node-alpha 集群"),candidate("b","node-beta 集群"));
        var review=CanonicalAssetReferenceReviewer.review("分析 node-alpha 集群 的状态",page).orElseThrow();
        var selection=new EvidenceBasedAssetCandidateEvaluator().evaluate(page,review.metadata());
        assertThat(selection.selectedIds()).containsExactly("a");
        assertThat(selection.output().toString()).contains("runtime_exact_canonical_asset_reference");
    }
    @Test void doesNotTreatTheSoleCandidateAsAnExplicitReference() {
        assertThat(CanonicalAssetReferenceReviewer.review("分析运行状态",page(candidate("a","node-alpha")))).isEmpty();
    }
    @Test void rejectsPrefixesFuzzyNamesAndInventedNames() {
        var page=page(candidate("a","node-alpha"));
        for(String query:List.of("inspect node-alpha-backup","inspect node-alph","inspect other-node"))
            assertThat(CanonicalAssetReferenceReviewer.review(query,page)).isEmpty();
    }
    @Test void ambiguousOrQualifiedRequestsStillRequireSemanticDisambiguation() {
        var page=page(candidate("a","node-alpha"),candidate("b","node-beta"));
        for(String query:List.of("compare node-alpha and node-beta","不要分析 node-alpha","inspect not node-alpha","排除 node-alpha","不看 node-alpha","node-alpha 以外的服务器","don't inspect node-alpha"))
            assertThat(CanonicalAssetReferenceReviewer.review(query,page)).isEmpty();
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page(candidate("a","node-alpha"),candidate("b","node-alpha")))).isEmpty();
    }
    @Test void incompleteFailedAndDisabledCandidatesCannotSupplyIdentity() {
        var page=page(candidate("a","node-alpha"));
        page.put("possiblyTruncated",true);assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page)).isEmpty();
        page.put("possiblyTruncated",false);page.put("success",false);assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page)).isEmpty();
        var disabled=page(Map.of("asset",Map.of("id","a","name","node-alpha","enabled",false)));
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",disabled)).isEmpty();
    }
    @Test void resolvesLiteralNameOnlyFromACompleteAuthorizedCatalog() {
        var catalog = page(candidate("a", "docker-database-simulator"), candidate("b", "other-server"));
        catalog.remove("possiblyTruncated");
        catalog.put("catalogMode", "AUTHORIZED_CATALOG");
        catalog.put("catalogVersion", "test-version");
        catalog.put("authorizedAssetCount", 2);
        catalog.put("pagination", Map.of("hasMore", false));
        String query = "Inspect docker-database-simulator";
        assertThat(CanonicalAssetReferenceReviewer.review(query, catalog).orElseThrow().metadata())
            .containsEntry("selectedAssetIds", List.of("a"));
        catalog.put("pagination", Map.of("hasMore", true));
        assertThat(CanonicalAssetReferenceReviewer.review(query, catalog)).isEmpty();
        catalog.put("pagination", Map.of("hasMore", false));
        catalog.put("authorizedAssetCount", 3);
        assertThat(CanonicalAssetReferenceReviewer.review(query, catalog)).isEmpty();

        catalog.remove("pagination");
        catalog.put("authorizedAssetCount", 2);
        catalog.put("catalogComplete", true);
        catalog.put("possiblyTruncated", false);
        assertThat(CanonicalAssetReferenceReviewer.review(query, catalog)).isPresent();
        catalog.put("possiblyTruncated", true);
        assertThat(CanonicalAssetReferenceReviewer.review(query, catalog)).isEmpty();
    }

    @Test void exactAuthorizedIdentitySurvivesCompleteUnrelatedUnavailableCatalog() {
        var page=page(candidate("a","node-alpha"));
        page.put("unavailableCount",2);
        page.put("unavailableAssets",List.of(candidate("b","node-beta"),candidate("c","node-gamma")));
        var review=CanonicalAssetReferenceReviewer.review("inspect node-alpha status",page).orElseThrow();
        assertThat(new EvidenceBasedAssetCandidateEvaluator().evaluate(page,review.metadata()).selectedIds()).containsExactly("a");
    }
    @Test void unavailableConflictsAndIncompleteIdentitiesStillRequireClarification() {
        for (var unavailable : List.of(candidate("b","node-alpha"),candidate("A","unrelated"),Map.<String,Object>of("asset",Map.of("id","b")))) {
            var page=page(candidate("a","node-alpha"));page.put("unavailableCount",1);page.put("unavailableAssets",List.of(unavailable));
            assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha status",page)).isEmpty();
        }
        var missing=page(candidate("a","node-alpha"));missing.put("unavailableCount",1);
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha status",missing)).isEmpty();
        missing.put("unavailableCount",0.5);
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha status",missing)).isEmpty();
    }
    @Test void oneNamedCandidateCannotNarrowComparativeOrInclusiveScope() {
        var page=page(candidate("a","node-alpha"),candidate("b","node-beta"));
        for(String query:List.of("compare node-alpha with its peers", "inspect every node including node-alpha",
                "inspect node-alpha and all peers", "对比 node-alpha 与其余环境", "分析所有节点，包括 node-alpha"))
            assertThat(CanonicalAssetReferenceReviewer.review(query,page)).as(query).isEmpty();
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha status",page)).isPresent();
    }

    @Test void trailingExecutionRestrictionsDoNotExcludeTheNamedAsset() {
        var catalog = page(candidate("db223", "LiveData测试库_223"), candidate("db224", "LiveData测试库_224"));
        String restrictions = "。如果当前权限或模板无法取得证据，请说明原因。请勿修改数据库、使用 SSH 或查互联网。";
        assertThat(CanonicalAssetReferenceReviewer.review(
            "请在授权的数据库实例中找到 LiveData测试库_223。只使用授权的只读 MySQL 诊断模板查询一项 InnoDB 指标 Innodb_buffer_pool_read_requests，并说明采集时间和证据来源"
                + restrictions, catalog).orElseThrow().metadata())
            .containsEntry("selectedAssetIds", List.of("db223"));
        for (String query : List.of("请勿查询 LiveData测试库_223", "对比 LiveData测试库_223 和其他节点",
                "查询 LiveData测试库_223 以外的库", "分析 LiveData测试库_223。请勿修改数据库或查询其他库")) {
            assertThat(CanonicalAssetReferenceReviewer.review(query + restrictions, catalog)).as(query).isEmpty();
        }
    }
    @Test void duplicateIdsUnknownContractAndShortIncidentalLabelsAreDeferred() {
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page(candidate("a","node-alpha"),candidate("a","node-alpha")))).isEmpty();
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page(candidate("A","node-alpha"),candidate("a","node-beta")))).isEmpty();
        var page=page(candidate("a","node-alpha"));page.remove("schemaVersion");
        assertThat(CanonicalAssetReferenceReviewer.review("inspect node-alpha",page)).isEmpty();
        assertThat(CanonicalAssetReferenceReviewer.review("inspect db status",page(candidate("a","db")))).isEmpty();
    }
}
