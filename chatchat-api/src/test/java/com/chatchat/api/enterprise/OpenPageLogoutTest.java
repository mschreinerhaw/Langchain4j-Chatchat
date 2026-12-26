package com.chatchat.api.enterprise;

import com.chatchat.enterprise.auth.ExternalAuthStore;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class OpenPageLogoutTest {
    @Test
    void deletionChecksIdentityAndRevisionAndOnlyRevokesTargetSessions() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        var pages = new OpenPageService(jdbc, new ObjectMapper(), mock(EnterpriseAdminService.class));
        pages.initialize();
        for (String code : java.util.List.of("portal", "other")) {
            jdbc.update("insert into sys_open_page_app values (?,?,'unused','{}',1)", code, code + "-id");
            jdbc.update("insert into sys_open_page_session values (?,?,?,?,1,0,0)", code, code, code, code);
        }
        assertThatThrownBy(() -> pages.delete("portal", "portal-id", 2)).hasMessageContaining("409");
        assertThatThrownBy(() -> pages.delete("portal", "old-id", 1)).hasMessageContaining("409");
        assertThat(jdbc.queryForObject("select count(*) from sys_open_page_session", Integer.class)).isEqualTo(2);
        pages.delete("portal", "portal-id", 1);
        assertThat(jdbc.queryForObject("select app_code from sys_open_page_session", String.class)).isEqualTo("other");
        assertThat(jdbc.queryForObject("select app_code from sys_open_page_app", String.class)).isEqualTo("other");
        assertThatThrownBy(() -> pages.delete("portal", "portal-id", 1)).hasMessageContaining("404");
    }

    @Test
    void logoutCanExpireTheBearerWithoutRemovingTheResumeRecord() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        var pages = new OpenPageService(jdbc, new ObjectMapper(), mock(EnterpriseAdminService.class));
        pages.initialize();
        jdbc.update("insert into sys_open_page_app values ('portal','app','unused','{}',1)");
        String token = OpenPageService.TOKEN_PREFIX + "a".repeat(43);
        String hash = ExternalAuthStore.hash(token);
        long now = Instant.now().getEpochSecond();
        jdbc.update("insert into sys_open_page_session values ('owner','resume',?,'portal',1,?,?)",
            hash, now + 120, now + 3600);

        pages.revoke(token, true);
        assertThatThrownBy(() -> pages.authenticate(token)).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("select resume_hash from sys_open_page_session where session_id='owner'", String.class))
            .isEqualTo("resume");

        pages.revoke(token, false);
        assertThat(jdbc.queryForObject("select count(*) from sys_open_page_session", Integer.class)).isZero();
    }
}
