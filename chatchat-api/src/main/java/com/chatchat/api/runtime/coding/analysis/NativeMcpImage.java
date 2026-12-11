package com.chatchat.api.runtime.coding.analysis;

import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/** Recognizes the governed MCP ImageContent shape without resolving external URLs. */
record NativeMcpImage(String mediaType, String extension, byte[] bytes) {
    private static final int MAX_BYTES = 5 * 1024 * 1024;

    static boolean declared(Map<String, Object> row) {
        return "image".equals(row.get("type")) && row.get("mimeType") instanceof String;
    }

    static NativeMcpImage decode(Map<String, Object> row) {
        if (!declared(row) || !(row.get("data") instanceof String encoded) || encoded.isBlank()
                || encoded.length() > 4 * ((MAX_BYTES + 2) / 3)) return null;
        String mime = row.get("mimeType").toString();
        String extension = switch (mime) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            default -> null;
        };
        if (extension == null) return null;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (bytes.length > MAX_BYTES || !matches(extension, bytes)) return null;
        return new NativeMcpImage(mime, extension, bytes);
    }

    private static boolean matches(String extension, byte[] bytes) {
        if (bytes.length < 12) return false;
        String header = HexFormat.of().formatHex(bytes, 0, 12);
        return switch (extension) {
            case "png" -> header.startsWith("89504e470d0a1a0a");
            case "jpg" -> header.startsWith("ffd8ff");
            case "gif" -> header.startsWith("474946383761") || header.startsWith("474946383961");
            case "webp" -> header.startsWith("52494646") && header.endsWith("57454250");
            default -> false;
        };
    }
}
