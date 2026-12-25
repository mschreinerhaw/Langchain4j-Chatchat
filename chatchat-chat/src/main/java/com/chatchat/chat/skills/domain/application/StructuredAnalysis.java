package com.chatchat.chat.skills.domain.application;

import com.fasterxml.jackson.databind.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Opt-in Markdown companion. The Worker still compiles and verifies SQL against the authorized task inputs. */
public final class StructuredAnalysis {
    private StructuredAnalysis() {}
    private static final Pattern START=Pattern.compile("(?m)^```analysis\\.json\\h*\\R");
    private static final Pattern END=Pattern.compile("(?m)^```\\h*$");
    private static final ObjectMapper JSON=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    public static String extract(String markdown) {
        if(markdown==null) return null;
        var start=START.matcher(markdown);
        if(!start.find()) return null;
        int from=start.end();
        var end=END.matcher(markdown);
        check(end.find(from) && !start.find(),"provide one closed analysis.json block");
        String raw=markdown.substring(from,end.start()).strip();
        check(raw.getBytes(StandardCharsets.UTF_8).length<=49152,"limit is 48 KiB");
        JsonNode doc;
        try { doc=JSON.readTree(raw); }
        catch(java.io.IOException e) { throw new IllegalArgumentException("Invalid analysis.json syntax"); }
        var steps=doc.path("steps");
        check(doc.path("version").isIntegralNumber() && doc.path("version").asText().equals("1")
            && Set.of("free","guided","standard").contains(doc.path("mode").asText("guided"))
            && steps.isArray() && steps.size()>0 && steps.size()<=32,"expected v1 mode and 1\u201332 steps");
        Map<String,JsonNode> index=new LinkedHashMap<>();
        for(var step:steps){
            String key=id(step.path("id"));
            check(index.putIfAbsent(key,step)==null && text(step.path("sql")) && step.path("sql").asText().length()<=16384,
                key+" duplicate step or invalid SQL");
            for(String k:List.of("dependsOn","dimensions","metrics"))
                check(!step.has(k)||step.get(k).isArray(),key+" invalid "+k);
            check(!step.has("required")||step.get("required").isBoolean(),key+" required must be boolean");
            check(!step.has("check")||("empty".equals(step.get("check").asText()) && step.path("metrics").isEmpty()),key+" invalid check");
            Set<String> fields=new HashSet<>();
            for(var dim:step.path("dimensions")) fields.add(id(dim));
            for(var m:step.path("metrics")){
                var precision=m.path("precision");
                check(fields.add(id(m.path("field"))) && text(m.path("formula")) && text(m.path("label"))
                    && text(m.path("definition")) && m.path("unit").isTextual() && precision.isIntegralNumber()
                    && precision.canConvertToInt() && precision.intValue()>=0 && precision.intValue()<=10,key+" invalid metric");
            }
        }
        var done=new HashSet<String>();
        for(String key:index.keySet()) visit(key,index,done,new HashSet<>());
        if(doc.hasNonNull("report")){
            var sections=doc.path("report").path("sections");
            check(sections.isArray() && !sections.isEmpty(),"missing report sections");
            for(var s:sections){
                var source=index.get(s.path("step").asText());
                check(source!=null && !source.has("check"),"invalid report source");
            }
        }
        return raw;
    }

    private static void visit(String key,Map<String,JsonNode> index,Set<String> done,Set<String> path){
        if(done.contains(key)) return;
        check(index.containsKey(key) && path.add(key),"missing or cyclic dependency "+key);
        for(var dep:index.get(key).path("dependsOn")) visit(id(dep),index,done,path);
        path.remove(key);
        done.add(key);
    }
    private static boolean text(JsonNode n){return n.isTextual() && !n.asText().isBlank();}
    private static String id(JsonNode n){
        check(text(n) && n.asText().matches("[a-zA-Z][a-zA-Z0-9_]{0,47}"),"invalid identifier");
        return n.asText();
    }
    private static void check(boolean ok,String error){
        if(!ok) throw new IllegalArgumentException("analysis.json: "+error);
    }
}
