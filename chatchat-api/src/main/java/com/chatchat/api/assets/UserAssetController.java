package com.chatchat.api.assets;

import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.api.runtime.coding.nativecline.NativeHtmlReport;
import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequiredArgsConstructor
@RequestMapping({"/api/v1/data-science/user-assets","/api/v1/interactions/user-assets"})
@ConditionalOnProperty(prefix="chatchat.assets",name="enabled",havingValue="true")
public class UserAssetController {
    private final UserAssetService assets;
    private final ObjectAccessService access;
    private final AssetStorageProperties limits;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks> nativeTasks;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.chatchat.api.enterprise.controller.ReportExportController reportExports;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.chatchat.api.datascience.python.PythonDataScienceService> python;
    private UserAssetService.Owner owner(HttpServletRequest request){return new UserAssetService.Owner(access.tenant(request),access.user(request));}
    @GetMapping("/space") public ApiResponse<?> space(HttpServletRequest request){return ApiResponse.success(assets.space(owner(request)));}
    @GetMapping public ApiResponse<?> list(HttpServletRequest request,
        @RequestParam(value="kind",required=false) UserAssetService.Kind kind,@RequestParam(value="taskId",required=false) String taskId,
        @RequestParam(value="limit",defaultValue="50") int limit,@RequestParam(value="offset",defaultValue="0") int offset,
        @RequestParam(value="personalOnly",defaultValue="true") boolean personalOnly){return ApiResponse.success(assets.listPage(owner(request),kind,taskId,limit,offset,personalOnly));}
    @PostMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<?> upload(HttpServletRequest request,@RequestParam("file") MultipartFile file)throws java.io.IOException {
        var owner=owner(request);
        if(file.getSize()>limits.getMaxFileBytes())throw new org.springframework.web.server.ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Asset exceeds file limit");
        byte[] data;
        try(var in=file.getInputStream()){data=in.readNBytes(Math.toIntExact(limits.getMaxFileBytes()+1));}
        return ApiResponse.success(assets.upload(owner,file.getOriginalFilename(),data));
    }
    @GetMapping("/{id}") public ApiResponse<?> info(HttpServletRequest request,@PathVariable("id") String id){return ApiResponse.success(assets.get(owner(request),id));}
    @GetMapping("/{id}/rows")
    public ResponseEntity<?> rows(HttpServletRequest request, @PathVariable("id") String id,
            @RequestParam(name="cursor",defaultValue="0") long cursor,
            @RequestParam(name="limit",defaultValue="10") int limit) {
        var owner=owner(request);
        requirePublicContent(assets.get(owner,id));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(ApiResponse.success(assets.readJsonlPage(owner, id, cursor, limit)));
    }
    @GetMapping("/{id}/content") public ResponseEntity<byte[]> download(HttpServletRequest request,@PathVariable("id") String id){
        var owner=owner(request);var file=assets.get(owner,id);
        requirePublicContent(file);
        byte[] script=null;
        if (file.sourceRef()!=null && file.sourceRef().startsWith("browser-export:")) {
            var log=org.slf4j.LoggerFactory.getLogger(UserAssetController.class);
            try {
                script=nativeTasks.getObject().readBrowserScript(owner,file);
                log.info("Browser script download user={} task={} file={} authorized",owner.user(),file.taskId(),id);
            } catch (RuntimeException denied) {
                log.warn("Browser script download user={} task={} file={} denied type={}",
                    owner.user(),file.taskId(),id,denied.getClass().getSimpleName());
                throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN,"Script access unavailable");
            }
        }
        if (file.archivedNativeOriginal()) {
            if ("true".equals(request.getParameter("preview")) && "ARTIFACT".equals(file.kind())
                    && file.size() <= 8388608 && file.fileName().matches("(?i).+\\.(html|png|json)")) {
                return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options","nosniff").header("Content-Security-Policy","default-src 'none'; sandbox")
                    .body(assets.read(owner,id));
            }
            reportExports.requireFileDownload(request,id);
        }
        if(file.hasHtmlContent()&&!file.archivedNativeOriginal())
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN,"HTML reports are available for viewing and PDF export");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options","nosniff").header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(file.fileName(),java.nio.charset.StandardCharsets.UTF_8).build().toString())
            .body(script!=null?script:assets.read(owner,id));
    }
    private static void requirePublicContent(UserAssetService.File file){
        if(file.commandLog()||file.privateNativeJournal())
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN,"Use the authorized task monitor for execution logs");
    }
    @GetMapping(value="/{id}/report-bundle",produces=MediaType.APPLICATION_JSON_VALUE) public ResponseEntity<?> reportBundle(HttpServletRequest request,@PathVariable("id") String id){
        var bundle=NativeHtmlReport.load(assets,owner(request),id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(
            java.util.Map.of("report",NativeHtmlReport.descriptor(bundle.entry()),"files",bundle.files())));
    }
    @GetMapping("/{id}/markdown-zip")
    public ResponseEntity<byte[]> markdownZip(HttpServletRequest request,@PathVariable("id") String id) throws java.io.IOException {
        var owner=owner(request);
        var entry=assets.get(owner,id);
        if(!"ARTIFACT".equals(entry.kind()) || entry.taskId()==null
                || !entry.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".md")
                || entry.sourceRef()==null || !entry.sourceRef().startsWith("coding-node:"))
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN,"Not a sealed Markdown report");
        reportExports.requireFileDownload(request,id);
        var bytes=new java.io.ByteArrayOutputStream();
        try(var zip=new java.util.zip.ZipOutputStream(bytes)){
            com.chatchat.api.runtime.coding.nativecline.NativeMarkdownReport.writeZip(assets,owner,entry,zip);
        }
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=report.zip")
            .header("X-Content-Type-Options","nosniff").body(bytes.toByteArray());
    }
    @DeleteMapping("/{id}") public ApiResponse<?> delete(HttpServletRequest request,@PathVariable("id") String id){
        var owner=owner(request);var file=assets.get(owner,id);
        if(file.taskId()==null || file.taskId().isBlank()){
            var service=python==null?null:python.getIfAvailable();if(service!=null)service.removeUserSpaceData(owner.tenant(),access.legacyUser(request),id);
        }
        assets.delete(owner,id);return ApiResponse.success(null);
    }
}
