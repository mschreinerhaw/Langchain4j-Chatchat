package com.chatchat.agents.runtime.plan.review;

import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import java.text.Normalizer;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

/** Resolves literal canonical references against a complete authorized discovery page. */
public final class CanonicalAssetReferenceReviewer {
    public static final String MODE = "RUNTIME_EXACT_CANONICAL_ASSET_REFERENCE";
    private static final Pattern QUALIFIED_REFERENCE = Pattern.compile(
        "(?iu)(?:\\b(?:no|not|never|neither|nor|don't|dont|except|exclude|excluding|ignore|without|instead|rather)\\b|不|非|无|勿|别|排除|忽略|除外|以外|之外|其他|其它|其余|替代)");
    // One literal name does not prove that the request is limited to one target.
    // Preserve semantic admission for comparisons and inclusive/multiple scopes.
    private static final Pattern MULTI_TARGET_REFERENCE = Pattern.compile(
        "(?iu)(?:\\b(?:compare|comparison|versus|vs|both|either|all|every|including|other)\\b|比较|对比|所有|全部|各个|每个|以及|同时|还有)");
    // These complete clauses restrict execution or explain missing evidence. They never name an asset.
    private static final Pattern TRAILING_OPERATION_CONSTRAINT = Pattern.compile(
        "(?:如果(?:当前)?权限或模板无法取得证据[,，]\\s*请说明原因"
            + "|请勿(?:修改数据库|使用 ssh|查互联网)(?:\\s*[、,，或]\\s*(?:修改数据库|使用 ssh|查互联网))*)"
            + "\\s*[。！？.!?]?$");
    private CanonicalAssetReferenceReviewer() {}

    /** Preserves literal spacing from the user's request before the catalog lookup. */
    public static String preserveLiteralSpacing(String query, String assetName) {
        if (query == null || query.length() > 32_000 || assetName == null || assetName.length() > 128
                || assetName.isBlank() || literalReference(normalize(query), normalize(assetName))) return assetName;
        var parts = assetName.codePoints().filter(code -> !Character.isWhitespace(code) && !Character.isSpaceChar(code))
            .mapToObj(code -> Pattern.quote(Character.toString(code))).toList();
        if (parts.size() < 3) return assetName;
        var matcher = Pattern.compile(String.join("\\h*+", parts), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
            .matcher(query);
        String unique = null;
        while (matcher.find()) {
            if (matcher.start() > 0 && identifierPart(query.codePointBefore(matcher.start()))
                    || matcher.end() < query.length() && identifierPart(query.codePointAt(matcher.end()))) continue;
            String found = matcher.group();
            if (unique != null && !unique.equals(found)) return assetName;
            unique = found;
        }
        return unique == null ? assetName : unique;
    }

    public static Optional<InterpretationPlanRuntime.StepReview> review(String userQuery, Object output) {
        String query = targetReferenceText(normalize(userQuery));
        if (query.isEmpty() || QUALIFIED_REFERENCE.matcher(query).find()
            || MULTI_TARGET_REFERENCE.matcher(query).find()) return Optional.empty();
        return reviewMatching(output, (asset, field) -> literalReference(query, normalize(text(asset.get(field)))),
            "The request names one canonical authorized asset.");
    }

    private static String targetReferenceText(String query) {
        while (true) {
            var constraint = TRAILING_OPERATION_CONSTRAINT.matcher(query);
            if (!constraint.find() || constraint.start() == 0) return query;
            String prefix = query.substring(0, constraint.start()).stripTrailing();
            if (prefix.isEmpty() || "。！？!?;；".indexOf(prefix.charAt(prefix.length() - 1)) < 0) return query;
            query = prefix;
        }
    }

    /** Verify the explicit target in the validated Cline plan against the authorized catalog. */
    public static Optional<InterpretationPlanRuntime.StepReview> reviewPlanBinding(Object resolvedInput, Object output) {
        if (!(resolvedInput instanceof Map<?,?> input) || !(input.get("filters") instanceof Map<?,?> filters))
            return Optional.empty();
        String name = normalize(text(filters.get("assetName")));
        if (name.isEmpty()) return Optional.empty();
        String environment = normalize(text(filters.get("env")));
        return reviewMatching(output, (asset, field) ->
                name.equals(normalize(text(asset.get(field))))
                && (environment.isEmpty() || environment.equals(normalize(text(asset.get("environment"))))),
            "Runtime verified the Cline plan's exact target against the authorized catalog.");
    }

    private static Optional<InterpretationPlanRuntime.StepReview> reviewMatching(
            Object output, BiPredicate<Map<?,?>, String> matchesReference, String reason) {
        if (!(output instanceof Map<?,?> page)
            || !"asset_query_result.v1".equals(page.get("schemaVersion"))
            || !Boolean.TRUE.equals(page.get("success"))
            || !completePage(page)
            || !(page.get("assets") instanceof List<?> candidates) || candidates.isEmpty()
            || !(page.get("returnedCount") instanceof Number count) || count.doubleValue()!=candidates.size())
            return Optional.empty();
        Set<String> allIds = new HashSet<>();
        Map<String,String> matches = new LinkedHashMap<>();
        for (Object candidate : candidates) {
            if (!(candidate instanceof Map<?,?> entry) || !(entry.get("asset") instanceof Map<?,?> asset))
                return Optional.empty();
            String id = text(asset.get("id"));
            if (id.isEmpty() || !allIds.add(id.toLowerCase(Locale.ROOT))) return Optional.empty();
            if (!Boolean.TRUE.equals(asset.get("enabled"))) continue;
            for (String field : List.of("name", "displayName")) {
                if (matchesReference.test(asset, field)) matches.put(id, field);
            }
        }
        if (matches.size()!=1) return Optional.empty();
        if (!unavailableReferencesAreDisjoint(matchesReference,page,allIds)) return Optional.empty();
        var selected=matches.entrySet().iterator().next();
        return Optional.of(InterpretationPlanRuntime.StepReview.accepted(
            reason,
            Map.of("toolResultReviewSkipped",true,"toolResultReviewMode",MODE,
                "selectedAssetIds",List.of(selected.getKey()),"assetReferenceMatchedField",selected.getValue())));
    }

    private static boolean completePage(Map<?, ?> page) {
        if (!"AUTHORIZED_CATALOG".equals(page.get("catalogMode"))) {
            return Boolean.FALSE.equals(page.get("possiblyTruncated"));
        }
        boolean complete = page.get("pagination") instanceof Map<?, ?> pagination
            ? Boolean.FALSE.equals(pagination.get("hasMore"))
            : Boolean.TRUE.equals(page.get("catalogComplete"))
                && Boolean.FALSE.equals(page.get("possiblyTruncated"));
        return complete && page.get("catalogVersion") instanceof String version && !version.isBlank()
            && page.get("authorizedAssetCount") instanceof Number total
            && page.get("returnedCount") instanceof Number returned
            && total.doubleValue() == returned.doubleValue();
    }

    /** Unrelated unavailable assets do not invalidate an exact authorized identity.
     * Their complete identities must still be present so ambiguity cannot be hidden. */
    private static boolean unavailableReferencesAreDisjoint(
            BiPredicate<Map<?,?>, String> matchesReference,Map<?,?> page,Set<String> ids) {
        Object raw=page.get("unavailableAssets");
        List<?> unavailable=raw instanceof List<?> list?list:List.of();
        if (page.get("unavailableCount") instanceof Number count) {
            if (count.doubleValue()!=unavailable.size()) return false;
        } else if (!unavailable.isEmpty()) return false;
        for (Object candidate : unavailable) {
            if (!(candidate instanceof Map<?,?> entry) || !(entry.get("asset") instanceof Map<?,?> asset)) return false;
            String id=text(asset.get("id"));
            if (id.isEmpty() || !ids.add(id.toLowerCase(Locale.ROOT))) return false;
            String name=normalize(text(asset.get("name"))),display=normalize(text(asset.get("displayName")));
            if (name.isEmpty() && display.isEmpty()) return false;
            if (matchesReference.test(asset,"name") || matchesReference.test(asset,"displayName")) return false;
        }
        return true;
    }

    private static boolean literalReference(String query, String name) {
        if (name.isEmpty()) return false;
        if (query.equals(name)) return true;
        // Short labels are only decisive when supplied as the entire reference.
        if (name.codePointCount(0,name.length())<3) return false;
        int offset=0;
        while ((offset=query.indexOf(name,offset))>=0) {
            int end=offset+name.length();
            if ((offset==0 || !identifierPart(query.codePointBefore(offset)))
                && (end==query.length() || !identifierPart(query.codePointAt(end)))) return true;
            offset=end;
        }
        return false;
    }
    private static boolean identifierPart(int codePoint) {
        return codePoint=='_' || codePoint=='-' || codePoint=='.'
            || (Character.isLetterOrDigit(codePoint) && Character.UnicodeScript.of(codePoint)!=Character.UnicodeScript.HAN);
    }
    private static String text(Object value) { return value instanceof String s?s.trim():""; }
    private static String normalize(String value) {
        return value==null?"":Normalizer.normalize(value,Normalizer.Form.NFKC).strip()
            .replaceAll("\\s+"," ").toLowerCase(Locale.ROOT);
    }
}
