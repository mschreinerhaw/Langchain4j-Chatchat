package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import java.util.Set;

/** Deployment-owned rules, frozen once in the signed analysis grant. No prompt or user input. */
final class OpenCodeWritePolicy {
    private static final Set<String> FIELDS = Set.of("model","tenantId","userId","runId","taskId",
        "disableNativeWrite","enableChunkWrite","recommendedChunkTokens");

    static Map<String,Object> resolve(String file,ObjectMapper json,String model,String tenant,String user,String run,String task) {
        if(file==null || file.isBlank()) return Map.of();
        Path path=Path.of(file);
        if(!path.isAbsolute()) throw new IllegalArgumentException("Expected absolute write policy path");
        if(Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) return Map.of();
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw invalid();
        try(var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            byte[] bytes=in.readNBytes(65537);
            if(bytes.length>65536) throw invalid();
            JsonNode rules=json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
            if(rules==null || !rules.isArray()) throw invalid();
            var scope=Map.of("model",model,"tenantId",tenant,"userId",user,"runId",run,"taskId",task);
            for(var rule:rules){
                if(!rule.isObject() || !rule.path("model").isTextual() || rule.path("model").asText().isBlank()) throw invalid();
                rule.fieldNames().forEachRemaining(k->{if(!FIELDS.contains(k)) throw invalid();});
                if(scope.keySet().stream().anyMatch(k->rule.has(k)&&!rule.get(k).isTextual())) throw invalid();
                if(scope.entrySet().stream().anyMatch(e->rule.has(e.getKey())&&!e.getValue().equals(rule.get(e.getKey()).textValue())))continue;
                if(!rule.path("disableNativeWrite").isBoolean() || !rule.path("enableChunkWrite").isBoolean()) throw invalid();
                boolean disable=rule.get("disableNativeWrite").booleanValue(), chunk=rule.get("enableChunkWrite").booleanValue();
                var hint=rule.path("recommendedChunkTokens");
                if((disable&&!chunk)||!hint.isIntegralNumber()||!hint.canConvertToInt()||hint.intValue()<1||hint.intValue()>16384)throw invalid();
                return Map.of("disableNativeWrite",disable,"enableChunkWrite",chunk,"recommendedChunkTokens",hint.intValue());
            }
            return Map.of();
        }catch(IOException e){throw new IllegalStateException("Cannot read OpenCode write policy",e);}
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid OpenCode write policy");}
}
