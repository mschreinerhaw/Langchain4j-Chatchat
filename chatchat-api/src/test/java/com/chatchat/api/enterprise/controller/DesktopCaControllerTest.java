package com.chatchat.api.enterprise.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DesktopCaControllerTest {
    @TempDir
    Path directory;

    @Test
    void publicDownloadIsDisabledWhenNoCaIsConfigured() {
        assertThatThrownBy(() -> new DesktopCaController("").download())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> org.assertj.core.api.Assertions.assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void privateKeyAndOversizedFilesAreNeverServed() throws IOException {
        Path file = directory.resolve("configured.pem");
        var controller = new DesktopCaController(file.toString());
        Files.writeString(file, "-----BEGIN PRIVATE KEY-----\nsecret-key\n-----END PRIVATE KEY-----\n");
        assertUnavailable(controller);
        Files.writeString(file, "X".repeat(16 * 1024 + 1));
        assertUnavailable(controller);
    }

    private static void assertUnavailable(DesktopCaController controller) {
        assertThatThrownBy(controller::download).isInstanceOfSatisfying(ResponseStatusException.class,
            failure -> org.assertj.core.api.Assertions.assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }
}
