package com.chatchat.agents.runtime.toolcall;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads only unambiguous literal identifiers next to labels from the published schema. */
final class TemplateQueryLiterals {
    private static final String IDENTIFIER_SUFFIX = "(?:编号|号码|标识符|标识|代码|号|\\s+(?i:id|identifier|number|code))";
    private static final Pattern IDENTIFIER_LABEL = Pattern.compile("^(.{1,40}?)"+IDENTIFIER_SUFFIX+"$");
    private static final String NUMBER = "(?<![A-Za-z0-9])([0-9]{5,64})(?![A-Za-z0-9])";
    private static final Pattern CURRENT_SCOPE = Pattern.compile(
        "当前|截至目前|现时|(?i:\\b(?:current|as of now|at present)\\b)");
    private static final Pattern DATE_DEFAULT = Pattern.compile("[0-9]{8}|[0-9]{4}-[0-9]{2}-[0-9]{2}(?:T.*)?");
    private static final Pattern TEMPORAL_LABEL = Pattern.compile(
        "(?:日期|时间)$|(?i:\\b(?:date|time|timestamp)$)");

    private TemplateQueryLiterals() {}

    static Map<String,String> identifiers(String query, Map<String,Object> property) {
        if (query == null || query.isBlank() || !"string".equals(property.get("type"))
                || !(property.get("description") instanceof String description)) return Map.of();
        var label=IDENTIFIER_LABEL.matcher(description.strip());
        if (!label.matches()) return Map.of();
        String subject=Pattern.quote(label.group(1).strip());
        String name=subject+IDENTIFIER_SUFFIX+"?";
        var matches=new LinkedHashMap<String,String>();
        collect(matches, Pattern.compile(name+"\\s*(?:为|是|[:：=＃#])?\\s*"+NUMBER,
            Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE), query);
        collect(matches, Pattern.compile(NUMBER+"\\s*"+name,
            Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE), query);
        return matches;
    }

    private static void collect(Map<String,String> result,Pattern pattern,String query) {
        var hits=pattern.matcher(query);
        while (hits.find()) result.putIfAbsent(hits.group(1),hits.group());
    }

    static boolean requestsCurrentData(String query) {
        return query!=null&&CURRENT_SCOPE.matcher(query).find();
    }

    static boolean temporal(Map<String,Object> property) {
        if ("date".equals(property.get("format")) || "date-time".equals(property.get("format"))) return true;
        return property.get("description") instanceof String description
            && TEMPORAL_LABEL.matcher(description.strip()).find();
    }

    static boolean fixedDateDefault(Map<String,Object> property) {
        return temporal(property) && java.util.stream.Stream.of("default","defaultValue","default_value")
            .map(property::get).filter(java.util.Objects::nonNull)
            .anyMatch(value->DATE_DEFAULT.matcher(value.toString()).matches());
    }
}
