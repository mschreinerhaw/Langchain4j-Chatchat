package com.chatchat.api.controller.datascience;

import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.chat.skills.domain.application.DomainSkillService;
import com.chatchat.chat.skills.domain.importing.DomainSkillImportTaskService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;

import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DomainSkillNativeActorTest {
    @Test
    void importsThroughTheAuthenticatedStableRuntimeUser() {
        var user = mock(EnterpriseAdminService.UserView.class);
        when(user.permissionCodes()).thenReturn(List.of("capability:data-science"));
        var request = new MockHttpServletRequest();
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW, user);
        request.setAttribute(ApiAuthenticationFilter.CURRENT_TENANT_ID, "tenant");
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USER_ID, "stable-actor-id");
        request.setAttribute(ApiAuthenticationFilter.CURRENT_USERNAME, "display-name");
        var imports = mock(DomainSkillImportTaskService.class);
        var controller = new DomainSkillController(mock(DomainSkillService.class), imports);
        var content = "# Summarize supplied data".getBytes(StandardCharsets.UTF_8);
        var upload = new MockMultipartFile("file", "SKILL.md", "text/markdown", content);

        controller.importFile(upload, "summary", "test", true, "RUNTIME", request);

        verify(imports).enqueueFile(eq("tenant"), eq("stable-actor-id"), aryEq(content),
            eq("SKILL.md"), eq("summary"), eq("test"), eq(new DomainSkillService.ImportOptions(true, "RUNTIME")));
    }
}
