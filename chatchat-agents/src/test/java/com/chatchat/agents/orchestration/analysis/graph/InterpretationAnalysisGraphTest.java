package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.runtime.plan.execution.AgentPlanPipelineContinuation;
import com.chatchat.agents.runtime.plan.execution.AgentPlanSuspendedException;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static com.chatchat.agents.orchestration.analysis.graph.InterpretationAnalysisGraph.Phase.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class InterpretationAnalysisGraphTest {
    @ParameterizedTest
    @EnumSource(value = InterpretationAnalysisGraph.Phase.class, names = {"FINAL_INITIAL", "FINAL_SUPPLEMENTAL"})
    void choosesOneFinalizationPath(InterpretationAnalysisGraph.Phase finalization) {
        var visited = new ArrayList<InterpretationAnalysisGraph.Phase>();
        Map<String, Object> metadata = new LinkedHashMap<>();
        new InterpretationAnalysisGraph().execute(phase -> {
            visited.add(phase);
            return switch (phase) {
                case PREPARE -> INITIAL_DATA;
                case INITIAL_DATA -> INITIAL_ANALYSIS;
                case INITIAL_ANALYSIS -> finalization;
                case FINAL_INITIAL, FINAL_SUPPLEMENTAL -> END;
                default -> throw new AssertionError("Unexpected phase: " + phase);
            };
        }, metadata);
        assertThat(visited).containsExactly(PREPARE, INITIAL_DATA, INITIAL_ANALYSIS, finalization);
        assertThat(metadata).containsEntry("analysisPipelinePhase", finalization.name());
        assertThat((List<?>) metadata.get("analysisPipelineNodes")).hasSize(4);
    }

    @Test void invalidTransitionCannotSkipDataAdmission() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertThatThrownBy(() -> new InterpretationAnalysisGraph().execute(p -> FINAL_INITIAL, metadata))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("Invalid analysis transition");
        assertThat(metadata).containsEntry("analysisPipelineStatus", "FAILED");
    }

    @Test void durableSuspensionIsNotRetriedOrWrapped() {
        var suspension = new AgentPlanSuspendedException(mock(AgentPlanPipelineContinuation.class));
        var visited = new ArrayList<InterpretationAnalysisGraph.Phase>();
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertThatThrownBy(() -> new InterpretationAnalysisGraph().execute(phase -> {
            visited.add(phase);
            if (phase == PREPARE) return INITIAL_DATA;
            throw suspension;
        }, metadata)).isSameAs(suspension);
        assertThat(visited).containsExactly(PREPARE, INITIAL_DATA);
        assertThat(metadata).containsEntry("analysisPipelineStatus", "SUSPENDED");
    }

    @Test void corruptedBackEdgeCannotReenterAnalysisOrReportSuccess() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertThatThrownBy(() -> new InterpretationAnalysisGraph().execute(phase -> switch (phase) {
            case PREPARE -> INITIAL_DATA;
            case INITIAL_DATA -> INITIAL_ANALYSIS;
            case INITIAL_ANALYSIS -> INITIAL_DATA;
            default -> throw new AssertionError("Must not publish");
        }, metadata)).isInstanceOf(RuntimeException.class);
        assertThat(metadata).containsEntry("analysisPipelineStatus", "FAILED");
        assertThat((List<?>) metadata.get("analysisPipelineNodes")).hasSize(3);
    }
}
