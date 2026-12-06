package com.chatchat.agents.orchestration;

import com.chatchat.agents.orchestration.answer.AgentAnswerFinalizer;
import com.chatchat.common.interaction.InteractionToolTrace;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Complete first-round evidence remains available to the final answer. */
class ProductionFinalSummaryQualityGateE2E {
    @Test
    void completeEvidenceSurvivesFinalizationWithConfiguredToolParameters() {
        String webTool = "mcp_chatchat_mcp_server_web_search";
        var successfulFirstRound = InteractionToolTrace.builder().toolName(webTool).success(true)
            .output("{\"success\":true,\"results\":[{\"title\":\"Observed market coverage\"}]}").build();
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("requiredToolParameters", Map.of(webTool, Map.of("strict_mode", true)));

        var result = new AgentAnswerFinalizer().finishExecution("Observed market coverage in the supplied evidence.",
            List.of(successfulFirstRound), metadata, List.of("10/10 market sources covered"));

        assertThat(result.toolTraces()).containsExactly(successfulFirstRound);
        assertThat(result.answer()).contains("Observed market coverage");
    }
}
