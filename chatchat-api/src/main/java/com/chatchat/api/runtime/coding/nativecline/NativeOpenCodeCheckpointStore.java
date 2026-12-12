package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.AssetBlobStore;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Optional;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Machine-only checkpoint objects. The evidence record publishes the complete generation. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name={"enabled","private-open-code-checkpoints"},havingValue="true")
final class NativeOpenCodeCheckpointStore {
    static final String TYPE="NATIVE_OPENCODE_RECOVERY_CHECKPOINT";
    private static final int CHUNK_BYTES=1024*1024;
    private static final long MAX_BYTES=256L*CHUNK_BYTES;
    private static final int MAX_ENTRIES=20_000;

    private final AssetBlobStore silo;
    private final NativeS3Evidence evidence;

    NativeOpenCodeCheckpointStore(AssetBlobStore silo,NativeS3Evidence evidence){
        this.silo=silo;
        this.evidence=evidence;
    }

    String archive(CodingTaskContract contract,NativeS3NodeClient node,String grant,String session,String stopRef){
        var stop=evidence.payload(contract,stopRef).orElseThrow();
        if(!Boolean.TRUE.equals(stop.get("workerStopped"))||!session.equals(stop.get("sessionId"))
                ||!contract.taskId().equals(stop.get("taskId")))
            throw new SecurityException("OpenCode checkpoint requires the task stop proof");
        var ref=evidence.reference(contract,TYPE,session);
        if(evidence.exists(contract,ref))return ref;

        var checkpoint=node.recoveryCheckpoint(grant,session);
        String nativeSession=checkpoint.path("nativeSessionId").asText();
        String worker=checkpoint.path("workerId").asText();
        String container=checkpoint.path("containerId").asText();
        if(!session.equals(checkpoint.path("sessionId").asText())||!container.equals(stop.get("containerId"))
                ||!worker.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                ||!nativeSession.matches("ses_[A-Za-z0-9_-]{1,128}"))
            throw new SecurityException("OpenCode checkpoint provenance differs");
        var directories=checkpoint.path("directories");
        var files=checkpoint.path("files");
        if(!files.isArray()||!directories.isArray()||files.size()+directories.size()>MAX_ENTRIES)
            throw new IllegalStateException("Invalid OpenCode workspace inventory");
        var paths=new HashSet<String>();
        var workspaceDirectories=new ArrayList<String>();
        for(var directory:directories){
            String path=path(directory);
            if(!paths.add(path))throw new IllegalStateException("Duplicate OpenCode checkpoint path");
            workspaceDirectories.add(path);
        }
        var sqlite=entry(checkpoint,"",false);
        long remaining=MAX_BYTES-sqlite.size();
        if(sqlite.size()==0)throw new IllegalStateException("Empty OpenCode checkpoint database");
        var entries=new ArrayList<Entry>();
        for(var file:files){
            String path=path(file.path("path"));
            if(!paths.add(path)||!file.path("executable").isBoolean())
                throw new IllegalStateException("Invalid OpenCode checkpoint workspace entry");
            var entry=entry(file,path,file.path("executable").booleanValue());
            remaining-=entry.size();
            if(remaining<0)throw new IllegalStateException("OpenCode checkpoint exceeds its size budget");
            entries.add(entry);
        }

        String generation=evidence.hash(checkpoint);
        String scopeKey=UserAssetService.hash(ref.getBytes(StandardCharsets.UTF_8));
        String prefix="native-checkpoints/"+scopeKey+"/"+generation;
        var database=persist(node,grant,session,sqlite.sha256(),prefix,-1,sqlite);
        var workspaceFiles=new ArrayList<PersistedEntry>();
        for(int index=0;index<entries.size();index++)
            workspaceFiles.add(persist(node,grant,session,sqlite.sha256(),prefix,index,entries.get(index)));
        var manifest=new LinkedHashMap<String,Object>(Map.of(
                "schemaVersion",1,"generation",generation,"taskId",contract.taskId(),"sessionId",session,
                "nativeSessionId",nativeSession,"workerId",worker,"containerId",container,
                "database",database,"directories",List.copyOf(workspaceDirectories),"files",List.copyOf(workspaceFiles)));
        if(checkpoint.has("portable")){
            var portable=checkpoint.path("portable");
            if(!portable.isObject()||!contract.scope().tenantId().equals(portable.path("tenantId").asText())
                    ||!contract.scope().userId().equals(portable.path("userId").asText())
                    ||!contract.scope().runId().equals(portable.path("runId").asText())
                    ||!portable.path("hostSessionId").asText().matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    ||!portable.path("inputSha256").asText().matches("[a-f0-9]{64}")
                    ||!portable.path("modelRouteSha256").asText().matches("[a-f0-9]{64}"))
                throw new SecurityException("Portable OpenCode checkpoint owner or fence binding differs");
            manifest.put("portable",portable.deepCopy());
        }
        return evidence.register(contract,TYPE,session,manifest,List.of(stopRef,contract.inputSnapshotRef()));
    }

    Optional<RestorePlan> restorePlan(CodingTaskContract prior,String session) {
        return evidence.payload(prior,evidence.reference(prior,TYPE,session)).map(payload->{
            if(!prior.taskId().equals(payload.get("taskId"))||!session.equals(payload.get("sessionId"))
                    ||!Integer.valueOf(1).equals(payload.get("schemaVersion")))
                throw new SecurityException("Silo checkpoint continuation binding differs");
            byte[] manifest=evidence.bytes(payload);
            return new RestorePlan(UserAssetService.hash(manifest), Base64.getEncoder().encodeToString(manifest),payload);
        });
    }

    Map<String,Object> restoreCapabilities(RestorePlan plan) {
        var urls=new ArrayList<String>();
        appendCapabilities(urls,plan.payload().get("database"));
        if(!(plan.payload().get("files") instanceof List<?> files))
            throw new IllegalStateException("Silo checkpoint files unavailable");
        for(var file:files)appendCapabilities(urls,file);
        return Map.of("manifest",plan.manifest(),"urls",urls);
    }

    private void appendCapabilities(List<String> urls,Object value) {
        if(!(value instanceof Map<?,?> entry)||!(entry.get("chunks") instanceof List<?> chunks))
            throw new IllegalStateException("Silo checkpoint immutable objects unavailable");
        for(var item:chunks){
            if(!(item instanceof Map<?,?> chunk)||!(chunk.get("key") instanceof String key)
                    ||!key.matches("native-checkpoints/[a-f0-9]{64}/[a-f0-9]{64}/(?:sqlite|file-[0-9]+)/[0-9]+")
                    ||!(chunk.get("version") instanceof String version)||version.isBlank()||"null".equals(version))
                throw new SecurityException("Invalid Silo checkpoint object identity");
            urls.add(silo.presignRead(key,version,300));
        }
    }

    record RestorePlan(String sha256,String manifest,Map<String,Object> payload){
        boolean portable(){return payload.get("portable") instanceof Map<?,?>;}
    }

    private PersistedEntry persist(NativeS3NodeClient node,String grant,String session,String databaseHash,
            String prefix,int index,Entry entry){
        MessageDigest digest;
        try{digest=MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        var chunks=new ArrayList<Chunk>();
        for(long offset=0;offset<entry.size();offset+=CHUNK_BYTES){
            int length=(int)Math.min(CHUNK_BYTES,entry.size()-offset);
            byte[] bytes=node.recoveryCheckpointChunk(grant,session,databaseHash,index,offset,length);
            String key=prefix+"/"+(index<0?"sqlite":"file-"+index)+"/"+offset;
            String sha=UserAssetService.hash(bytes);
            var saved=silo.put(key,bytes,"application/octet-stream",sha);
            if(saved.versionId()==null||saved.versionId().isBlank())
                throw new IllegalStateException("Silo checkpoint has no immutable object version");
            byte[] verified=silo.get(key,saved.versionId(),length);
            if(verified.length!=length||!sha.equals(UserAssetService.hash(verified)))
                throw new IllegalStateException("Silo checkpoint object integrity differs");
            digest.update(verified);
            chunks.add(new Chunk(key,saved.versionId(),length,sha));
        }
        if(!entry.sha256().equals(HexFormat.of().formatHex(digest.digest())))
            throw new IllegalStateException("Checkpoint file integrity differs");
        return new PersistedEntry(entry,List.copyOf(chunks));
    }

    private static Entry entry(JsonNode node,String path,boolean executable){
        var size=node.path("size");
        String sha=node.path("sha256").asText();
        if(!size.isIntegralNumber()||!size.canConvertToLong()||size.longValue()<0||size.longValue()>MAX_BYTES
                ||!sha.matches("[a-f0-9]{64}"))throw new IllegalStateException("Invalid OpenCode checkpoint file");
        return new Entry(path,size.longValue(),sha,executable);
    }

    private static String path(JsonNode value){
        String path=value.asText();
        if(!value.isTextual()||path.length()>1024||path.indexOf('\\')>=0||path.chars().anyMatch(c->c<32)
                ||path.equals("input")||path.startsWith("input/"))
            throw new IllegalStateException("Invalid OpenCode checkpoint path");
        for(String segment:path.split("/",-1))
            if(segment.isEmpty()||segment.equals(".")||segment.equals(".."))
                throw new IllegalStateException("Invalid OpenCode checkpoint path");
        return path;
    }

    record Entry(String path,long size,String sha256,boolean executable){}
    record Chunk(String key,String version,long size,String sha256){}
    record PersistedEntry(Entry entry,List<Chunk> chunks){}
}
