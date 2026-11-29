package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.skills.model.SkillDefinition;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SqlInputWorkflowTest {
    @Test void syntaxDetectionDoesNotDecideWhetherSelectIsAuthorizedToExecute() {
        for (String query : List.of("SELECT 1", "-- source\nSELECT * FROM sales", "WITH t AS (SELECT 1) SELECT * FROM t",
                "Explain this:\n```sql\nSELECT * FROM sales\n```", "SELECT FROM"))
            assertThat(ProblemAnalysisPlanner.sqlSource(query)).isNotNull();
        for (String query : List.of("Create a generic table design", "What is SQL?", "Select a datasource for me"))
            assertThat(ProblemAnalysisPlanner.sqlSource(query)).isNull();
    }
    @Test void sqlWithoutCapabilitiesGoesDirectlyToClineWithoutBusinessTools() {
        var planner = mock(ProblemAnalysisPlanner.class); var direct = mock(DirectAnswerWorkflow.class);
        var policies = mock(AgentToolPolicyResolver.class); var skill = mock(SkillDefinition.class);
        var request = InteractionRequest.builder().query("SELECT * FROM sales").build();
        var context = InteractionContext.builder().build();
        when(direct.execute(request, context, skill)).thenReturn(InteractionResponse.builder().answer("Static explanation").build());
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        var response = new InteractionWorkflowCoordinator(policies, planner, direct, null)
            .execute(request, context, skill, governed);
        assertThat(response.getAnswer()).isEqualTo("Static explanation");
        verify(direct).execute(request, context, skill);
        verifyNoInteractions(planner, governed);
    }

    @Test void selectedCapabilitiesDelegatePlanningToTheGovernedBoundary() {
        var policies = mock(AgentToolPolicyResolver.class); var planner = mock(ProblemAnalysisPlanner.class);
        var direct = mock(DirectAnswerWorkflow.class);
        var request = InteractionRequest.builder().query("SELECT * FROM sales").availableTools(List.of("authorized-query")).build();
        var context = InteractionContext.builder().build();
        var governed = mock(InteractionWorkflowCoordinator.GovernedExecution.class);
        when(governed.execute(context, null)).thenReturn(InteractionResponse.builder().answer("Cline planning").build());

        var result = new InteractionWorkflowCoordinator(policies, planner, direct, null)
            .execute(request, context, mock(SkillDefinition.class), governed);

        assertThat(result.getAnswer()).isEqualTo("Cline planning");
        verify(governed).execute(context, null);
        verifyNoInteractions(planner, direct);
    }
}
