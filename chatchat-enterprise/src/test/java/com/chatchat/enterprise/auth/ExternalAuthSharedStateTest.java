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
