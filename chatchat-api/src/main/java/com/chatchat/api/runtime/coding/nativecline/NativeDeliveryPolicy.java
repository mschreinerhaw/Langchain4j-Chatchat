package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.runtime.coding.CodingRuntimeContext;
import com.chatchat.common.runtime.coding.VisualReportMode;
import com.chatchat.common.runtime.coding.ReportPresentation;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Compiles the task's deliverables into the signed Native host discovery rules. */
final class NativeDeliveryPolicy {
    private NativeDeliveryPolicy() {}

    static List<Map<String,Object>> freeze(List<String> types, Map<String,Object> context) {
        return freeze(types,context,false);
    }

    static List<Map<String,Object>> freeze(List<String> types, Map<String,Object> context, boolean openCode) {
        return freeze(types,context,openCode,Map.of());
    }

    static List<Map<String,Object>> freeze(List<String> types, Map<String,Object> context, boolean openCode,
                                           Map<String,Object> schema) {
        // Only the built-in narrative contract permits multiple JSON candidates.
        // Business programs and downstream consumers retain their exact cardinality.
        boolean narrative=openCode && types.equals(List.of("RESULT"))
            && !context.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
            && !context.containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
            && !context.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)
            && schema.equals(ReportPresentation.NARRATIVE_SCHEMA);
        boolean visual=VisualReportMode.active(context);
        var mode=ReportPresentation.outputMode(context);
        if (openCode && types.equals(List.of("REPORT"))
                && !context.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)) {
            return List.of(Map.of("directory", "output", "type", "REPORT", "formats", List.of("md", "html", "pdf", "docx"),
                "minCount", 1, "maxCount", 1000, "htmlCompanions", Map.of(
                    "CHART", List.of("png", "svg", "jpg", "jpeg", "webp", "gif"),
                    "AUXILIARY", List.of("json", "jsonl", "csv", "tsv", "txt", "xlsx", "parquet", "css", "js", "woff", "woff2"))));
        }
        var rules=new ArrayList<Map<String,Object>>();
        if(new HashSet<>(types).size()!=types.size())
            throw new IllegalArgumentException("Duplicate Native delivery artifact type");
        for(String type:types){
            boolean visualReport=visual&&"REPORT".equals(type);
            List<String> formats=switch(type){
                case "REPORT" -> visualReport || openCode ? List.of("md","html") : List.of("md");
                case "RESULT" -> List.of("json");
                case "CHART" -> List.of("png","svg","json");
                case "SOURCE" -> List.of("py","sql","js","ts","java","r","sh");
                case "TEST" -> List.of("py","js","ts","java","json","txt");
                case "AUXILIARY" -> List.of("json","csv","txt","md","css","js","png","svg");
                default -> throw new IllegalArgumentException("Unsupported Native delivery artifact type");
            };
            var companions=visualReport && mode!=ReportPresentation.OutputMode.HTML_JS
                ? Map.of("CHART",List.of("png")) : visualReport?Map.of(
                "CHART",List.of("png","svg"),
                "AUXILIARY",List.of("css","js","json","csv","txt","jpg","jpeg","webp","gif","woff","woff2"))
                :Map.<String,List<String>>of();
            rules.add(Map.of("directory","output/"+type.toLowerCase(Locale.ROOT),"type",type,"formats",formats,
                "minCount",1,"maxCount",!narrative && List.of("REPORT","RESULT").contains(type)?1:1000,"htmlCompanions",companions));
        }
        return List.copyOf(rules);
    }

    static boolean outputByExtension(Map<String,Object> context) {
        return context.get(CodingRuntimeContext.DELIVERY_RULES) instanceof List<?> rules
            && rules.size()==1 && rules.get(0) instanceof Map<?,?> rule && "output".equals(rule.get("directory"));
    }
    static boolean accepts(JsonNode rules,JsonNode artifacts) {
        if(!rules.isArray()||rules.isEmpty()||!artifacts.isArray()||artifacts.isEmpty()||artifacts.size()>1000)return false;
        var claimed=new HashSet<String>();
        for(var rule:rules){
            String directory=rule.path("directory").asText()+"/";
            boolean byExtension="output/".equals(directory) && rules.size()==1;
            int primary=0;
            boolean htmlEntry=false,markdownEntry=false,companion=false,nonPngCompanion=false;
            for(var artifact:artifacts){
                String path=artifact.path("path").asText();
                if(!path.startsWith(directory))continue;
                String type=artifact.path("type").asText();
                int dot=path.lastIndexOf('.');
                if (dot<=path.lastIndexOf('/')) return false;
                String extension=path.substring(dot+1).toLowerCase(Locale.ROOT);
                if(type.equals(rule.path("type").asText())&&contains(rule.path("formats"),extension)){
                    primary++;
                    htmlEntry|="html".equals(extension);
                    markdownEntry|="md".equals(extension);
                }else if("REPORT".equals(rule.path("type").asText())&&"AUXILIARY".equals(type)
                        && (contains(rule.path("formats"),extension)
                         || contains(rule.path("htmlCompanions").path("CHART"),extension)
                         || contains(rule.path("htmlCompanions").path("AUXILIARY"),extension))){
                    // Original, non-primary report files stay available for download.
                }else if(contains(rule.path("htmlCompanions").path(type),extension)){
                    companion=true;
                    nonPngCompanion|=!"CHART".equals(type)||!"png".equals(extension);
                }else return false;
                if(!claimed.add(path))return false;
            }
            if(byExtension){
                if(claimed.size()<rule.path("minCount").asInt()||claimed.size()>rule.path("maxCount").asInt())return false;
            }else if(primary<rule.path("minCount").asInt()||primary>rule.path("maxCount").asInt()
                    ||companion&&!htmlEntry&&(!markdownEntry||nonPngCompanion))return false;
        }
        return claimed.size()==artifacts.size();
    }

    private static boolean contains(JsonNode values,String value) {
        for(var item:values)if(value.equals(item.asText()))return true;
        return false;
    }
}
