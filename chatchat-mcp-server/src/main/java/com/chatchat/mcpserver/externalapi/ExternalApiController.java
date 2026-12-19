package com.chatchat.mcpserver.externalapi;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import java.io.IOException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/api-services/external-sources")
public class ExternalApiController {
    private final ExternalApiMarket market;
    private final AdminMenuAccessService access;

    private String admin(HttpServletRequest request) {
        if (!access.enabled(request) || !"admin".equalsIgnoreCase(access.username(request)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Platform administrator required");
        return access.username(request);
    }

    @GetMapping
    public ApiResponse<?> sources(HttpServletRequest request) {
        admin(request);
        return ApiResponse.success(market.sources());
    }
    @PostMapping
    public ApiResponse<?> add(HttpServletRequest request,@RequestBody ExternalApiSource source) {
        return ApiResponse.success(market.add(source,admin(request)));
    }
    @DeleteMapping("/{source}")
    public ApiResponse<?> remove(HttpServletRequest request,@PathVariable("source") String source) {
        market.remove(source,admin(request));
        return ApiResponse.success(true);
    }
    @PutMapping("/{source}/schedule")
    public ApiResponse<?> schedule(HttpServletRequest request,@PathVariable("source") String source,
                                   @RequestParam("minutes") int minutes) {
        market.schedule(source,minutes,admin(request));
        return ApiResponse.success(true);
    }
    @PostMapping("/ddl")
    public ApiResponse<?> ddl(HttpServletRequest request,@RequestParam(name="source",required=false) String source,
                              @RequestParam(name="name",required=false) String name,@RequestParam("table") String table) throws IOException {
        String actor=admin(request);
        if(!table.matches("[A-Za-z_][A-Za-z_0-9]{0,62}"))throw new IllegalArgumentException("请选择或填写接口表名");
        byte[] bytes=request.getInputStream().readNBytes(5_242_881);
        if(bytes.length>5_242_880)throw new IllegalArgumentException("SQL 文件不能超过 5 MB");
        String sql=java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().replaceFirst("^\uFEFF","");
        return ApiResponse.success(market.importRows(source,name,ExternalApiSource.Format.DDL,ExternalApiSql.parse(sql,table),actor));
    }

    @PostMapping("/excel")
    public ApiResponse<?> excel(HttpServletRequest request,@RequestParam(name="source",required=false) String source,
                                @RequestParam(name="name",required=false) String name,@RequestParam("table") String table) throws IOException {
        String actor=admin(request);
        if(!"ld_dataservice_api".equals(table))throw new IllegalArgumentException("请选择 API 接口表");
        byte[] bytes=request.getInputStream().readNBytes(5_242_881);
        return ApiResponse.success(market.importRows(source,name,ExternalApiSource.Format.EXCEL,ExternalApiWorkbook.read(bytes),actor));
    }

    @GetMapping("/excel")
    public ResponseEntity<byte[]> download(HttpServletRequest request,@RequestParam(name="source",required=false) String source) {
        String actor=admin(request);
        byte[] bytes=source==null?ExternalApiWorkbook.write(append->{}):market.export(source,actor);
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename="+(source==null?"api-template.xlsx":"apis.xlsx"))
            .header("Cache-Control","no-store")
            .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .body(bytes);
    }

    @PostMapping("/{source}/imports")
    public ApiResponse<?> receive(HttpServletRequest request,@PathVariable("source") String source,
                                  @RequestBody com.fasterxml.jackson.databind.JsonNode rows) {
        return ApiResponse.success(market.receive(source,rows,admin(request)));
    }
    @PostMapping("/{source}/sync")
    public ApiResponse<?> sync(HttpServletRequest request,@PathVariable("source") String source) {
        return ApiResponse.success(market.sync(source,admin(request),false));
    }
    @GetMapping("/{source}/items")
    public ApiResponse<?> items(HttpServletRequest request,@PathVariable("source") String source,
                                @RequestParam(name="q",defaultValue="") String query,
                                @RequestParam(name="status",defaultValue="") String status,
                                @RequestParam(name="page",defaultValue="1") int page) {
        admin(request);
        return ApiResponse.success(market.list(source,query,page,status));
    }
    @GetMapping("/{source}/items/{id}")
    public ApiResponse<?> detail(HttpServletRequest request,@PathVariable("source") String source,
                                 @PathVariable("id") String id,@RequestParam("revision") String revision) {
        admin(request);
        return ApiResponse.success(market.detail(source,id,revision));
    }
    @PostMapping("/{source}/items/{id}/draft")
    public ApiResponse<?> register(HttpServletRequest request,@PathVariable("source") String source,
                                   @PathVariable("id") String id,@RequestBody ExternalApiMarket.Review review) {
        return ApiResponse.success(market.register(source,id,review,admin(request)));
    }
}
