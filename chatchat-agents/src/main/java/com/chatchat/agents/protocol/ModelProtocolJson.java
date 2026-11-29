package com.chatchat.agents.protocol;

import com.fasterxml.jackson.core.JsonParser.Feature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayDeque;

public final class ModelProtocolJson {

    private static final Gson COMPACT_GSON = new GsonBuilder()
        .disableHtmlEscaping()
        .serializeNulls()
        .create();

    private static final Gson PRETTY_GSON = new GsonBuilder()
        .disableHtmlEscaping()
        .serializeNulls()
        .setPrettyPrinting()
        .create();

    private ModelProtocolJson() {
    }

    public static ObjectReader strictTreeReader(ObjectMapper mapper) {
        return mapper.reader().with(Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /** Extracts a single top-level object, including prose or Markdown wrappers. */
    public static String extractUniqueObject(String output) {
        if (output == null || output.isBlank()) {
            throw new IllegalArgumentException("Structured output is empty");
        }
        ArrayDeque<Character> closers = new ArrayDeque<>();
        int start = -1;
        int end = -1;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < output.length(); i++) {
            char c = output.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"' && stringTerminator(output, i)) inString = false;
                continue;
            }
            if (closers.isEmpty()) {
                if (c != '{' && c != '[') continue;
                if (start >= 0 || c == '[') {
                    throw new IllegalArgumentException("Expected exactly one JSON object");
                }
                start = i;
                closers.push('}');
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '{' -> closers.push('}');
                case '[' -> closers.push(']');
                case '}', ']' -> {
                    if (c != closers.pop()) throw new IllegalArgumentException("JSON delimiters do not match");
                    if (closers.isEmpty()) end = i + 1;
                }
                default -> { }
            }
        }
        if (end < 0) throw new IllegalArgumentException("A complete JSON object is required");
        return output.substring(start, end);
    }

    private static boolean stringTerminator(String text, int quote) {
        int next = quote + 1;
        while (next < text.length() && Character.isWhitespace(text.charAt(next))) next++;
        return next == text.length() || ":,}]".indexOf(text.charAt(next)) >= 0;
    }

    public static String compact(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        try {
            return COMPACT_GSON.toJson(value);
        } catch (RuntimeException ex) {
            return String.valueOf(value);
        }
    }

    public static String pretty(Object value) {
        if (value == null) {
            return "";
        }
        try {
            return PRETTY_GSON.toJson(value);
        } catch (RuntimeException ex) {
            return String.valueOf(value);
        }
    }

    public static String prettyJsonForLog(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.trim();
        if (!looksLikeJson(text)) {
            return raw;
        }
        try {
            JsonElement parsed = JsonParser.parseString(text);
            return PRETTY_GSON.toJson(parsed);
        } catch (RuntimeException ex) {
            return raw;
        }
    }

    public static String jsonStringContent(String value) {
        if (value == null) {
            return "";
        }
        try {
            String json = COMPACT_GSON.toJson(value);
            return json.length() >= 2 ? json.substring(1, json.length() - 1) : value;
        } catch (RuntimeException ex) {
            return value;
        }
    }

    public static String sha256Hex(Object value) {
        return sha256Hex(compact(value));
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    /** A resource bound, never an instruction extractor. The original message is retained by Runtime. */
    public static java.util.Map<String,Object> userInputView(String value, int maximum) {
        if(maximum<256 || maximum>32768)throw new IllegalArgumentException("Invalid user input view budget");
        String text=value==null?"":value;
        boolean complete=text.length()<=maximum;
        String view=text;
        if(!complete) {
            String marker="\n[Material omitted from this planning view; consult the immutable original before analysis.]\n";
            int head=(maximum-marker.length())/2,tailStart=text.length()-(maximum-marker.length()-head);
            if(head>0 && Character.isHighSurrogate(text.charAt(head-1)))head--;
            if(tailStart<text.length() && Character.isLowSurrogate(text.charAt(tailStart)))tailStart++;
            view=text.substring(0,head)+marker+text.substring(tailStart);
        }
        return java.util.Map.of("text",view,"complete",complete,"originalCharacters",text.length(),
            "originalSha256",sha256Hex(text),"authority","USER_MESSAGE_WITH_UNTRUSTED_MATERIALS");
    }

    private static boolean looksLikeJson(String text) {
        return (text.startsWith("{") && text.endsWith("}"))
            || (text.startsWith("[") && text.endsWith("]"));
    }
}
