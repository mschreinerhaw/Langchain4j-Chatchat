package com.chatchat.api.runtime.coding.monitor;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskOutcome;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** A release points at a sealed delivery and its verified dependencies. No inputs or worker logs. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public record NativeProjectArchive(DurableCodingTaskService tasks, SiloCodingWorkspaceService silo,
        UserAssetService assets, JdbcRuntimeEvidenceStore checkpoints) {
    public record Version(String taskId,String digest,int count,long bytes,long createdAt) {}
    public record Index(String current,List<Version> versions) {}
    public record Selection(String expected,String target) {}

    private static String key(String task) { return "web-release:"+task; }

    public Index index(KernelDataScope scope,String task) {
        List<Version> versions=new ArrayList<>();
        var seen=new HashSet<String>();
        String id=task;
        while(id!=null && seen.add(id) && seen.size()<=64) {
            var contract=tasks.contract(scope,id);
            if (!scope.tenantId().equals(contract.scope().tenantId()) ||
                !scope.userId().equals(contract.scope().userId()) || !scope.runId().equals(contract.scope().runId()))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            var outcome=tasks.get(scope,id);
            if (outcome.status()==CodingTaskOutcome.Status.COMPLETED) {
                var state=silo.get(scope,id);
                if ("COMPLETED".equals(state.status()) && state.delivery()!=null) {
                    var entries=state.delivery().artifacts().stream().filter(NativeProjectArchive::projectFile).toList();
                    if (entries.stream().anyMatch(f->f.path().matches("(?i)output/.+\\.html?"))) {
                        versions.add(new Version(id,state.deliveryHash(),entries.size(),
                            entries.stream().mapToLong(SiloCodingWorkspaceService.Artifact::size).sum(),
                            outcome.createdAt().toEpochMilli()));
                    }
                }
            }
            id=contract.runtimeContext().get("continuationParentTask") instanceof String parent?parent:null;
        }
        String current=checkpoints.readExecutionCheckpoint(scope,key(task))
            .orElse(versions.isEmpty()?"":versions.get(0).taskId());
        return new Index(current,List.copyOf(versions));
    }

    private static Version find(Index index,String target) {
        return index.versions().stream().filter(v->v.taskId().equals(target)).findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"No sealed project version"));
    }

    public Index select(KernelDataScope scope,String task,Selection selection) {
        var index=index(scope,task);
        var version=find(index,selection.target());
        var before=checkpoints.readExecutionCheckpoint(scope,key(task)).orElse(null);
        if (!index.current().equals(selection.expected()) || before!=null&&!before.equals(index.current()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Project version changed");
        // Verify all objects before moving the pointer. Immutable evidence and sessions stay intact.
        archive(scope,version);
        if (!checkpoints.compareAndSetExecutionCheckpoint(scope,key(task),before,version.taskId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Project version changed");
        return new Index(version.taskId(),index.versions());
    }

    public byte[] download(KernelDataScope scope,String task,String expected) {
        var index=index(scope,task);
        if (!index.current().equals(expected)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return archive(scope,find(index,expected));
    }

    static String entryName(String path) {
        if (!path.startsWith("output/") || path.length()>512) throw new IllegalArgumentException("Outside project");
        String name=path.substring(7);
        for(String part:name.split("/",-1)) {
            if (!part.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_. -]*") || part.endsWith(".") || part.endsWith(" ")
                    || part.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?"))
                throw new IllegalArgumentException("Invalid project path");
        }
        return name;
    }

    private static boolean projectFile(SiloCodingWorkspaceService.Artifact entry) {
        return entry.path().startsWith("output/");
    }

    record Member(String task,String id,String ref,SiloCodingWorkspaceService.Artifact artifact) {}

    static Map<String,Member> members(SiloCodingWorkspaceService.State state) {
        var files=new LinkedHashMap<String,Member>();
        if (!"COMPLETED".equals(state.status()) || state.delivery()==null) return files;
        var artifacts=state.delivery().artifacts();
        // Sealing appends the executor-stop receipt after the artifact IDs.
        if (state.assetIds().size()<artifacts.size()) throw new IllegalArgumentException("Incomplete delivery mapping");
        for (int i=0;i<artifacts.size();i++) {
            var entry=artifacts.get(i);
            // Work scripts are evidence. Keep original offsets in the parallel asset list.
            if (!projectFile(entry)) continue;
            var ref="coding-node:"+state.delivery().deliveryVersion()+":"+entry.path();
            var member=new Member(state.taskId(),state.assetIds().get(i),ref,entry);
            if(files.put(entryName(entry.path()),member)!=null)throw new IllegalArgumentException("Repeated file");
        }
        return files;
    }

    private byte[] verified(KernelDataScope scope,Member member) {
        var entry=member.artifact();
        var file=assets.get(UserAssetService.Owner.of(scope),member.id());
        if (!member.ref().equals(file.sourceRef()) || !Set.of("ARTIFACT","CODE").contains(file.kind())
                || !"AVAILABLE".equals(file.state()) || !entry.sha256().equals(file.sha256())
                || entry.size()!=file.size()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        byte[] content=assets.readTask(scope,member.task(),file.id());
        if (!file.sha256().equals(UserAssetService.hash(content))) throw new ResponseStatusException(HttpStatus.CONFLICT);
        assets.checkTaskPreviewDisclosure(scope,content);
        return content;
    }

    // Older delta deliveries omitted unchanged scripts and styles. Only resolve literal local
    // references back through the verified parent chain. Never fetch a URL or read a host path.
    static Set<String> references(String name,String html) {
        var result=new LinkedHashSet<String>();
        var matches=java.util.regex.Pattern.compile(
            "(?i)\\b(?:src|href)\\s*=\\s*['\"]([^'\"?#]+\\.(?:js|css|mjs|png|jpg|jpeg|webp|svg|gif))(?:[?#][^'\"]*)?['\"]").matcher(html);
        while(matches.find()) {
            String target=matches.group(1);
            if(target.contains(":")||target.startsWith("/")||target.contains("\\"))continue;
            var path=java.nio.file.Path.of(name).resolveSibling(target).normalize();
            if(!path.startsWith(".."))result.add(path.toString().replace('\\','/'));
        }
        return result;
    }

    private void completeLegacy(KernelDataScope scope,String task,Map<String,Member> files,Set<String> required) {
        var seen=new HashSet<String>();
        required.removeAll(files.keySet());
        while(!required.isEmpty() && seen.add(task) && seen.size()<=64) {
            var context=tasks.contract(scope,task).runtimeContext();
            if(!(context.get("continuationParentTask") instanceof String parent)) break;
            task=parent;
            if(tasks.get(scope,task).status()!=CodingTaskOutcome.Status.COMPLETED)break;
            var prior=members(silo.get(scope,task));
            for(String name:List.copyOf(required))if(prior.containsKey(name)){
                files.put(name,prior.get(name));
                required.remove(name);
            }
        }
    }

    private byte[] archive(KernelDataScope scope,Version version) {
        var state=silo.get(scope,version.taskId());
        if (!"COMPLETED".equals(state.status()) || !version.digest().equals(state.deliveryHash()))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (version.bytes()>64L*1024*1024 || version.count()>1000)
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Project exceeds export budget");
        var bytes=new ByteArrayOutputStream();
        var names=new HashSet<String>();
        try (var zip=new ZipOutputStream(bytes)) {
            var files=members(state);
            var required=new LinkedHashSet<String>();
            var pages=new HashMap<String,byte[]>();
            if(tasks.contract(scope,version.taskId()).runtimeContext().containsKey("continuationParentTask")){
                for(var item:files.entrySet())if(item.getKey().matches("(?i).+\\.html?")){
                    byte[] content=verified(scope,item.getValue());
                    pages.put(item.getKey(),content);
                    required.addAll(references(item.getKey(),new String(content,java.nio.charset.StandardCharsets.UTF_8)));
                }
                completeLegacy(scope,version.taskId(),files,required);
            }
            long remaining=64L*1024*1024;
            for(var item:files.entrySet()) {
                String name=item.getKey();
                remaining-=item.getValue().artifact().size();
                if(files.size()>1000 || remaining<0)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                if (!names.add(name.toLowerCase(Locale.ROOT))) throw new ResponseStatusException(HttpStatus.CONFLICT);
                var member=new ZipEntry(name);
                member.setTime(0);
                zip.putNextEntry(member);
                zip.write(pages.containsKey(name)?pages.get(name):verified(scope,item.getValue()));
                zip.closeEntry();
            }
        } catch(IOException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Incomplete project export",e);
        }
        return bytes.toByteArray();
    }
}
