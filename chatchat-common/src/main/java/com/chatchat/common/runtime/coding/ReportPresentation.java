package com.chatchat.common.runtime.coding;

import java.util.*;

/** Presentation only. No data, tools, model identity or executable rendering configuration. */
public final class ReportPresentation {
    private ReportPresentation() { }

    public static final Map<String,Object> NARRATIVE_SCHEMA = Map.of("type","object",
        "properties",Map.of("reportMarkdown",Map.of("type","string")),
        "required",List.of("reportMarkdown"),"additionalProperties",true);
    public enum OutputMode { MARKDOWN_PNG, HTML_PNG, HTML_JS }

    public static OutputMode outputMode(Map<String,?> attributes) {
        return OutputMode.valueOf((String) read(attributes).get("chartOutputMode"));
    }

    public static boolean composable(Map<String,?> attributes) {
        return attributes != null && attributes.get("reportPresentation") instanceof Map<?,?> presentation
            && "composable".equals(presentation.get("renderer")) && outputMode(attributes)==OutputMode.HTML_JS;
    }
    /** Resolve once at visual task creation. Frozen legacy contracts retain their original defaults. */
    public static Map<String,Object> forVisual(Map<String,?> attributes) {
        var validated=read(attributes);
        if(attributes!=null && attributes.get("reportPresentation") instanceof Map<?,?> map
                && map.containsKey("chartOutputMode")) return validated;
        var result=new LinkedHashMap<>(validated);
        result.put("chartOutputMode",OutputMode.HTML_JS.name());
        return Collections.unmodifiableMap(result);
    }

    public static Map<String,Object> read(Map<String,?> attributes) {
        Object raw=attributes==null?null:attributes.get("reportPresentation");
        if(raw==null)return defaults();
        if(!(raw instanceof Map<?,?> map))throw new IllegalArgumentException("reportPresentation must be an object");
        if(!Set.of("strategy","template","density","autoCharts","autoImages","styleProfile","scenario","renderer","chartOutputMode").containsAll(map.keySet()))
            throw new IllegalArgumentException("Unknown report presentation option");
        var result=new LinkedHashMap<String,Object>(defaults());
        map.forEach((key,value)->result.put((String)key,value));
        Object explicitMode=map.get("chartOutputMode");
        if(!map.containsKey("chartOutputMode") && "composable".equals(map.get("renderer")))
            result.put("chartOutputMode",OutputMode.HTML_JS.name());
        choice(result,"chartOutputMode",Set.of("MARKDOWN_PNG","HTML_PNG","HTML_JS"));

        choice(result,"strategy",Set.of("auto","template","concise"));
        choice(result,"template",Set.of("briefing","evidence-first"));
        choice(result,"density",Set.of("comfortable","compact"));
        if(result.containsKey("renderer"))choice(result,"renderer",Set.of("composable"));
        if(explicitMode!=null && !"HTML_JS".equals(explicitMode))result.remove("renderer");
        for(String key:List.of("styleProfile","scenario"))if(result.containsKey(key)&&(!(result.get(key) instanceof String profile)
            ||!profile.matches("[a-z][a-z0-9-]{0,63}")))throw new IllegalArgumentException("Invalid report "+key);
        for(String key:List.of("autoCharts","autoImages"))if(!(result.get(key) instanceof Boolean))
            throw new IllegalArgumentException(key+" must be boolean");
        return Collections.unmodifiableMap(result);
    }
    private static void choice(Map<String,Object> value,String key,Set<String> choices){
        if(!(value.get(key) instanceof String choice)||!choices.contains(choice))throw new IllegalArgumentException("Invalid report "+key);
    }
    public static Map<String,Object> defaults(){return Map.of("strategy","auto","template","briefing",
        "density","comfortable","autoCharts",true,"autoImages",true,"chartOutputMode",OutputMode.MARKDOWN_PNG.name());}
    public static String instruction(Map<String,?> attributes) {
        return """

            Report presentation protocol (additive to python_visual_report.v1):
            Persist presentation=%s in visualReport. Give each section a unique safe id.
            styleProfile identifies the visualization scenario and its display conventions, not a business calculation or authorization. The selected scenario/profile is an output requirement. Resolve a named profile from the matching authorized visualization Skill instructions and references before assigning semantic colors; never guess its definition. If unavailable, use neutral colors and disclose the unresolved convention; keep explicit user instructions and the actual market/data semantics visible. Never recolor archived images or change measured values merely to fit a style.
            In the SAME report/program, author layout:{schemaVersion:'report_layout.v1',blocks:[{id,type,ref?,span?,emphasis?}]}.
            Allowed block types ONLY: summary, metric, section, chart, table, limitations, sources.
            metric/section/chart/table ref MUST name an existing element id in the matching array. Sections MUST have explicit safe IDs; a section title is display text, never its reference. Never put inline data, HTML, JavaScript, CSS, component names or external URLs in layout.
            span is full or half; emphasis normal or important. IDs are [A-Za-z0-9_-], maximum 64 characters. Include each content reference once; never invent an element to fill a slot.
            auto: choose chapter order and component count from the evidence; prefer important conclusions and anomalies first, with their supporting evidence nearby. No fixed four-metric dashboard and no mandatory chapter outline.
            Avoid repeating metric values across summary and every section; use narrative to explain meaning, scope and consequences rather than restating cards and table cells.
            template: follow the selected briefing (conclusion first) or evidence-first arrangement, using only sections and components actually supported. concise: compact narrative with necessary evidence, risks and sources retained.
            Prefer trend plots for actual time series, comparison plots for multiple objects, share/distribution plots only when a genuine whole/denominator exists, and tables for large details. With insufficient data use explanatory text, not invented charts.
            Honor autoCharts=false by omitting optional data plots; autoImages=false omits illustrations. Do not suppress necessary tables, sources or limitations. Illustrations, if useful, must be actual authorized archived PNG/SVG artifacts, marked role='illustration'; never retrieve arbitrary remote images or invent quantitative evidence.
            Every metric/chart/table in a new layout MUST carry dataRefs:[exact authorized dataset references] so values and visuals can be traced. Metric value remains the exact raw decimal string, not a rounded display replacement. Charts may declare chartType (line,bar,pie,scatter,histogram,box) describing the actual plot artifact.
            Layout does not authorize new queries or another analysis pass. Reuse computed objects and immutable results. Do not rerun data acquisition or Python just to rearrange blocks. If optional layout is malformed, preserve the complete Markdown, numbers and artifacts for compatible rendering.
            """.formatted(json(read(attributes)));
    }
    private static String json(Map<String,Object> value){
        return "{\"strategy\":\""+value.get("strategy")+"\",\"template\":\""+value.get("template")
            +"\",\"density\":\""+value.get("density")+"\",\"autoCharts\":"+value.get("autoCharts")
            +",\"autoImages\":"+value.get("autoImages")
            +(value.containsKey("scenario")?",\"scenario\":\""+value.get("scenario")+"\"":"")
            +(value.containsKey("styleProfile")?",\"styleProfile\":\""+value.get("styleProfile")+"\"":"")+"}";
    }
}
