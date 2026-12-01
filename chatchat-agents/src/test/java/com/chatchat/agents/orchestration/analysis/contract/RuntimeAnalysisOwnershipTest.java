package com.chatchat.agents.orchestration.analysis.contract;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

class RuntimeAnalysisOwnershipTest {
    @Test void codingOwnershipInEitherProjectionBlocksJavaDataExploration() {
        for (Map<String, Object> metadata : List.<Map<String, Object>>of(
                Map.of("workflowFamily", "DATA_ANALYSIS"), Map.of("taskType", "DATA_ANALYSIS"),
                Map.of("workflowFamily", "DOCUMENT"), Map.of("taskType", "QA"),
                Map.of("workflowFamily", "DIRECT_ANSWER"), Map.of("workflowFamily", "ASSET_GUIDANCE"),
                Map.of("codingOwnedAnalysisActive", true),
                Map.of("analysisExecutionMode", "CODING_OWNED_DATA_ANALYSIS"))) {
            assertThatThrownBy(() -> RuntimeAnalysisOwnership.requireJavaExplorationAllowed(Map.of(), metadata))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CODING_ANALYSIS_REQUIRED");
            assertThatThrownBy(() -> RuntimeAnalysisOwnership.requireJavaExplorationAllowed(metadata, Map.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CODING_ANALYSIS_REQUIRED");
        }
        assertThatCode(() -> RuntimeAnalysisOwnership.requireJavaExplorationAllowed(Map.of(), Map.of()))
            .doesNotThrowAnyException();
    }
}
