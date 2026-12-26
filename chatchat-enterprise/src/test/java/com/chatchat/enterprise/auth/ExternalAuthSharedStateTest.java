package com.chatchat.enterprise.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExternalAuthSharedStateTest {
    @TempDir Path database;

    @Test
    void removalClearsOnlyTheSelectedProviderAndItsDependentRecords() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:deleteAuth;DB_CLOSE_DELAY=-1", "sa", "");
        var auth = store(source);
        var jdbc = new JdbcTemplate(source);
        for (String code : java.util.List.of("first", "other")) {
            jdbc.update("insert into sys_auth_provider(code,tenant_id,draft,revision,enabled) values (?,'tenant','{}',1,true)", code);
            jdbc.update("insert into sys_user_identity(id,provider_code,external_id_hash,external_user_id,local_user_id,enabled) values (?,?,'h','ext','user',true)", code, code);
            jdbc.update("insert into sys_auth_session values (?,?,'user',?,10)", code, code, code);
            jdbc.update("insert into sys_auth_oidc_session values (?,?,'subject',null)", code, code);
            jdbc.update("insert into sys_auth_oidc_flow values (?,?,1,'challenge','verifier','nonce',null,10)", code, code);
            jdbc.update("insert into sys_auth_config_history values (?,1,'{}',1,'admin')", code);
            jdbc.update("insert into sys_auth_oidc_logout values (?,'target',1)", code);
        }
        auth.deleteProvider("first");
        assertThat(jdbc.queryForObject("select code from sys_auth_provider", String.class)).isEqualTo("other");
        for (String table : java.util.List.of("sys_auth_session", "sys_user_identity", "sys_auth_oidc_session",
                "sys_auth_oidc_flow", "sys_auth_config_history", "sys_auth_oidc_logout")) {
            assertThat(jdbc.queryForObject("select provider_code from " + table, String.class)).isEqualTo("other");
        }
    }

    @Test
    void separateConnectionsObservePolicyAndOneTimeStateAndPersistAcrossStoreRestart() {
        String url = "jdbc:h2:file:" + database.resolve("identity");
        var first = new DriverManagerDataSource(url, "sa", "");
        var second = new DriverManagerDataSource(url, "sa", "");
        var firstTx = new TransactionTemplate(new DataSourceTransactionManager(first));
        var secondTx = new TransactionTemplate(new DataSourceTransactionManager(second));
        var nodeOne = store(first);
        var nodeTwo = store(second);
        assertThat(nodeTwo.policy().mode()).isEqualTo("LOCAL");

        long now = Instant.now().getEpochSecond();
        firstTx.executeWithoutResult(status -> {
            nodeOne.lockPolicy();
            nodeOne.savePolicy(new ExternalAuthStore.Policy("MIXED", true, null, "/"));
            nodeOne.saveOidcFlow("fixture-state", new ExternalAuthStore.OidcFlow(
                "provider", 5, "browser-challenge", "pkce", "nonce", null, now));
        });
        assertThat(nodeTwo.policy().mode()).isEqualTo("MIXED");
        assertThatThrownBy(() -> secondTx.execute(status -> nodeTwo.takeOidcFlow("fixture-state", "provider", "wrong-challenge", null)))
            .isInstanceOf(Rejected.class);
        var flow = secondTx.execute(status -> nodeTwo.takeOidcFlow("fixture-state", "provider", "browser-challenge", null));
        assertThat(flow.revision()).isEqualTo(5);
        assertThat(flow.pkceVerifier()).isEqualTo("pkce");
        assertThatThrownBy(() -> firstTx.execute(status -> nodeOne.takeOidcFlow("fixture-state", "provider", "browser-challenge", null)))
            .isInstanceOf(Rejected.class);

        var restarted = store(new DriverManagerDataSource(url, "sa", ""));
        assertThat(restarted.policy().mode()).isEqualTo("MIXED");
        assertThatThrownBy(() -> restarted.takeOidcFlow("fixture-state", "provider", "browser-challenge", null))
            .isInstanceOf(Rejected.class);
    }

    private static ExternalAuthStore store(DriverManagerDataSource datasource) {
        var store = new ExternalAuthStore(new JdbcTemplate(datasource), new ObjectMapper());
        store.initialize();
        return store;
    }
}
