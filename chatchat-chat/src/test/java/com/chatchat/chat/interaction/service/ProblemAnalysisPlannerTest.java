package com.chatchat.chat.interaction.service;

import com.chatchat.common.runtime.analysis.model.RuntimeWorkflowFamily;
import com.chatchat.common.runtime.capability.CapabilityWorkflowRouter;
import com.chatchat.common.runtime.capability.ProblemAnalysisPlan;
import com.chatchat.common.runtime.capability.WorkflowOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ProblemAnalysisPlannerTest {
    private static final ProblemAnalysisPlan.Task ANALYZE = new ProblemAnalysisPlan.Task(
        "analyze the supplied records", ProblemAnalysisPlan.Intent.DATA_ANALYSIS, List.of("authorized records"), "computed report");
    private static final ProblemAnalysisPlan.Task READ = new ProblemAnalysisPlan.Task(
        "understand the structure", ProblemAnalysisPlan.Intent.DOCUMENT_UNDERSTANDING, List.of("same original"), "field explanation");

    @Test
    void readyPlanDoesNotRequireAClarificationQuestion() {
        var plan = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Analyze records", "records",
            "analysis", "Using the supplied values", List.of(ANALYZE), null);
        assertThat(ProblemAnalysisContracts.executable(plan)).isTrue();
    }

    @Test
    void clarificationRequiresAnActualQuestionAndCannotDispatch() {
        assertThatThrownBy(() -> new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.NEEDS_CLARIFICATION,
            "", "", "", "Ambiguous source", List.of(), " "))
            .isInstanceOf(IllegalArgumentException.class);
        var plan = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.NEEDS_CLARIFICATION,
            "", "", "", "Ambiguous source", List.of(), "Which source should this task use?");
        assertThat(ProblemAnalysisContracts.executable(plan)).isFalse();
        var response = ProblemAnalysisContracts.blockedResponse(plan);
        assertThat(response.getAnswer()).isEqualTo("Which source should this task use?");
        assertThat(response.getMetadata()).containsEntry(ProblemAnalysisPlan.METADATA_KEY, plan);
    }

    @Test
    void workflowAdmissionFailsClosedForAnUnavailablePlan() {
        var plan = ProblemAnalysisPlan.unavailable();
        assertThat(ProblemAnalysisContracts.executable(plan)).isFalse();
        assertThat(((WorkflowOutcome) ProblemAnalysisContracts.blockedResponse(plan).getMetadata()
            .get(WorkflowOutcome.METADATA_KEY)).type()).isEqualTo(WorkflowOutcome.Type.FAILED);
    }

    @ParameterizedTest
    @EnumSource(ProblemAnalysisPlan.SqlIntent.class)
    void acceptedSqlIntentSurvivesTheCurrentPublicContract(ProblemAnalysisPlan.SqlIntent intent) throws Exception {
        String query = "SELECT score FROM observations";
        assertThat(ProblemAnalysisContracts.sqlSource(query)).isEqualTo(query);
        var original = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Use the source", "observations",
            "analysis", "Preserve the chosen SQL intent", List.of(ANALYZE), null, null, intent);
        var mapper = new ObjectMapper();
        var decoded = mapper.readValue(mapper.writeValueAsBytes(original), ProblemAnalysisPlan.class);
        assertThat(decoded.sqlIntent()).isEqualTo(intent);
        assertThat(decoded.tasks()).containsExactly(ANALYZE);
    }

    @Test
    void sqlSyntaxDetectionDoesNotTreatAQuestionAsAStatement() {
        assertThat(ProblemAnalysisContracts.sqlSource("Could you explain SQL and its permissions?")).isNull();
        assertThat(ProblemAnalysisContracts.sqlSource("Review:\n```sql\nSELECT 1\n```")).isEqualTo("SELECT 1\n");
    }

    @Test
    void aStatementWithoutAuthorizedRowsDoesNotProduceADataAnalysisResult() {
        var plan = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Analyze SQL results", "SQL",
            "analysis", "Row source required", List.of(ANALYZE), null, null, ProblemAnalysisPlan.SqlIntent.EXECUTE);
        var response = ProblemAnalysisContracts.sqlDataRequired(plan);
        var outcome = (WorkflowOutcome) response.getMetadata().get(WorkflowOutcome.METADATA_KEY);
        assertThat(outcome.type()).isEqualTo(WorkflowOutcome.Type.INPUT_REQUIRED);
        assertThat(response.getMetadata()).containsEntry(ProblemAnalysisPlan.METADATA_KEY, plan);
    }

    @Test
    void inventingAFilePathOrChangingTheHashFailsAtTheContractBoundary() {
        String hash = "b".repeat(64);
        assertThatThrownBy(() -> new ProblemAnalysisPlan.FileInput("records.xlsx", "input/private.xlsx", "xlsx", 1, hash))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProblemAnalysisPlan.FileInput("records.xlsx",
            "user-asset:" + "a".repeat(64) + ":" + "c".repeat(64), "xlsx", 1, hash))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProblemAnalysisPlan.FileAnalysis(List.of(), ProblemAnalysisPlan.ToolDataDependency.NONE))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void understandingAndAnalyzingTheSameAuthorizedFileUseOneWorkflowWithoutDroppingGoals() {
        var plan = filePlan(ProblemAnalysisPlan.ToolDataDependency.NONE);
        assertThat(new CapabilityWorkflowRouter().requiredWorkflows(plan)).containsExactly(RuntimeWorkflowFamily.DATA_ANALYSIS);
        assertThat(ProblemAnalysisContracts.executable(plan)).isTrue();
        assertThat(plan.tasks()).containsExactly(READ, ANALYZE);
    }

    @Test
    void requiredExternalDataCannotBeBypassedByFilePreparation() {
        assertThat(ProblemAnalysisContracts.executable(filePlan(ProblemAnalysisPlan.ToolDataDependency.REQUIRED))).isFalse();
        var plan = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Understand and analyze", "records",
            "analysis", "Input attachment expected", List.of(READ, ANALYZE), "");
        assertThat(ProblemAnalysisContracts.executable(plan)).isFalse();
    }

    @Test
    void multipleGoalsArePreservedAndDoNotImplicitlyAuthorizeAnAction() {
        var plan = new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Explain and execute", "service",
            "workflow", "Two independent goals",
            List.of(new ProblemAnalysisPlan.Task("Explain the interface", ProblemAnalysisPlan.Intent.ASSET_USAGE_GUIDANCE,
                List.of("contract"), "explanation"),
                new ProblemAnalysisPlan.Task("Execute the action", ProblemAnalysisPlan.Intent.ACTION_EXECUTION,
                    List.of("parameters"), "execution receipt")), "");
        assertThat(new CapabilityWorkflowRouter().requiredWorkflows(plan)).containsExactly(
            RuntimeWorkflowFamily.ASSET_GUIDANCE, RuntimeWorkflowFamily.ACTION);
        assertThat(ProblemAnalysisContracts.executable(plan)).isFalse();
        assertThat(ProblemAnalysisContracts.blockedResponse(plan).getAnswer()).contains(
            "Explain the interface", "Execute the action");
    }

    private ProblemAnalysisPlan filePlan(ProblemAnalysisPlan.ToolDataDependency dependency) {
        var file = new ProblemAnalysisPlan.FileInput("records.xlsx", "user-asset:"+"a".repeat(64)+":"+"b".repeat(64),
            "application/octet-stream", 100, "b".repeat(64));
        return new ProblemAnalysisPlan(ProblemAnalysisPlan.Status.READY, "Understand and analyze", "workbook",
            "analysis", "Use one authorized original", List.of(READ, ANALYZE), "",
            new ProblemAnalysisPlan.FileAnalysis(List.of(file), dependency));
    }
}
