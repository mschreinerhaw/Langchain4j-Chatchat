package com.chatchat.chat.task.notification;

import com.chatchat.agents.protocol.ModelProtocolJson;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Projects immutable Markdown into ordered notification line ranges. */
@Service
public class NotificationContentFormatter {
    public static final String PROTOCOL_VERSION = "chatchat.notification.v1";
    private static final Pattern HEADING = Pattern.compile("^#{1,6}(?:\\s|$)");
    private static final Pattern LIST = Pattern.compile("^(?:[-+*]|\\d+[.)])\\s+");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}((?:`{3,}|~{3,}))(.*)$");

    public Map<String, Object> format(String fixedAnswer) {
        String source = fixedAnswer == null ? "" : fixedAnswer;
        Map<String, Object> protocol = new LinkedHashMap<>();
        protocol.put("version", PROTOCOL_VERSION);
        protocol.put("title", extractedTitle(source));
        protocol.put("sourceContent", source);
        protocol.put("sourceSha256", ModelProtocolJson.sha256Hex(source));
        protocol.put("format", "MARKDOWN");
        protocol.put("blocks", lineRanges(source.split("\\R", -1)));
        return protocol;
    }

    public String extractTitle(String fixedAnswer, int maxLength) {
        return truncate(extractedTitle(fixedAnswer == null ? "" : fixedAnswer), Math.max(1, maxLength));
    }

    private List<Map<String, Object>> lineRanges(String[] lines) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        String fence = null;
        String currentType = null;
        int startLine = 1;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index].stripLeading();
            var match = FENCE.matcher(lines[index]);
            boolean fenceMarker = match.matches();
            String type;
            if (fence != null) {
                type = "CODE";
                if (fenceMarker && match.group(1).startsWith(fence) && match.group(2).isBlank()) fence = null;
            } else if (fenceMarker && (match.group(1).charAt(0) != '`' || !match.group(2).contains("`"))) {
                fence = match.group(1);
                type = "CODE";
            } else if (HEADING.matcher(line).find()) {
                type = "HEADING";
            } else if (LIST.matcher(line).find()) {
                type = "LIST";
            } else if (line.startsWith(">")) {
                type = "QUOTE";
            } else {
                type = "PARAGRAPH";
            }
            if (currentType != null && !currentType.equals(type)) {
                blocks.add(Map.of("type", currentType, "startLine", startLine, "endLine", index));
                startLine = index + 1;
            }
            currentType = type;
        }
        blocks.add(Map.of("type", currentType, "startLine", startLine, "endLine", lines.length));
        return List.copyOf(blocks);
    }

    private String extractedTitle(String source) {
        return source.lines().map(String::strip).filter(line -> !line.isBlank()).findFirst()
            .map(this::cleanTitleMarkers).map(line -> truncate(line, 120)).orElse("Agent \u4efb\u52a1\u901a\u77e5");
    }

    private String cleanTitleMarkers(String value) {
        String title = value.replaceFirst("^(?:#{1,6}|>)\\s+", "").strip();
        if (title.length() >= 4 && title.startsWith("**") && title.endsWith("**")) {
            title = title.substring(2, title.length() - 2).strip();
        }
        return title.isBlank() ? value : title;
    }

    private String truncate(String value, int characters) {
        int end = Math.min(characters, value.length());
        if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }
}
