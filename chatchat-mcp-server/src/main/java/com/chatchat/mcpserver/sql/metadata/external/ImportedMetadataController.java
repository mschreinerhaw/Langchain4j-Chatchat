package com.chatchat.mcpserver.sql.metadata.external;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/sql/metadata-imports")
@RequiredArgsConstructor
public class ImportedMetadataController {
    private final ImportedMetadataStore store;
    private final AdminMenuAccessService access;

    private String admin(HttpServletRequest r){
        if(!access.enabled(r) || !"admin".equalsIgnoreCase(access.username(r)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Platform administrator required");
        return access.username(r);
    }

    @GetMapping public ApiResponse<?> list(HttpServletRequest r){
        admin(r);
        return ApiResponse.success(store.list());
    }

    @GetMapping("/assets")
    public ApiResponse<?> assets(HttpServletRequest r){
        admin(r);
        return ApiResponse.success(store.assets());
    }

    @GetMapping("/template")
    public ResponseEntity<byte[]> download(HttpServletRequest r,@RequestParam(name="table",required=false) String table) throws IOException {
        admin(r);
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename=metadata.xlsx")
            .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .body(MetadataInputs.template(table==null?null:MetadataBatch.Kind.of(table)));
    }

    @GetMapping("/databases")
    public ApiResponse<?> databases(HttpServletRequest r,@RequestParam("assetId") String assetId){
        admin(r);
        return ApiResponse.success(store.databases(assetId));
    }

    @PostMapping("/database")
    public ApiResponse<?> database(HttpServletRequest r,@RequestBody ImportedMetadataStore.Config c){
        return ApiResponse.success(store.create(new ImportedMetadataStore.Config(c.name(),"DB",c.assetId(),c.tables(),c.minutes(),c.database()),null,admin(r)));
    }

    @PostMapping("/file")
    public ApiResponse<?> upload(HttpServletRequest r,@RequestParam("format") String format,@RequestParam("table") String table,
        @RequestParam(name="name",required=false) String name,@RequestParam(name="id",required=false) String id) throws IOException {
        String actor=admin(r);
        if(!Set.of("SQL","EXCEL").contains(format))throw new IllegalArgumentException("请选择 SQL 或 Excel");
        var kind=MetadataBatch.Kind.of(table);
        byte[] bytes=r.getInputStream().readNBytes(5_000_001);
        if(bytes.length>5_000_000)throw new IllegalArgumentException("文件超过 5 MB");
        var batch=format.equals("EXCEL")?MetadataInputs.excel(bytes,kind):
            MetadataInputs.sql(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\uFEFF",""));
        batch.requireOnly(kind);
        if(id==null && kind!=MetadataBatch.Kind.SOURCE)throw new IllegalArgumentException("请先导入数据源表，再选择该来源继续导入");
        if(id==null)return ApiResponse.success(store.create(new ImportedMetadataStore.Config(name,format,null,null,0),batch,actor));
        store.merge(id,batch,actor);
        return ApiResponse.success(id);
    }

    @PostMapping("/{id}/sync")
    public ApiResponse<?> sync(HttpServletRequest r,@PathVariable("id") String id){
        store.reload(id,null,admin(r));
        return ApiResponse.success(true);
    }
    @PutMapping("/{id}/schedule")
    public ApiResponse<?> schedule(HttpServletRequest r,@PathVariable("id") String id,@RequestParam("minutes") int minutes){
        admin(r);
        store.schedule(id,minutes);
        return ApiResponse.success(true);
    }
    @DeleteMapping("/{id}")
    public ApiResponse<?> remove(HttpServletRequest r,@PathVariable("id") String id){
        store.remove(id,admin(r));
        return ApiResponse.success(true);
    }
    @GetMapping("/{id}")
    public ApiResponse<?> sources(HttpServletRequest r,@PathVariable("id") String id){
        admin(r);
        return ApiResponse.success(store.sources(id));
    }
    @GetMapping("/{id}/{sid}/tables")
    public ApiResponse<?> search(HttpServletRequest r,@PathVariable("id") String id,@PathVariable("sid") String sid,
        @RequestParam(name="q",defaultValue="") String query,@RequestParam(name="page",defaultValue="1") int page){
        admin(r);
        return ApiResponse.success(store.search(id,sid,query,page));
    }
    @PutMapping("/{id}/{sid}/binding")
    public ApiResponse<?> bind(HttpServletRequest r,@PathVariable("id") String id,@PathVariable("sid") String sid,
                              @RequestBody ImportedMetadataStore.Binding binding){
        store.bind(id,sid,binding,admin(r));
        return ApiResponse.success(true);
    }
    @DeleteMapping("/{id}/{sid}/binding")
    public ApiResponse<?> unbind(HttpServletRequest r,@PathVariable("id") String id,@PathVariable("sid") String sid){
        store.bind(id,sid,null,admin(r));
        return ApiResponse.success(true);
    }
}
