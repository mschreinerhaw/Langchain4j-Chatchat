package com.chatchat.api.runtime.coding.workspace;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.datascience.sql.SqlGlotToolchain;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeStudioUserManagedTaskTest {
    @Test
    void nativeStudioFreezesNoModelOrTimeLimitsAndStillDeniesExecution() {
        var scope = new KernelDataScope("tenant", "user", "request", null, "run", null, Map.of());
        var evidence = mock(JdbcRuntimeEvidenceStore.class);
        when(evidence.readExecutionCheckpoint(scope, "coding:studio-native-alias:studio")).thenReturn(Optional.of("native"));
        var parser = mock(SqlGlotToolchain.class);
        when(parser.available()).thenReturn(true);
        var service = new CodingWorkspaceService(mock(DurableCodingTaskService.class), new CodingInvocationContext(),
            evidence, null, parser, new ObjectMapper(), 300);
        var nativeTasks = mock(NativeCodingTasks.class);
        var outcome = mock(CodingTaskOutcome.class);
        when(nativeTasks.submitStudio(eq(scope), eq("native"), eq("Write SQL"), eq("model"),
            any(CodingTaskContract.Budget.class), any(), any())).thenAnswer(invocation -> {
                CodingTaskContract.Budget budget = invocation.getArgument(4);
                Map<?, ?> requirements = invocation.getArgument(5);
                assertThat(budget.hasDeadline()).isFalse();
                assertThat(budget.maxModelCalls()).isEqualTo(-1);
                assertThat(budget.maxModelTokens()).isEqualTo(-1);
                assertThat(budget.maxToolCalls()).isEqualTo(-1);
                assertThat(budget.maxCodeExecutions()).isZero();
                assertThat(requirements.get("sqlRepairPolicy")).isEqualTo(Map.of("maxRepairAttempts", -1));
                return outcome;
            });
        ReflectionTestUtils.setField(service, "nativeTasks", nativeTasks);

        assertThat(service.submit(scope, "studio", "Write SQL", "postgresql", "model")).isSameAs(outcome);
    }
}
