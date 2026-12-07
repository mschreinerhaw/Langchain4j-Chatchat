package com.chatchat.api.exploration;

import com.chatchat.api.assistance.QuestionIdeaService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.api.workspace.WorkspaceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExplorationIdeaControllerTest {
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final ObjectAccessService access = mock(ObjectAccessService.class);
    private final ExplorationWorkspaceStore store = mock(ExplorationWorkspaceStore.class);
    private final ExplorationAgentBridge agents = mock(ExplorationAgentBridge.class);
    private final QuestionIdeaService ideas = mock(QuestionIdeaService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private final UserAssetService.Owner owner = new UserAssetService.Owner("tenant", "alice");
    private final ExplorationIdeaController controller =
        new ExplorationIdeaController(workspaces, access, store, agents, json, ideas);

    @BeforeEach
    void setup() {
        when(access.tenant(http)).thenReturn("tenant");
        when(access.user(http)).thenReturn("alice");
    }

    @Test
    void passesOnlyTheOwnedCurrentNodeAndDeduplicatedSelectedFilesToTheNativeService() throws Exception {
        var project = json.createObjectNode().put("title", "Customer assets");
        var nodes = project.putArray("nodes");
        var node = nodes.addObject().put("id", "node").put("question", "Check P&L");
        node.putArray("fileIds").add("current-file").add("supplement");
        node.putObject("receipt").put("resultAvailable", true).putObject("visualReport")
            .put("summary", "Net flow 20");
        nodes.addObject().put("id", "other").put("question", "Unselected history");
        when(store.get(owner, "project")).thenReturn(project);
        var suggestion = new QuestionIdeaService.Idea("Check totals", "Does opening balance plus net flow equal closing balance?");
        when(ideas.generate(eq(owner), isNull(), anyMap(), anyCollection())).thenReturn(List.of(suggestion));

        var result = controller.ideas(http,
            new ExplorationIdeaController.Request("project", "node", "Check balance", null, List.of("supplement")));

        assertThat(result.getData()).isEqualTo(List.of(suggestion));
        verify(workspaces).requireAvailable(http, "data-exploration");
        verify(ideas).generate(eq(owner), isNull(), argThat(context ->
            "Customer assets".equals(context.get("projectTitle")) && "Check balance".equals(context.get("draft"))
                && context.get("currentAnalysis") instanceof Map<?, ?> analysis
                && "Check P&L".equals(analysis.get("question")) && "Net flow 20".equals(analysis.get("summary"))
                && Boolean.TRUE.equals(analysis.get("resultAvailable"))
                && !context.toString().contains("Unselected history")), argThat(files -> List.copyOf(files).equals(List.of("current-file", "supplement"))));
    }

    @Test
    void deniedWorkspaceNeverLoadsContextOrSubmitsTheTask() {
        doThrow(new SecurityException("revoked")).when(workspaces).requireAvailable(http, "data-exploration");
        assertThatThrownBy(() -> controller.ideas(http, request())).isInstanceOf(SecurityException.class);
        verifyNoInteractions(store, agents, ideas);
    }

    @Test
    void foreignProjectNeverSubmitsANativeTask() {
        when(store.get(owner, "foreign")).thenThrow(new SecurityException("foreign project"));
        assertThatThrownBy(() -> controller.ideas(http,
            new ExplorationIdeaController.Request("foreign", "node", "", null, List.of())))
            .isInstanceOf(SecurityException.class);
        verifyNoInteractions(ideas);
    }

    @Test
    void invalidDeliveryIsAnErrorWithoutTemplateFallback() {
        when(ideas.generate(eq(owner), isNull(), anyMap(), eq(Set.of())))
            .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid delivery"));
        assertThatThrownBy(() -> controller.ideas(http, request()))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(ideas).generate(eq(owner), isNull(), anyMap(), eq(Set.of()));
    }

    @Test
    void timeoutPropagatesAndTheNextRequestCanSucceed() throws Exception {
        var suggestion = new QuestionIdeaService.Idea("Check scope", "Which accounts are included?");
        when(ideas.generate(eq(owner), isNull(), anyMap(), eq(Set.of())))
            .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Retry generation"))
            .thenReturn(List.of(suggestion));
        assertThatThrownBy(() -> controller.ideas(http, request()))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        assertThat(controller.ideas(http, request()).getData()).isEqualTo(List.of(suggestion));
        verify(ideas, times(2)).generate(eq(owner), isNull(), anyMap(), eq(Set.of()));
    }

    private static ExplorationIdeaController.Request request() {
        return new ExplorationIdeaController.Request(null, null, "Check balance", null, List.of());
    }
}
