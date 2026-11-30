package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.CodingTaskAccess.Action;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NativeStudioCaptureContractTest {
    @Test
    void admitsUserManagedSourceOnlyBudgetToOwnerWorkspace() {
        var scope = new KernelDataScope("tenant", "owner", "request", null, "run", null, Map.of());
        var identity = new CodingInvocationContext();
        var workspace = mock(SiloCodingWorkspaceService.class);
        var evidence = mock(JdbcRuntimeEvidenceStore.class);
        when(evidence.readExecutionCheckpoint(eq(scope), anyString())).thenReturn(Optional.empty());
        when(workspace.create(scope, "studio", List.of("input"))).thenThrow(new SecurityException("owner workspace reached"));
        var service = new NativeSiloTaskService(identity, workspace, evidence, new ObjectMapper());
        var budget = new CodingTaskContract.Budget("workspace-budget:studio",
            CodingTaskContract.Budget.USER_MANAGED_DEADLINE, -1, -1, -1, 0, "unlimited", "USD", 0, 0, 1024 * 1024);

        assertThatThrownBy(() -> identity.as(scope, Set.of(Action.READ, Action.SUBMIT), () ->
            service.capture(scope, "studio", List.of("input"), "Propose source", "model", budget,
                Map.of("profile", "artifact-integrity-v1"), List.of("RESULT"), Map.of(), Map.of(),
                Map.of("dialect", "postgresql", "schema", Map.of()))))
            .isInstanceOf(SecurityException.class).hasMessage("owner workspace reached");
        verify(workspace).create(scope, "studio", List.of("input"));
    }
}
