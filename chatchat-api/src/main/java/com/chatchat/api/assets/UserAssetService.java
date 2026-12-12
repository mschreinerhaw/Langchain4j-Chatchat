package com.chatchat.api.assets;

import com.chatchat.common.kernel.KernelDataScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** SQL owns identity, quotas and lifecycle. Object keys and versions never come from a request. */
@Service
@ConditionalOnProperty(prefix="chatchat.assets", name="enabled", havingValue="true")
public class UserAssetService {
    private static final com.fasterxml.jackson.databind.ObjectReader JSONL_READER =
        new com.fasterxml.jackson.databind.ObjectMapper().readerFor(Object.class)
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.runtime.coding.knowledge.KnowledgeDisclosureGuard> knowledgeGuards;
    public enum Kind { DOCUMENT, DATASET, CODE, LOG, ARTIFACT, CONTEXT }
    public record Owner(String tenant, String user) {
        public Owner {
            if (tenant == null || tenant.isBlank() || tenant.length()>128 || user == null || user.isBlank() || user.length()>128)
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authenticated asset owner required");
        }
        String id() { return hash((tenant+"\0"+user).getBytes(StandardCharsets.UTF_8)); }
        public static Owner of(KernelDataScope scope) { return new Owner(scope.tenantId(),scope.userId()); }
    }
    public record File(String id, String kind, String fileName, String contentType, String sha256, long size,
                       String state, String taskId, String runId, String sourceRef, long createdAt) {
        public boolean hasHtmlContent() {
            return fileName.matches("(?is).*\\.(html?|xhtml)$") || contentType != null
                && contentType.split(";", 2)[0].strip().matches("(?i)text/html|application/xhtml\\+xml");
        }
        public boolean commandLog() {
            return "LOG".equals(kind)&&fileName.matches("command-[A-Za-z0-9_-]+-(?:stdout|stderr)\\.txt");
        }
        public boolean sealedNativeArtifact() {
            return sourceRef!=null&&sourceRef.startsWith("coding-node:");
        }
        public boolean archivedNativeOriginal() {
            return sealedNativeArtifact() || incrementalNativeArtifact() && "ARTIFACT".equals(kind);
        }
        public boolean incrementalNativeArtifact() {
            return "AVAILABLE".equals(state)&&taskId!=null&&runId!=null
                && sourceRef!=null&&sourceRef.startsWith("coding-node-partial:");
        }
        public boolean privateNativeJournal() {
            return "LOG".equals(kind)&&fileName.matches("native-(?:core|provider)-(?:events|receipt)\\.json");
        }
    }
    public record Space(long quotaBytes, long usedBytes) { }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate createTx;
    private final AssetBlobStore blobs;
    private final AssetStorageProperties policy;
    public UserAssetService(JdbcTemplate jdbc, PlatformTransactionManager manager, AssetBlobStore blobs, AssetStorageProperties policy) {
        this.jdbc=jdbc; this.tx=new TransactionTemplate(manager); this.blobs=blobs; this.policy=policy;
        this.createTx=new TransactionTemplate(manager);
        createTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if(policy.getMaxFileBytes()<1 || policy.getMaxFileBytes()>256L*1024*1024 || policy.getUserQuotaBytes()<policy.getMaxFileBytes())
            throw new IllegalArgumentException("Invalid asset limits");
    }
    private void ensure(Owner owner) {
        if (!jdbc.queryForList("select id from runtime_user_workspace where id=?",owner.id()).isEmpty()) return;
        try { createTx.executeWithoutResult(s -> jdbc.update("insert into runtime_user_workspace(id,tenant_id,user_id,quota_bytes,used_bytes,created_at) values(?,?,?,?,?,?)",
            owner.id(),owner.tenant(),owner.user(),policy.getUserQuotaBytes(),0,System.currentTimeMillis())); }
        catch(DuplicateKeyException concurrent) { /* The concurrent owner's creation won. */ }
    }
    public Space space(Owner owner) {
        ensure(owner);
        return jdbc.queryForObject("select quota_bytes,used_bytes from runtime_user_workspace where id=?",
            (rs,n)->new Space(rs.getLong(1),rs.getLong(2)),owner.id());
    }
    public List<File> list(Owner owner, Kind kind, String task, int limit) {
        return listPage(owner,kind,task,limit,0);
    }
    public List<File> findNativeHtmlEntries(Owner owner, String runId) {
        return jdbc.query("""
            select * from runtime_workspace_file
            where workspace_id=? and run_id=? and state='AVAILABLE' and kind='ARTIFACT'
              and source_ref like 'coding-node:%' and lower(file_name) like '%.html'
            order by id limit 2
            """, UserAssetService::file, owner.id(), runId);
    }
    static String userManagedSql(String prefix){
        return prefix+"kind='DOCUMENT' and "+prefix+"task_id='' and "+prefix+"run_id='' and ("+prefix+"source_ref='upload' or "+prefix+"source_ref like 'upload:%')";
    }
    public static boolean isUserManaged(File file){
        return "DOCUMENT".equals(file.kind()) && "".equals(file.taskId()) && "".equals(file.runId())
            && ("upload".equals(file.sourceRef()) || file.sourceRef()!=null && file.sourceRef().startsWith("upload:"));
    }
    public List<File> listPage(Owner owner, Kind kind, String task, int limit,int offset) {
        return listPage(owner,kind,task,limit,offset,false);
    }
    public List<File> listPage(Owner owner, Kind kind, String task, int limit,int offset,boolean personalOnly) {
        ensure(owner);
        return jdbc.query("select * from runtime_workspace_file where workspace_id=? and state<>'DELETED' "
            +"and (?='' or kind=?) and (?='' or task_id=?) "+(personalOnly?"and "+userManagedSql("")+" ":"")+"order by created_at desc,id limit ? offset ?",
            UserAssetService::file, owner.id(),kind==null?"":kind.name(),kind==null?"":kind.name(),
            task==null?"":task,task==null?"":task,Math.max(1,Math.min(limit,100)),Math.max(0,offset));
    }
    public File upload(Owner owner, String name, byte[] data) {
        String type=documentType(name,data);
        ensure(owner);
        long deleted=jdbc.queryForObject("select count(*) from runtime_workspace_file where workspace_id=? and kind='DOCUMENT' and task_id='' and file_name=? and sha256=? and state='DELETED'",
            Long.class,owner.id(),name,hash(data));
        return store(owner,Kind.DOCUMENT,"","",deleted==0?"upload":"upload:"+deleted,name,type,data);
    }
    public File store(Owner owner, Kind kind, String task, String run, String source, String name, String type, byte[] data) {
        return store(owner,kind,task,run,source,name,type,data,null);
    }
    /** Trusted task snapshot publication with the same quota/STAGED transaction
     * and immutable version checks as ordinary asset upload. */
    File storeTaskInput(Owner owner,String task,String run,String source,File original,String objectKey){
        String prefix="tenants/"+hash(owner.tenant().getBytes(StandardCharsets.UTF_8))+"/users/"+owner.id()+"/tasks/coding-node/";
        if(objectKey==null||!objectKey.startsWith(prefix)||!objectKey.contains("/input/")||!source.startsWith("coding-node-input:"))
            throw new SecurityException("Task input object scope required");
        String mountedId = immutableAssetId(owner, Kind.DATASET, task, run, source, original.fileName(), original.sha256());
        var existing = rows(owner, mountedId);
        if (!existing.isEmpty() && "AVAILABLE".equals(existing.get(0).get("state"))) {
            if (!objectKey.equals(existing.get(0).get("object_key")))
                throw new SecurityException("Existing task input has a different object binding");
            return get(owner, mountedId);
        }
        if(!Kind.DATASET.name().equals(original.kind()))
            return store(owner,Kind.DATASET,task,run,source,original.fileName(),original.contentType(),read(owner,original.id()),objectKey);

        var row=requireRow(owner,original.id());
        if(!"AVAILABLE".equals(row.get("state")))throw new ResponseStatusException(HttpStatus.CONFLICT,"Asset is not available");
        try{
            var snapshot=java.nio.file.Files.createTempFile("native-task-input-", ".jsonl");
            try{
                try(var output=java.nio.file.Files.newOutputStream(snapshot)){
                    blobs.copy((String)row.get("object_key"),(String)row.get("object_version"),original.size(),output);
                }
                return storeFile(owner,task,run,source,original.fileName(),original.contentType(),snapshot,
                    original.size(),original.sha256(),objectKey);
            }finally{java.nio.file.Files.deleteIfExists(snapshot);}
        }catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
    }
    private File store(Owner owner, Kind kind, String task, String run, String source, String name, String type, byte[] data,String taskInputKey) {
        Objects.requireNonNull(data);
        String digest=hash(data);
        return storeImmutable(owner,kind,task,run,source,name,type,data.length,digest,taskInputKey,
            (key,contentType)->blobs.put(key,data,contentType,digest),
            (key,version)->verify(blobs.get(key,version,data.length),digest,data.length));
    }

    /** Publish a private paged snapshot using the existing quota and immutable-version transaction. */
    public File storeSnapshot(Owner owner,String task,String run,String source,String name,
                              java.nio.file.Path snapshot,long size,String digest){
        if(size<0||digest==null||!digest.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Snapshot length and digest required");
        return storeFile(owner,task,run,source,name,"application/json",snapshot,size,digest,null);
    }

    private File storeFile(Owner owner,String task,String run,String source,String name,String type,
                           java.nio.file.Path snapshot,long size,String digest,String taskInputKey){
        return storeImmutable(owner,Kind.DATASET,task,run,source,name,type,size,digest,taskInputKey,
            (key,contentType)->{
                try{return blobs.putFile(key,snapshot,size,contentType,digest);}
                catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
            },(key,version)->{
                var sha=sha256Digest();
                try(var stream=new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),sha)){
                    blobs.copy(key,version,size,stream);
                }catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
                if(!digest.equals(java.util.HexFormat.of().formatHex(sha.digest())))
                    throw new IllegalStateException("Asset snapshot digest differs");
            });
    }

    private static java.security.MessageDigest sha256Digest(){
        try{return java.security.MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException failure){throw new IllegalStateException(failure);}
    }

    private static String immutableAssetId(Owner owner, Kind kind, String task, String run, String source,
                                           String name, String digest) {
        return hash((owner.id()+"\0"+kind+"\0"+task+"\0"+run+"\0"+source+"\0"+name+"\0"+digest).getBytes(StandardCharsets.UTF_8));
    }

    private File storeImmutable(Owner owner, Kind kind, String task, String run, String source, String name, String type,
        long size,String digest,String taskInputKey,
        java.util.function.BiFunction<String,String,AssetBlobStore.Stored> publication,
        java.util.function.BiConsumer<String,String> verifier){
        Objects.requireNonNull(kind);
        if (size>policy.getMaxFileBytes()) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Asset exceeds file limit");
        name=name(name); task=bounded(task,256); run=bounded(run,256); source=bounded(source,1024);
        if(type==null || !type.matches("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")) type="application/octet-stream";
        ensure(owner);
        String id=immutableAssetId(owner,kind,task,run,source,name,digest);
        String key=taskInputKey!=null?taskInputKey:"tenants/"+hash(owner.tenant().getBytes(StandardCharsets.UTF_8))+"/users/"+owner.id()+"/"
            +switch(kind){case DOCUMENT->"documents";case DATASET->"datasets";case CONTEXT->"context";case ARTIFACT->"artifacts";default->"tasks";}
            +"/"+id+"/"+digest;
        final String fileName=name, contentType=type,taskId=task,runId=run,sourceRef=source;
        // A reserved STAGED row survives network failure. Repeating the same binding resumes it without recharging quota.
        tx.executeWithoutResult(s->{
            Space space=lockSpace(owner);
            var rows=rows(owner,id);
            if(!rows.isEmpty()) {
                if("DELETED".equals(rows.get(0).get("state"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"Deleted asset identity cannot be reused");
                return;
            }
            if(space.usedBytes()>space.quotaBytes()-size) throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE,"User asset quota exceeded");
            jdbc.update("insert into runtime_workspace_file(id,workspace_id,kind,file_name,content_type,object_key,sha256,size_bytes,state,task_id,run_id,source_ref,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,owner.id(),kind.name(),fileName,contentType,key,digest,size,"STAGED",taskId,runId,sourceRef,System.currentTimeMillis());
            jdbc.update("update runtime_user_workspace set used_bytes=used_bytes+? where id=?",size,owner.id());
        });
        return tx.execute(s->{
            lockSpace(owner); var row=requireRow(owner,id);
            if("AVAILABLE".equals(row.get("state"))) return get(owner,id);
            if(!"STAGED".equals(row.get("state"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"Asset publication is not active");
            var stored=publication.apply(key,contentType);
            // Verify a read of the exact immutable version before making it visible to tasks.
            verifier.accept(key,stored.versionId());
            jdbc.update("update runtime_workspace_file set object_version=?,state='AVAILABLE' where id=?",stored.versionId(),id);
            if(kind==Kind.DOCUMENT || kind==Kind.CONTEXT && "user-analysis-result".equals(sourceRef))
                jdbc.update("insert into runtime_asset_knowledge_job(file_id,state,next_attempt_at,updated_at) values(?,'PENDING',0,?)",id,System.currentTimeMillis());
            return get(owner,id);
        });
    }
    public File get(Owner owner,String id) {
        var rows=jdbc.query("select * from runtime_workspace_file where workspace_id=? and id=? and state<>'DELETED'",UserAssetService::file,owner.id(),id);
        if(rows.isEmpty()) throw missing(); return rows.get(0);
    }
    /** Called only after task/run authorization. Never expose object keys in public asset responses. */
    String taskInputCapability(KernelDataScope scope,String task,String id,int seconds){
        Owner owner=Owner.of(scope);File file=get(owner,id);
        if(!Objects.equals(task,file.taskId())||!Objects.equals(scope.runId(),file.runId())||!"AVAILABLE".equals(file.state()))
            throw new SecurityException("Input outside authorized task snapshot");
        var row=requireRow(owner,id);
        return blobs.presignRead((String)row.get("object_key"),(String)row.get("object_version"),seconds);
    }
    String taskInputVersion(KernelDataScope scope,String task,String id){
        var file=get(Owner.of(scope),id);if(!Objects.equals(task,file.taskId())||!Objects.equals(scope.runId(),file.runId()))throw new SecurityException("Input outside task");
        return (String)requireRow(Owner.of(scope),id).get("object_version");
    }
    /** The caller must hold the durable task fence through this registration transaction. */
    File registerTaskObject(Owner owner,Kind kind,String task,String run,String source,String fileName,String type,
                            String objectKey,String version,long size,String digest){
        if(!Set.of(Kind.CODE,Kind.ARTIFACT,Kind.LOG).contains(kind)||task==null||task.isBlank()||run==null||run.isBlank()
                ||size<0||size>policy.getMaxFileBytes()||digest==null||!digest.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid task delivery");
        name(fileName);bounded(task,256);bounded(run,256);bounded(source,1024);ensure(owner);
        String id=hash((owner.id()+"\0"+kind+"\0"+task+"\0"+run+"\0"+source+"\0"+fileName+"\0"+digest).getBytes(StandardCharsets.UTF_8));
        return tx.execute(s->{
            Space space=lockSpace(owner);var found=rows(owner,id);
            if(!found.isEmpty()){
                if(!"AVAILABLE".equals(found.get(0).get("state")))throw new IllegalStateException("Delivery identity unavailable");
                return get(owner,id);
            }
            if(space.usedBytes()>space.quotaBytes()-size)throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE,"User asset quota exceeded");
            jdbc.update("insert into runtime_workspace_file(id,workspace_id,kind,file_name,content_type,object_key,object_version,sha256,size_bytes,state,task_id,run_id,source_ref,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,owner.id(),kind.name(),fileName,type,objectKey,version,digest,size,"AVAILABLE",task,run,source,System.currentTimeMillis());
            jdbc.update("update runtime_user_workspace set used_bytes=used_bytes+? where id=?",size,owner.id());return get(owner,id);
        });
    }
    public record VersionedRead(byte[] data, String objectVersion) {}

    public byte[] read(Owner owner,String id) {
        return readVersioned(owner,id).data();
    }

    public VersionedRead readVersioned(Owner owner,String id) {
        var row=requireRow(owner,id);
        if(!"AVAILABLE".equals(row.get("state"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"Asset is not available");
        byte[] data=blobs.get((String)row.get("object_key"),(String)row.get("object_version"),((Number)row.get("size_bytes")).longValue());
        verify(data,(String)row.get("sha256"),((Number)row.get("size_bytes")).longValue());
        if (Set.of("ARTIFACT", "CONTEXT").contains(row.get("kind"))) {
            checkDisclosure(owner, Objects.toString(row.get("run_id"), ""), data);
        }
        return new VersionedRead(data,(String)row.get("object_version"));
    }

    public record JsonlPage(com.chatchat.agents.runtime.stage.StageQueryResult table, Long nextCursor) {}

    public JsonlPage readJsonlPage(Owner owner, String id, long cursor, int limit) {
        var row = requireRow(owner, id);
        String title = (String) row.get("file_name");
        long size = ((Number) row.get("size_bytes")).longValue();
        if (!"AVAILABLE".equals(row.get("state")) || !title.toLowerCase(java.util.Locale.ROOT).endsWith(".jsonl")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only available JSONL assets can be paged");
        }
        if (cursor < 0 || cursor > size || limit < 1 || limit > 10) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid JSONL cursor or page size");
        }
        if (cursor == size) return new JsonlPage(null, null);
        long start = cursor == 0 ? 0 : cursor - 1;
        int length = (int) Math.min(size - start, 512 * 1024);
        byte[] block = blobs.getRange((String) row.get("object_key"), (String) row.get("object_version"), start, length);
        int begin = cursor == 0 ? 0 : 1;
        if (begin > 0 && block[0] != '\n') throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cursor is not a row boundary");
        var records = new java.util.ArrayList<Object>(limit);
        int consumed = begin;
        try {
            for (int end = begin; end < block.length && records.size() < limit; end++) {
                if (block[end] != '\n' && !(end == block.length - 1 && start + block.length == size)) continue;
                int lineLength = end - consumed + (block[end] == '\n' ? 0 : 1);
                if (lineLength > 0) {
                    Object record = JSONL_READER.readValue(block, consumed, lineLength);
                    if (!(record instanceof Map<?, ?>)) throw new java.io.IOException("Expected a JSON object per row");
                    records.add(record);
                }
                consumed = end + 1;
            }
        } catch (java.io.IOException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid JSONL row", failure);
        }
        if (consumed == begin && start + block.length < size) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "A row exceeds the preview byte limit");
        }
        checkDisclosure(owner, Objects.toString(row.get("run_id"), ""), java.util.Arrays.copyOfRange(block, begin, consumed));
        var table = com.chatchat.agents.runtime.stage.StageQueryProjection.projectTablePage(title, records);
        long next = start + consumed;
        return new JsonlPage(table, next < size ? next : null);
    }

    void checkDisclosure(Owner owner, String runId, byte[] data) {
        var guard = knowledgeGuards == null ? null : knowledgeGuards.getIfAvailable();
        if (guard != null) {
            guard.checkRun(owner.tenant(), owner.user(), runId);
            guard.checkBytes(owner.tenant(), owner.user(), data);
        }
    }
    /** The worker's trusted contract is the authority; user-wide listing cannot authorize a task input. */
    public byte[] readTask(KernelDataScope scope,String task,String id) {
        Owner owner=Owner.of(scope); File file=get(owner,id);
        if(task==null || task.isBlank() || !task.equals(file.taskId()) || !Objects.equals(scope.runId(),file.runId()))
            throw new SecurityException("Asset is outside the current task manifest");
        return read(owner,id);
    }
    public byte[] readTaskOutputForDelivery(KernelDataScope scope, String task, String id) {
        var owner = Owner.of(scope);
        var file = get(owner, id);
        if (!file.commandLog() || !file.fileName().endsWith("-stdout.txt"))
            throw new SecurityException("Expected an archived task stdout");
        byte[] bytes = readTask(scope, task, id);
        checkDisclosure(owner, scope.runId(), bytes);
        return bytes;
    }
    public void checkTaskPreviewDisclosure(KernelDataScope scope, byte[] bytes) {
        checkDisclosure(Owner.of(scope), scope.runId(), bytes);
    }
    public void copyTask(KernelDataScope scope,String task,String id,java.io.OutputStream output)throws java.io.IOException {
        Owner owner=Owner.of(scope);File file=get(owner,id);
        if(task==null || task.isBlank() || !task.equals(file.taskId()) || !Objects.equals(scope.runId(),file.runId()))throw new SecurityException("Asset is outside the current task manifest");
        var row=requireRow(owner,id);if(!"AVAILABLE".equals(file.state()))throw new IllegalStateException("Task asset is not available");
        if(Set.of("ARTIFACT","CONTEXT").contains(file.kind()) && file.fileName().matches("(?i).*\\.(md|json|jsonl|txt)$")) {
            output.write(read(owner,id));return;
        }
        try{
            var digest=MessageDigest.getInstance("SHA-256");
            var target=new java.security.DigestOutputStream(output,digest);
            blobs.copy((String)row.get("object_key"),(String)row.get("object_version"),file.size(),target);
            if(!HexFormat.of().formatHex(digest.digest()).equals(file.sha256()))throw new java.io.IOException("Task asset hash differs from registry");
        }catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public void delete(Owner owner,String id) {
        tx.executeWithoutResult(s->{
            lockSpace(owner); var found=rows(owner,id); if(found.isEmpty())throw missing();
            var row=found.get(0); if("DELETED".equals(row.get("state")))return;
            // Task inputs, code and evidence are immutable retained records, not user-deletable scratch files.
            if(!"".equals(row.get("task_id")))throw new ResponseStatusException(HttpStatus.CONFLICT,"Task assets are retained with their execution evidence");
            String version=(String)row.get("object_version");
            if(version!=null)blobs.delete((String)row.get("object_key"),version);
            jdbc.update("update runtime_workspace_file set state='DELETED',deleted_at=? where id=?",System.currentTimeMillis(),id);
            jdbc.update("update runtime_asset_knowledge_job set state='DELETE_PENDING',attempts=0,error_code=null,next_attempt_at=0,updated_at=? where file_id=?",System.currentTimeMillis(),id);
            jdbc.update("update runtime_user_workspace set used_bytes=used_bytes-? where id=?",row.get("size_bytes"),owner.id());
        });
    }
    private Space lockSpace(Owner owner) {
        return jdbc.queryForObject("select quota_bytes,used_bytes from runtime_user_workspace where id=? for update",
            (rs,n)->new Space(rs.getLong(1),rs.getLong(2)),owner.id());
    }
    private List<Map<String,Object>> rows(Owner owner,String id) {
        return jdbc.queryForList("select * from runtime_workspace_file where workspace_id=? and id=?",owner.id(),id);
    }
    private Map<String,Object> requireRow(Owner owner,String id) {
        var found=rows(owner,id);if(found.isEmpty() || "DELETED".equals(found.get(0).get("state")))throw missing();return found.get(0);
    }
    private static File file(java.sql.ResultSet rs,int index)throws java.sql.SQLException {
        return new File(rs.getString("id"),rs.getString("kind"),rs.getString("file_name"),rs.getString("content_type"),rs.getString("sha256"),
            rs.getLong("size_bytes"),rs.getString("state"),rs.getString("task_id"),rs.getString("run_id"),rs.getString("source_ref"),rs.getLong("created_at"));
    }
    private static ResponseStatusException missing(){return new ResponseStatusException(HttpStatus.NOT_FOUND,"Asset not found");}
    private static String bounded(String value,int max){if(value==null || value.length()>max || value.indexOf('\0')>=0)throw new IllegalArgumentException("Invalid asset binding");return value;}
    private static String name(String value){
        if(value==null || value.isBlank() || value.length()>255 || value.contains("/") || value.contains("\\") || value.chars().anyMatch(c->c<32) || value.equals(".") || value.equals(".."))
            throw new IllegalArgumentException("Invalid asset file name");return value;
    }
    private static String documentType(String file,byte[] bytes) {
        name(file);String ext=file.substring(file.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        String type=switch(ext){case "pdf"->"application/pdf";case "docx"->"application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx"->"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";case "xls"->"application/vnd.ms-excel";case "csv"->"text/csv";
            case "parquet"->"application/vnd.apache.parquet";case "orc"->"application/octet-stream";case "zip"->"application/zip";
            case "py"->"text/x-python";case "txt","md","sql","log"->"text/plain";case "json","jsonl"->"application/json";
            case "png"->"image/png";case "jpg","jpeg"->"image/jpeg";case "webp"->"image/webp";case "gif"->"image/gif";
            default->throw new IllegalArgumentException("Unsupported user document format");};
        if(bytes.length==0&&!Set.of("py","jsonl").contains(ext))throw new IllegalArgumentException("Empty document");
        if(type.startsWith("image/")) {
            boolean valid=switch(ext){
                case "png"->bytes.length>=8 && HexFormat.of().formatHex(bytes,0,8).equals("89504e470d0a1a0a");
                case "jpg","jpeg"->bytes.length>=4 && (bytes[0]&255)==255 && (bytes[1]&255)==216 && (bytes[2]&255)==255;
                case "gif"->bytes.length>=6 && Set.of("GIF87a","GIF89a").contains(new String(bytes,0,6,StandardCharsets.US_ASCII));
                case "webp"->bytes.length>=12 && new String(bytes,0,4,StandardCharsets.US_ASCII).equals("RIFF") && new String(bytes,8,4,StandardCharsets.US_ASCII).equals("WEBP");
                default->false;
            };
            if(!valid)throw new IllegalArgumentException("Invalid image signature");
        }
        if("pdf".equals(ext) && !new String(bytes,0,Math.min(5,bytes.length),StandardCharsets.US_ASCII).equals("%PDF-"))throw new IllegalArgumentException("Invalid PDF signature");
        if(Set.of("docx","xlsx").contains(ext) && (bytes.length<4 || bytes[0]!='P' || bytes[1]!='K'))throw new IllegalArgumentException("Invalid Office container");
        if("parquet".equals(ext) && (bytes.length<8 || !new String(bytes,0,4,StandardCharsets.US_ASCII).equals("PAR1")
            || !new String(bytes,bytes.length-4,4,StandardCharsets.US_ASCII).equals("PAR1")))throw new IllegalArgumentException("Invalid Parquet signature");
        return type;
    }
    static void verify(byte[] data,String hash,long size){if(data.length!=size || !hash(data).equals(hash))throw new IllegalStateException("Asset integrity check failed");}
    public static String hash(byte[] data){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}catch(Exception e){throw new IllegalStateException(e);}}
}
