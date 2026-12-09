package com.chatchat.enterprise.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthEndpointSecurityTest {
    @TempDir Path secrets;

    @Test
    void onlyPinnedHttpsAuthoritiesCanBeSelectedByAnAuthenticationDraft() {
        var client = new AuthEndpointClient("identity.example.test=192.0.2.75,multi.example.test:8443=10.23.45.67");
        try {
            assertThat(client.trustedUri("https://identity.example.test/oauth/jwks").getHost()).isEqualTo("identity.example.test");
            assertThat(client.trustedUri("https://multi.example.test:8443/service/tickets").getPort()).isEqualTo(8443);
            for (String url : new String[]{
                "http://identity.example.test/token", "https://identity.example.test.evil.test/token",
                "https://identity.example.test@evil.test/token", "https://identity.example.test:444/token",
                "https://identity.example.test./token", "https://identity.example.test/token#fragment",
                "https://169.254.169.254/latest/meta-data", "https://127.0.0.1/token"
            }) {
                assertThatThrownBy(() -> client.trustedUri(url)).as(url).isInstanceOf(IllegalArgumentException.class);
            }
        } finally {
            client.close();
        }
        for (String address : new String[]{"localhost", "127.0.0.1", "169.254.169.254", "::1", "100.100.100.200"}) {
            assertThatThrownBy(() -> new AuthEndpointClient("identity.example.test=" + address))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void onlySessionValidationCanUseAnExplicitHttpPin() {
        var client = new AuthEndpointClient("identity.example.test:8080=192.0.2.75,"
            + "http://identity.example.test:8080=192.0.2.76,http://192.0.2.77=192.0.2.77");
        try {
            assertThat(client.trustedSessionUri("http://identity.example.test:8080/verify").getScheme()).isEqualTo("http");
            assertThat(client.trustedSessionUri("http://192.0.2.77:80/verify").getHost()).isEqualTo("192.0.2.77");
            assertThat(client.trustedUri("https://identity.example.test:8080/jwks").getScheme()).isEqualTo("https");
            assertThatThrownBy(() -> client.trustedUri("http://identity.example.test:8080/verify"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.trustedSessionUri("https://192.0.2.77:80/verify"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.trustedSessionUri("http://identity.example.test/verify"))
                .isInstanceOf(IllegalArgumentException.class);
        } finally {
            client.close();
        }
        assertThatThrownBy(() -> new AuthEndpointClient("http://192.0.2.77=192.0.2.78"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthEndpointClient("http://identity.example.test=127.0.0.1"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void portalOriginPreservesSchemeAndNonDefaultPort() {
        assertThat(SessionTokenExternalAuthProvider.portalOrigin("HTTP://Portal.Example.Test:80/"))
            .isEqualTo("http://portal.example.test");
        assertThat(SessionTokenExternalAuthProvider.portalOrigin("http://192.0.2.75:18100"))
            .isEqualTo("http://192.0.2.75:18100");
        assertThat(SessionTokenExternalAuthProvider.portalOrigin("https://portal.example.test:443/"))
            .isEqualTo("https://portal.example.test");
        for (String origin : new String[]{"http://*.example.test", "http://user@portal.example.test",
                "http://portal.example.test/path", "http://portal.example.test/#details",
                "http://192.000.2.75", "http://0x7f000001"}) {
            assertThatThrownBy(() -> SessionTokenExternalAuthProvider.portalOrigin(origin))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void clientSecretsAreReadFromNamedFilesWithinTheConfiguredDirectory() throws Exception {
        var files = new AuthClientSecrets(secrets.toString());
        Files.writeString(secrets.resolve("fixture_secret"), "first-value\n");
        assertThat(files.read("fixture_secret")).isEqualTo("first-value");
        Files.writeString(secrets.resolve("fixture_secret"), "rotated-value");
        assertThat(files.read("fixture_secret")).isEqualTo("rotated-value");
        assertThatThrownBy(() -> files.read("../fixture_secret")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.read("missing")).isInstanceOf(IllegalArgumentException.class);
    }
}
