package com.chatchat.api.enterprise.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;

@RestController
public class DesktopCaController {
    public static final String DOWNLOAD_PATH = "/api/v1/enterprise/auth/desktop/ca.pem";
    private static final int MAX_PEM_BYTES = 16 * 1024;
    private final String caFile;

    public DesktopCaController(@Value("${chatchat.auth.desktop.ca-file:${CHATCHAT_AUTH_DESKTOP_CA_FILE:}}") String caFile) {
        this.caFile = caFile;
    }

    @GetMapping(DOWNLOAD_PATH)
    public ResponseEntity<byte[]> download() {
        if (caFile.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        try {
            byte[] source;
            try (var input = Files.newInputStream(Path.of(caFile))) {
                source = input.readNBytes(MAX_PEM_BYTES + 1);
            }
            String pem = new String(source, StandardCharsets.US_ASCII).strip();
            if (source.length > MAX_PEM_BYTES || !pem.matches(
                "-----BEGIN CERTIFICATE-----\\R[A-Za-z0-9+/=\\r\\n]+\\R-----END CERTIFICATE-----")) {
                throw new GeneralSecurityException("Expected a single public PEM certificate");
            }
            var certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(source));
            certificate.checkValidity();
            if (certificate.getBasicConstraints() < 0
                || !certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
                throw new GeneralSecurityException("Expected a root CA");
            }
            certificate.verify(certificate.getPublicKey());
            String encoded = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate.getEncoded());
            byte[] result = ("-----BEGIN CERTIFICATE-----\n" + encoded + "\n-----END CERTIFICATE-----\n")
                .getBytes(StandardCharsets.US_ASCII);
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/x-pem-file"))
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"enterprise-ca.pem\"")
                .header("X-Content-Type-Options", "nosniff").body(result);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企业 CA 未配置或证书无效");
        }
    }
}
