package com.chatchat.common.retrieval.embedding;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

public final class EmbeddingSpace {
    public static final String MAPPING_KEY = "embeddingSpace";

    private EmbeddingSpace() {}

    public static boolean acceptsEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) return false;
        try {
            URI uri = URI.create(endpoint.strip());
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return false;
            }
            String path = uri.getPath().toLowerCase(Locale.ROOT).replaceFirst("/+$", "");
            return !path.endsWith("/completions") && !path.endsWith("/responses")
                && !path.endsWith("/messages") && !path.endsWith(":generatecontent")
                && !path.endsWith(":streamgeneratecontent") && !path.endsWith("/rerank");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static String identity(String endpoint, String model, int dimension) {
        String source = Objects.toString(endpoint, "").strip();
        String name = Objects.toString(model, "").strip();
        String profile = "embedding-space.v1|" + source.length() + ":" + source + "|" + name.length() + ":" + name
            + "|" + dimension;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(profile.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
