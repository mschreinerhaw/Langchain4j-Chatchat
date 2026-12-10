package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class NativeRuntimeIdentityTest {
    @Test
    void checksPortalApplicationAgainstThePersistedAttemptAndItsAgent() {
        var users = mock(EnterpriseAdminService.class);
        var pages = mock(OpenPageService.class);
        var tasks = mock(AgentTaskLatestRepository.class);
        var identity = new NativeRuntimeIdentity(users, pages, tasks);
        String owner = "open-" + UUID.randomUUID();
        var scope = new KernelDataScope("tenant", owner, null, null, "attempt", null, Map.of());
        var task = mock(AgentTaskLatestEntity.class);
        when(task.getTenantId()).thenReturn("tenant");
        when(task.getUserId()).thenReturn(owner);
        when(task.getAgentId()).thenReturn("agent");
        when(tasks.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(task));
        when(pages.resolve("tenant", owner, "agent"))
            .thenReturn(Optional.of(new OpenPageService.Subject("local-user", Set.of("role"))));

        assertThat(identity.active(scope, null)).isTrue();
        assertThat(identity.active(scope, "other-agent")).isFalse();
        when(task.getUserId()).thenReturn("open-" + UUID.randomUUID());
        assertThat(identity.active(scope, "agent")).isFalse();
        when(task.getUserId()).thenReturn(owner);
        when(pages.resolve("tenant", owner, "agent")).thenReturn(Optional.empty());
        assertThat(identity.active(scope, "agent")).isFalse();
        verifyNoInteractions(users);
    }
}
