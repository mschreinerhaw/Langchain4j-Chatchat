package com.chatchat.api.agent.task;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.chat.task.core.AgentTaskService;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.enterprise.service.EnterpriseAdminService.UserView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class OpenPagePlainChatTest {
    private static final String OWNER = "open-04301393-c556-41d3-9378-811c866e847b";

    @Mock private AgentTaskService tasks;
    @Mock private SkillCatalogService catalog;
    @InjectMocks private AgentTaskController controller;

    @Test
    void admitsDefaultModelConversationWithoutGrantingTools() {
        var task = task("llm_chat", "general", null);
        assertThat(controller.submit(task, portal(List.of("workspace:chat:interact"))).getCode()).isEqualTo(200);
        assertThat(task.getUserId()).isEqualTo(OWNER);
        assertThat(task.getAvailableTools()).isEmpty();
        verify(tasks).submit(task);
        verifyNoInteractions(catalog);
    }

    @Test
    void stillRejectsUnpublishedAgentAndPlainChatWithoutPermission() {
        var chatPermission = List.of("workspace:chat:interact");
        assertThat(controller.submit(task("agent_chat", "general", null), portal(chatPermission)).getCode()).isEqualTo(400);
        assertThat(controller.submit(task("llm_chat", "general", "other"), portal(chatPermission)).getCode()).isEqualTo(400);
        assertThat(controller.submit(task("llm_chat", "general", null), portal(List.of())).getCode()).isEqualTo(400);
        verifyNoInteractions(tasks);
    }

    private static AgentTaskSubmitRequest task(String mode, String agent, String skill) {
        var task = new AgentTaskSubmitRequest();
        task.setMode(mode);
        task.setAgentId(agent);
        task.setSkillId(skill);
        task.setQuery("1+1?");
        task.setAvailableTools(List.of("ungranted"));
        return task;
    }

    private static MockHttpServletRequest portal(List<String> permissions) {
        var user = new UserView(OWNER, "tenant-a", null, null, null, OWNER,
            "Portal user", null, null, "enabled", null, List.of(), permissions, null, null, false);
        var request = new MockHttpServletRequest();
        request.setAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant-a");
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USER_ID, OWNER);
        request.setAttribute(OpenPageService.REQUEST_SCOPE, new OpenPageService.Access("portal", null, user, null));
        return request;
    }
}
