package com.chatchat.enterprise.auth;

import java.time.Instant;
import java.util.Map;

public interface ExternalAuthProvider {
    String protocol();

    void validate(Config config);

    default ConnectionTest testConnection(Config config) {
        return new ConnectionTest(false, false, "此认证源使用本地校验，连通性测试不适用");
    }

    VerifiedIdentity authenticate(Config config, String credential);

    record Config(String name, String protocol, String issuer, String audience, String tokenType,
                  String publicKey, String identityPath, String admissionPath, boolean autoProvision,
                  String displayNamePath, String emailPath, boolean syncProfile,
                  String jwksUrl, Ticket ticket, Oidc oidc, SessionToken sessionToken) {}

    record Ticket(String endpoint, String method, String parameter, String clientId, String secretRef,
                  String successPath, String issuerPath, String audiencePath, String expiresAtPath,
                  Integer timeoutMillis, String requestFormat, Map<String, String> requestParameters,
                  Map<String, String> requestHeaders) {}

    record Oidc(String authorizationEndpoint, String tokenEndpoint, String redirectUri, String clientId,
                String secretRef, String scopes, Integer timeoutMillis, String userInfoEndpoint) {}

    record SessionToken(String endpoint, String method, String headerName, String headerScheme,
                        String activePath, String issuerPath, String audiencePath, String expiresAtPath,
                        Integer timeoutMillis, Integer localSessionSeconds, String portalOrigin, Embed embed) {
        public SessionToken(String endpoint, String method, String headerName, String headerScheme,
                            String activePath, String issuerPath, String audiencePath, String expiresAtPath,
                            Integer timeoutMillis, Integer localSessionSeconds, String portalOrigin) {
            this(endpoint, method, headerName, headerScheme, activePath, issuerPath, audiencePath, expiresAtPath,
                timeoutMillis, localSessionSeconds, portalOrigin, null);
        }
    }

    record Embed(boolean enabled, boolean hideNavigation, boolean hideSidebar, boolean hideLogout) {}

    record ConnectionTest(boolean applicable, boolean reached, String message) {}

    record VerifiedIdentity(String externalId, String replayKey, long expiresAt, String displayName, String email,
                            OidcSession oidcSession, Instant sessionDeadline) {
        VerifiedIdentity(String externalId, String replayKey, long expiresAt, String displayName, String email,
                         OidcSession oidcSession) {
            this(externalId, replayKey, expiresAt, displayName, email, oidcSession, null);
        }

        VerifiedIdentity(String externalId, String replayKey, long expiresAt, String displayName, String email) {
            this(externalId, replayKey, expiresAt, displayName, email, null, null);
        }
    }

    record OidcSession(String subject, String sid, long startedAt) {}

}
