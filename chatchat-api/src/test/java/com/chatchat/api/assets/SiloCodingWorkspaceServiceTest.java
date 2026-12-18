package com.chatchat.api.assets;

import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.*;
import static com.chatchat.api.assets.SiloCodingWorkspaceService.*;

/** Real SQL fencing/registry transactions; deterministic versioned transport.
 * Separate integration tests exercise actual Silo signing/ranges/composition.
 */
class SiloCodingWorkspaceServiceTest {
    JdbcTemplate jdbc;UserAssetService assets;SiloCodingWorkspaceService service;MemorySilo blobs;
    final KernelDataScope scope=new KernelDataScope("tenant-a","user-a","request",null,"run-a",null,Map.of());
    final UserAssetService.Owner owner=new UserAssetService.Owner("tenant-a","user-a");
    @BeforeEach void setup(){
        var db=new DriverManagerDataSource("jdbc:h2:mem:node-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        setup(db);
    }
    void setup(DriverManagerDataSource db){
        new ResourceDatabasePopulator(new ClassPathResource("assets/schema.sql"),new ClassPathResource("runtime-evidence-schema.sql")).execute(db);
        jdbc=new JdbcTemplate(db);var tx=new DataSourceTransactionManager(db);var limits=new AssetStorageProperties();blobs=new MemorySilo();
        assets=new UserAssetService(jdbc,tx,blobs,limits);
        service=new SiloCodingWorkspaceService(assets,blobs,limits,new JdbcRuntimeEvidenceStore(jdbc,new ObjectMapper(),tx),new ObjectMapper());
    }
    @Test void replayPreservesTheOriginalInventoryAndRejectsChangedPathsOrBytes(){
        var catalog=assets.upload(owner,"catalog.json","{}".getBytes(StandardCharsets.UTF_8));
        var snapshot=assets.upload(owner,"snapshot.jsonl","{\"value\":1}\n".getBytes(StandardCharsets.UTF_8));
        var manifest=assets.upload(owner,"manifest.json","{\"original\":true}".getBytes(StandardCharsets.UTF_8));
        var empty=assets.upload(owner,"empty.jsonl",new byte[0]);
        var ids=List.of(catalog.id(),snapshot.id(),manifest.id(),empty.id());
        var frozen=List.of(new FrozenInput(catalog.id(),"input/data/18/catalog.json",catalog.sha256()),
            new FrozenInput(snapshot.id(),"input/data/0/snapshot.jsonl",snapshot.sha256()),
            new FrozenInput(manifest.id(),"input/manifest.json",manifest.sha256()),
            new FrozenInput(empty.id(),"input/data/1/empty.jsonl",empty.sha256()));
        var captured=service.create(scope,"frozen-replay",ids,frozen);
        assertThat(captured.inputs()).extracting(Input::path).containsExactlyElementsOf(frozen.stream().map(FrozenInput::path).toList());
        assertThat(captured.inputs()).extracting(Input::sha256).containsExactlyElementsOf(frozen.stream().map(FrozenInput::sha256).toList());
        assertThat(service.create(scope,"frozen-replay",ids,frozen)).isEqualTo(captured);
        var changed=new FrozenInput(snapshot.id(),"input/elsewhere/snapshot.jsonl",snapshot.sha256());
        assertThatThrownBy(()->service.create(scope,"frozen-replay",ids,List.of(frozen.get(0),changed,frozen.get(2),frozen.get(3))))
            .isInstanceOf(IllegalStateException.class);
        var badDigest=new FrozenInput(snapshot.id(),changed.path(),"0".repeat(64));
        assertThatThrownBy(()->service.create(scope,"bad-replay",ids,List.of(frozen.get(0),badDigest,frozen.get(2),frozen.get(3))))
            .isInstanceOf(SecurityException.class);
        var foreign=new KernelDataScope("tenant-a","other-user","request",null,"run-a",null,Map.of());
        assertThatThrownBy(()->service.create(foreign,"frozen-replay",ids,frozen))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test void textCompletionIsIdempotentAndClosesInputWithoutPublishingArtifacts(){
        var input=assets.upload(owner,"scope.json","{}".getBytes(StandardCharsets.UTF_8));
        var captured=service.create(scope,"text-task",List.of(input.id()));
        service.completeText(scope,"text-task",captured.epoch());
        service.completeText(scope,"text-task",captured.epoch());
        var completed=service.get(scope,"text-task");
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.assetIds()).isEmpty();
        assertThat(completed.delivery()).isNull();
        assertThatThrownBy(()->service.inputCapabilities(scope,"text-task",captured.epoch()))
            .isInstanceOf(IllegalStateException.class);
    }
    @Test void runningArtifactVersionsRemainReadableAndStopReusesTheSameVersion(){
        var state=create();
        byte[] first="# First".getBytes(StandardCharsets.UTF_8);
        byte[] next="# Second".getBytes(StandardCharsets.UTF_8);
        var initial=new Artifact("output/report/report.md","REPORT",first.length,UserAssetService.hash(first));
        var changed=new Artifact(initial.path(),initial.type(),next.length,UserAssetService.hash(next));
        assertThatThrownBy(()->service.archiveRunningArtifact(scope,"task-a","old-epoch","session",initial,first))
            .isInstanceOf(SecurityException.class);
        var firstFile=service.archiveRunningArtifact(scope,"task-a",state.epoch(),"session",initial,first);
        var nextFile=service.archiveRunningArtifact(scope,"task-a",state.epoch(),"session",changed,next);
        assertThat(firstFile.id()).isNotEqualTo(nextFile.id());
        assertThatThrownBy(()->service.archiveRunningArtifact(scope,"task-a",state.epoch(),"session",initial,next))
            .isInstanceOf(IllegalArgumentException.class);
        service.cancel(scope,"task-a",state.epoch());
        var stopped=new StopObservation("a".repeat(64),true,"NATIVE_EXECUTOR_OBSERVATION");
        assertThat(service.archiveStoppedArtifact(scope,"task-a",state.epoch(),"replacement-session",changed,next,stopped).id())
            .isEqualTo(nextFile.id());
        assertThatThrownBy(()->service.archiveRunningArtifact(scope,"task-a",state.epoch(),"session",changed,next))
            .isInstanceOf(SecurityException.class);
        assertThat(assets.readTask(scope,"task-a",firstFile.id())).isEqualTo(first);
        assertThat(assets.readTask(scope,"task-a",nextFile.id())).isEqualTo(next);
    }
    @Test void textCompletionPreservesAuthorizedFilesWithoutRequiringAResultArtifact(){
        var state=create();
        byte[] bytes="# Recovered report".getBytes(StandardCharsets.UTF_8);
        var report=new Artifact("output/report/analysis.md","REPORT",bytes.length,UserAssetService.hash(bytes));
        var fenced=new StopObservation("a".repeat(64),true,"NATIVE_EXECUTOR_OBSERVATION");
        assertThatThrownBy(()->service.archiveCompletedTextArtifact(scope,"task-a","stale-epoch","session",report,bytes,fenced))
            .isInstanceOf(SecurityException.class);
        var file=service.archiveCompletedTextArtifact(scope,"task-a",state.epoch(),"session",report,bytes,fenced);
        var text=new Artifact("output/notes.txt","RESULT",bytes.length,UserAssetService.hash(bytes));
        var original=service.archiveCompletedTextArtifact(scope,"task-a",state.epoch(),"session",text,bytes,fenced);
        assertThat(assets.readTask(scope,"task-a",original.id())).isEqualTo(bytes);
        assertThatThrownBy(()->service.archiveRunningArtifact(scope,"task-a",state.epoch(),"session",text,bytes))
            .isInstanceOf(IllegalArgumentException.class);
        service.completeText(scope,"task-a",state.epoch());
        assertThat(file.incrementalNativeArtifact()).isTrue();
        assertThat(assets.readTask(scope,"task-a",file.id())).isEqualTo(bytes);
    }
    @Test void pagedSnapshotKeepsExactBytesThroughTaskInputPublication(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)throws Exception{
        var file=directory.resolve("snapshot.jsonl");
        byte[] bytes="{\"value\":42}\n".getBytes(StandardCharsets.UTF_8);
        java.nio.file.Files.write(file,bytes);
        var digest=UserAssetService.hash(bytes);
        var snapshot=assets.storeSnapshot(owner,"task-a",scope.runId(),"snapshot:"+digest,"snapshot.jsonl",file,bytes.length,digest);
        var state=service.create(scope,"task-a",List.of(snapshot.id()));
        var input=state.inputs().get(0);
        assertThat(input.sha256()).isEqualTo(digest);
        assertThat(assets.readTask(scope,"task-a",input.assetId())).isEqualTo(bytes);
        assertThat(service.create(scope,"task-a",List.of(snapshot.id())).snapshotVersion()).isEqualTo(state.snapshotVersion());
    }
    @Test void technicalDeliveryFenceSurvivesFileDatabaseReopen(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory){
        var db=new DriverManagerDataSource("jdbc:h2:file:"+directory.resolve("control").toAbsolutePath()+";DATABASE_TO_LOWER=TRUE","sa","");
        setup(db);
        var state=create();byte[] bytes={1};var receipts=upload(state,delivery(state,"analysis.py",bytes),bytes);
        service.commit(scope,"task-a",state.epoch(),receipts);
        var verified=service.verifyDeliveryIntegrity(scope,"task-a",state.epoch());
        var reopened=new DriverManagerDataSource(db.getUrl(),"sa","");
        var nextJdbc=new JdbcTemplate(reopened);var nextTx=new DataSourceTransactionManager(reopened);var limits=new AssetStorageProperties();
        var nextAssets=new UserAssetService(nextJdbc,nextTx,blobs,limits);
        service=new SiloCodingWorkspaceService(nextAssets,blobs,limits,new JdbcRuntimeEvidenceStore(nextJdbc,new ObjectMapper(),nextTx),new ObjectMapper());
        assertThat(service.get(scope,"task-a")).isEqualTo(verified);
    }
    @Test void technicalDeliveryFenceSurvivesControlProcessExit(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)throws Exception{
        String url="jdbc:h2:file:"+directory.resolve("process-control").toAbsolutePath()+";DATABASE_TO_LOWER=TRUE";
        var arguments=directory.resolve("java.args");
        String classpath=System.getProperty("java.class.path").replace('\\','/');
        java.nio.file.Files.writeString(arguments,"-cp\n\""+classpath+"\"\n"+PersistenceProbe.class.getName()+"\n\""+url.replace('\\','/')+"\"\n");
        var log=directory.resolve("child.log");
        var child=new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"),"bin","java").toString(),"@"+arguments).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertThat(child.waitFor(30,TimeUnit.SECONDS)).as("control process must finish").isTrue();
        assertThat(child.exitValue()).as(java.nio.file.Files.readString(log)).isZero();
        var db=new DriverManagerDataSource(url,"sa","");var j=new JdbcTemplate(db);var tx=new DataSourceTransactionManager(db);var limits=new AssetStorageProperties();var memory=new MemorySilo();
        var reopened=new SiloCodingWorkspaceService(new UserAssetService(j,tx,memory,limits),memory,limits,new JdbcRuntimeEvidenceStore(j,new ObjectMapper(),tx),new ObjectMapper());
        assertThat(reopened.get(scope,"task-a").status()).isEqualTo("DELIVERY_VALIDATED_PENDING_SEAL");
        assertThat(reopened.get(scope,"task-a").delivery()).isNotNull();
    }
    public static final class PersistenceProbe {
        public static void main(String[] args){
            var fixture=new SiloCodingWorkspaceServiceTest();fixture.setup(new DriverManagerDataSource(args[0],"sa",""));
            var state=fixture.create();byte[] code={1};
            var receipt=fixture.upload(state,fixture.delivery(state,"business/check.py",code),code);
            fixture.service.commit(fixture.scope,"task-a",state.epoch(),receipt);
            fixture.service.verifyDeliveryIntegrity(fixture.scope,"task-a",state.epoch());
            if(!"DELIVERY_VALIDATED_PENDING_SEAL".equals(fixture.service.get(fixture.scope,"task-a").status()))
                throw new AssertionError("State did not commit before exit");
            System.exit(0);
        }
    }
    State create(){var original=assets.upload(owner,"source.csv","value\n42\n".getBytes(StandardCharsets.UTF_8));return service.create(scope,"task-a",List.of(original.id()));}
    Delivery delivery(State state,String path,byte[] bytes){return new Delivery("coding_node_delivery.v1",state.taskId(),state.runId(),state.tenantId(),state.snapshotVersion(),"v1","native-session","native-epoch","NATIVE_TURN_COMPLETED","PENDING_RUNTIME_VALIDATION",List.of(new Artifact(path,"SOURCE",bytes.length,UserAssetService.hash(bytes))),List.of(new Receipt("1","turn.completed","native-session","native-epoch")));}
    List<Uploaded> upload(State state,Delivery delivery,byte[] bytes){
        var plans=service.plan(scope,state.taskId(),state.epoch(),delivery);var plan=plans.get(0);var parts=new ArrayList<UploadedPart>();
        for(var capability:plan.parts()){
            int start=capability.index()*CHUNK;byte[] chunk=Arrays.copyOfRange(bytes,start,Math.min(bytes.length,start+CHUNK));
            var result=blobs.put(capability.url().substring("put:".length()),chunk,"application/octet-stream",UserAssetService.hash(chunk));
            parts.add(new UploadedPart(capability.index(),chunk.length,UserAssetService.hash(chunk),result.versionId()));
        }
        return List.of(new Uploaded(plan.path(),parts,bytes.length,UserAssetService.hash(bytes)));
    }
    @Test void dynamicProjectRegistersImmutableVersionsOnceWithoutClaimingBusinessSuccess(){
        var state=create();byte[] code="print(42)".getBytes(StandardCharsets.UTF_8);var manifest=delivery(state,"customer/profit.py",code);
        var receipts=upload(state,manifest,code);var result=service.commit(scope,"task-a",state.epoch(),receipts);
        assertThat(result.status()).isEqualTo("RECEIVED_PENDING_BUSINESS_VALIDATION");assertThat(result.assetIds()).hasSize(2);
        assertThat(assets.read(owner,result.assetIds().get(0))).isEqualTo(code);
        long quota=assets.space(owner).usedBytes();assertThat(service.commit(scope,"task-a",state.epoch(),receipts)).isEqualTo(result);assertThat(assets.space(owner).usedBytes()).isEqualTo(quota);
        assertThat(assets.get(owner,result.assetIds().get(0)).fileName()).isEqualTo("profit.py");
    }
    @Test void cancellationAfterUploadRejectsLatePublicationAndPreservesInput(){
        var state=create();byte[] data={1,2,3};var receipts=upload(state,delivery(state,"output/result.json",data),data);
        var input=assets.readTask(scope,"task-a",state.inputs().get(0).assetId());service.cancel(scope,"task-a",state.epoch());
        assertThatThrownBy(()->service.commit(scope,"task-a",state.epoch(),receipts)).hasMessageContaining("fence");
        assertThat(jdbc.queryForObject("select count(*) from runtime_workspace_file where kind='CODE' or kind='ARTIFACT'",Integer.class)).isZero();
        assertThat(assets.readTask(scope,"task-a",state.inputs().get(0).assetId())).isEqualTo(input);
    }
    byte[] sealJournal()throws Exception{return new ObjectMapper().writeValueAsBytes(Map.of("events",List.of(
        Map.of("eventId","1","sessionId","native-session","epoch","native-epoch","eventType","turn.completed","payload",Map.of()),
        Map.of("eventId","2","sessionId","native-session","epoch","native-epoch","eventType","delivery.sealed","payload",Map.of("localStopConfirmed",true)))));}
    @Test void integrityCheckWaitsForActualStopObservationAndNativeSeal()throws Exception{
        var state=create();byte[] code={1};service.commit(scope,"task-a",state.epoch(),upload(state,delivery(state,"business/check.py",code),code));
        var candidate=service.verifyDeliveryIntegrity(scope,"task-a",state.epoch());
        assertThat(candidate.status()).isEqualTo("DELIVERY_VALIDATED_PENDING_SEAL");byte[] journal=sealJournal();
        assertThatThrownBy(()->service.finalizeSealed(scope,"task-a",state.epoch(),candidate.deliveryHash(),journal,v->new StopObservation("a".repeat(64),false,"test-executor"))).hasMessageContaining("stop not confirmed");
        var finalState=service.finalizeSealed(scope,"task-a",state.epoch(),candidate.deliveryHash(),journal,v->new StopObservation("a".repeat(64),true,"test-executor"));
        assertThat(finalState.status()).isEqualTo("COMPLETED");assertThat(finalState.assetIds()).hasSize(4);
    }
    @Test void cancellationBetweenIntegrityCheckAndSealStillWins()throws Exception{
        var state=create();byte[] code={1};service.commit(scope,"task-a",state.epoch(),upload(state,delivery(state,"business/check.py",code),code));
        var candidate=service.verifyDeliveryIntegrity(scope,"task-a",state.epoch());
        service.cancel(scope,"task-a",state.epoch());byte[] journal=sealJournal();
        assertThatThrownBy(()->service.finalizeSealed(scope,"task-a",state.epoch(),candidate.deliveryHash(),journal,v->new StopObservation("a".repeat(64),true,"test-executor"))).hasMessageContaining("awaiting seal");
        assertThat(service.get(scope,"task-a").status()).isEqualTo("CANCELLED");
    }
    @Test void tamperedOrIncompleteSiloObjectsNeverRegister(){
        var state=create();byte[] data={1,2,3};var receipts=upload(state,delivery(state,"output/result.json",data),data);
        blobs.objects.replaceAll((key,value)->new byte[]{9});
        assertThatThrownBy(()->service.commit(scope,"task-a",state.epoch(),receipts)).hasMessageContaining("length");
        assertThat(service.get(scope,"task-a").status()).isEqualTo("RUNNING");assertThat(service.get(scope,"task-a").assetIds()).isEmpty();
    }
    @Test void crossTenantTaskAndRunCannotMintReadCapabilitiesOrCommit(){
        var state=create();
        for(var foreign:List.of(new KernelDataScope("tenant-b","user-a","request",null,"run-a",null,Map.of()),new KernelDataScope("tenant-a","user-b","request",null,"run-a",null,Map.of()),new KernelDataScope("tenant-a","user-a","request",null,"run-b",null,Map.of())))
            assertThatThrownBy(()->service.inputCapabilities(foreign,"task-a",state.epoch())).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(()->service.inputCapabilities(scope,"task-b",state.epoch())).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(()->service.inputCapabilities(scope,"task-a","expired-epoch")).hasMessageContaining("fence");
    }
    @Test void composeMultipleChunksAndIndependentlyVerifyFinalObject(){
        var state=create();byte[] data=new byte[CHUNK+17];new Random(41).nextBytes(data);
        var receipts=upload(state,delivery(state,"business/model.bin",data),data);
        var result=service.commit(scope,"task-a",state.epoch(),receipts);assertThat(assets.read(owner,result.assetIds().get(0))).isEqualTo(data);assertThat(blobs.compositions).isEqualTo(1);
    }
    @Test void cancellationWinsConcurrentFinalizationAfterVerificationHasStarted()throws Exception{
        var state=create();byte[] data={1,2,3};var receipts=upload(state,delivery(state,"business/result.json",data),data);
        blobs.readStarted=new CountDownLatch(1);blobs.releaseRead=new CountDownLatch(1);
        var pool=Executors.newSingleThreadExecutor();try{
            var pending=pool.submit(()->service.commit(scope,"task-a",state.epoch(),receipts));
            assertThat(blobs.readStarted.await(5,TimeUnit.SECONDS)).isTrue();service.cancel(scope,"task-a",state.epoch());blobs.releaseRead.countDown();
            assertThatThrownBy(()->pending.get(10,TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(service.get(scope,"task-a").assetIds()).isEmpty();
        }finally{blobs.releaseRead.countDown();pool.shutdownNow();}
    }
    @Test void rejectReservedAndTraversalPathsAndImmutableDeliveryConflicts(){
        var state=create();byte[] data={1};
        for(String path:List.of("../x","input/x.parquet","/etc/passwd","foo/../x","foo\\x","C:/x"))assertThatThrownBy(()->service.plan(scope,"task-a",state.epoch(),delivery(state,path,data))).isInstanceOf(IllegalArgumentException.class);
        upload(state,delivery(state,"business/a.py",data),data);
        assertThatThrownBy(()->service.plan(scope,"task-a",state.epoch(),delivery(state,"business/b.py",data))).hasMessageContaining("immutable");
    }
    static class MemorySilo implements AssetBlobStore{
        Map<String,byte[]> objects=new ConcurrentHashMap<>();int compositions;CountDownLatch readStarted,releaseRead;
        public Stored put(String key,byte[] bytes,String type,String hash){String version=UUID.randomUUID().toString();objects.put(key+"@"+version,bytes.clone());return new Stored(version);}
        public byte[] get(String key,String version,long max){byte[] bytes=Objects.requireNonNull(objects.get(key+"@"+version));if(bytes.length>max)throw new IllegalStateException("length mismatch");return bytes.clone();}
        public void copy(String key,String version,long length,OutputStream target)throws IOException{
            if(readStarted!=null){readStarted.countDown();try{if(!releaseRead.await(10,TimeUnit.SECONDS))throw new IOException("test synchronization timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}}
            target.write(get(key,version,length));}
        public void delete(String key,String version){objects.remove(key+"@"+version);}
        public String presignRead(String key,String version,int seconds){return "get:"+key+"?versionId="+version;}
        public String presignWrite(String key,int seconds){return "put:"+key;}
        public ObjectInfo stat(String key,String version){return new ObjectInfo(version,objects.get(key+"@"+version).length);}
        public Stored compose(String key,List<ObjectPart> parts){compositions++;var buffer=new ByteArrayOutputStream();for(var p:parts)buffer.writeBytes(get(p.key(),p.versionId(),Integer.MAX_VALUE));return put(key,buffer.toByteArray(),"application/octet-stream","");}
    }
}
