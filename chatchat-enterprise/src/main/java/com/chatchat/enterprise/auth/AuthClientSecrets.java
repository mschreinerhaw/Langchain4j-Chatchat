package com.chatchat.enterprise.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
class AuthClientSecrets {
    private final String directory;

    AuthClientSecrets(@Value("${chatchat.auth.client-secret-directory:}") String directory) {
        this.directory = directory;
    }

    String read(String ref) {
        if (ref == null) return null;
        if (!ref.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}") || directory.isBlank()) {
            throw new IllegalArgumentException("认证客户端密钥引用无效");
        }
        try {
            Path root = Path.of(directory).toRealPath();
            Path secret = root.resolve(ref).toRealPath();
            if (!secret.startsWith(root) || !Files.isRegularFile(secret)) {
                throw new IOException();
            }
            try (var stream = Files.newInputStream(secret)) {
                byte[] contents = stream.readNBytes(4097);
                String value = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(contents)).toString().strip();
                if (contents.length > 4096 || !JwtExternalAuthProvider.validText(value, 4096)) throw new IOException();
                return value;
            }
        } catch (IOException unavailable) {
            throw new IllegalArgumentException("认证客户端密钥引用不可用");
        }
    }
}
