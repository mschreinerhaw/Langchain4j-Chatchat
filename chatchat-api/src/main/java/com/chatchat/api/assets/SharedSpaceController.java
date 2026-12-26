package com.chatchat.api.assets;

import com.chatchat.api.enterprise.OpenPageService;
import com.chatchat.api.security.ApiAuthenticationFilter;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.common.response.ApiResponse;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/shared-spaces")
@ConditionalOnProperty(prefix="chatchat.assets",name="enabled",havingValue="true")
public class SharedSpaceController {
    private static final String SESSION = SharedSpaceController.class.getName();
    private final SharedSpaceService spaces;
    private final ObjectAccessService identity;
    private final EnterpriseAdminService users;
    private final SiloAssetBlobStore silo;
    private final AssetStorageProperties settings;

    public record Credentials(String accessKey, String secretKey) {}
    public record Definition(String name, long quotaBytes, boolean archived) {}
    public record Quota(long quotaBytes) {}
    public record Assignment(String access) {}
    public record UserOption(String id, String name) {}
    private record Elevation(String tenant, String user, String tokenHash, long expires) implements java.io.Serializable {}

    public record Access(boolean authorized, boolean platformAdmin, String userId, long minQuotaBytes) {}

    @GetMapping("/access")
    ApiResponse<Access> access(HttpServletRequest request) {
        requireManager(request);
        boolean direct = platformAdmin(request);
        return ApiResponse.success(new Access(direct || elevated(request), direct, identity.user(request), settings.getMaxFileBytes()));
    }

    @GetMapping("/session")
    ApiResponse<Boolean> status(HttpServletRequest request) {
        requireManager(request);
        return ApiResponse.success(platformAdmin(request) || elevated(request));
    }

    @PostMapping("/session")
    ApiResponse<Boolean> login(HttpServletRequest request, @RequestBody Credentials credentials) {
        requireManager(request);
        requireSecureLogin(request);
        var session = request.getSession(false);
        if (session != null) session.removeAttribute(SESSION);
        if (!settings.adminLoginConfigured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Silo 管理员登录尚未配置");
        if (!silo.verifyAdministrator(settings,credentials.accessKey(),credentials.secretKey()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Silo 管理员凭据无效");
        session = request.getSession(true);
        request.changeSessionId();
        session.setAttribute(SESSION,new Elevation(tenant(request),identity.user(request),tokenHash(request),
            Instant.now().plusSeconds(900).toEpochMilli()));
        return ApiResponse.success(true);
    }

    @DeleteMapping("/session")
    ApiResponse<?> logout(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) session.removeAttribute(SESSION);
        return ApiResponse.success(null);
    }

    @GetMapping
    ApiResponse<?> list(HttpServletRequest request, @RequestParam(value="admin",defaultValue="false") boolean admin) {
        authorizeMode(request,admin);
        return ApiResponse.success(spaces.list(tenant(request),identity.user(request),admin));
    }

    @PostMapping
    ApiResponse<?> create(HttpServletRequest request,@RequestBody Definition input) {
        requireAdmin(request);
        return ApiResponse.success(spaces.create(tenant(request),input.name(),input.quotaBytes()));
    }

    @PutMapping("/{id}")
    ApiResponse<?> update(HttpServletRequest request,@PathVariable("id") String id,@RequestBody Definition input) {
        requireAdmin(request);
        spaces.update(tenant(request),id,input.name(),input.quotaBytes(),input.archived());
        return ApiResponse.success(null);
    }

    @GetMapping("/users")
    ApiResponse<?> users(HttpServletRequest request) {
        requireAdmin(request);
        return ApiResponse.success(users.listUserViews(tenant(request)).stream()
            .filter(user -> "enabled".equalsIgnoreCase(user.status()))
            .map(user -> new UserOption(user.id(),user.displayName()==null || user.displayName().isBlank() ? user.username() : user.displayName()+" ("+user.username()+")")).toList());
    }

    @GetMapping("/users/{user}/quota")
    ApiResponse<?> personalQuota(HttpServletRequest request,@PathVariable("user") String user) {
        requireAdmin(request);
        return ApiResponse.success(spaces.personalQuota(tenant(request),requireTenantUser(request,user).id(),null));
    }

    @PutMapping("/users/{user}/quota")
    ApiResponse<?> setPersonalQuota(HttpServletRequest request,@PathVariable("user") String user,@RequestBody Quota quota) {
        requireAdmin(request);
        return ApiResponse.success(spaces.personalQuota(tenant(request),requireTenantUser(request,user).id(),quota.quotaBytes()));
    }

    @GetMapping("/{id}/members")
    ApiResponse<?> members(HttpServletRequest request,@PathVariable("id") String id) {
        requireAdmin(request);
        return ApiResponse.success(spaces.members(tenant(request),id));
    }

    @PutMapping("/{id}/members/{user}")
    ApiResponse<?> assign(HttpServletRequest request,@PathVariable("id") String id,@PathVariable("user") String user,@RequestBody Assignment assignment) {
        requireAdmin(request);
        if (assignment.access()==null || !"enabled".equalsIgnoreCase(requireTenantUser(request,user).status()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择启用中的本租户用户与成员权限");
        spaces.assign(tenant(request),id,user,assignment.access());
        return ApiResponse.success(null);
    }

    @DeleteMapping("/{id}/members/{user}")
    ApiResponse<?> revoke(HttpServletRequest request,@PathVariable("id") String id,@PathVariable("user") String user) {
        requireAdmin(request);
        spaces.assign(tenant(request),id,user,null);
        return ApiResponse.success(null);
    }

    @GetMapping("/{id}/files")
    ApiResponse<?> files(HttpServletRequest request,@PathVariable("id") String id,@RequestParam(value="admin",defaultValue="false") boolean admin,
                         @RequestParam(value="trash",defaultValue="false") boolean trash,@RequestParam(value="page",defaultValue="1") int page) {
        authorizeMode(request,admin);
        return ApiResponse.success(spaces.files(tenant(request),id,identity.user(request),admin,trash,page));
    }

    @PostMapping(value="/{id}/files",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<?> upload(HttpServletRequest request,@PathVariable("id") String id,@RequestParam(value="admin",defaultValue="false") boolean admin,
                          @RequestParam("file") MultipartFile file) throws IOException {
        authorizeMode(request,admin);
        if (file.getSize()>settings.getMaxFileBytes())
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"文件超过单文件大小上限");
        spaces.upload(tenant(request),id,identity.user(request),admin,file.getOriginalFilename(),file.getBytes());
        return ApiResponse.success(null);
    }

    @GetMapping("/{id}/files/{file}")
    ResponseEntity<byte[]> download(HttpServletRequest request,@PathVariable("id") String id,@PathVariable("file") String file,
                                     @RequestParam(value="admin",defaultValue="false") boolean admin) {
        authorizeMode(request,admin);
        var result = spaces.download(tenant(request),id,identity.user(request),admin,file);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options","nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(result.name(),StandardCharsets.UTF_8).build().toString()).body(result.bytes());
    }

    @DeleteMapping("/{id}/files/{file}")
    ApiResponse<?> trash(HttpServletRequest request,@PathVariable("id") String id,@PathVariable("file") String file,
                         @RequestParam(value="admin",defaultValue="false") boolean admin) {
        return changeFile(request,id,file,admin,false);
    }

    @PostMapping("/{id}/files/{file}/restore")
    ApiResponse<?> restore(HttpServletRequest request,@PathVariable("id") String id,@PathVariable("file") String file,
                           @RequestParam(value="admin",defaultValue="false") boolean admin) {
        return changeFile(request,id,file,admin,true);
    }

    private ApiResponse<?> changeFile(HttpServletRequest request,String id,String file,boolean admin,boolean restore) {
        authorizeMode(request,admin);
        spaces.trash(tenant(request),id,identity.user(request),admin,file,restore);
        return ApiResponse.success(null);
    }

    private static void requireSecureLogin(HttpServletRequest request) {
        if (request.isSecure()) return;
        var loopback = java.util.Set.of("localhost","127.0.0.1","::1","[::1]","0:0:0:0:0:0:0:1");
        if (!loopback.contains(request.getServerName()) || !loopback.contains(request.getRemoteAddr()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请通过 HTTPS 登录 Silo 管理员账户");
    }

    private static final org.slf4j.Logger BUCKET_LOG=org.slf4j.LoggerFactory.getLogger(SharedSpaceController.class);

    @FunctionalInterface private interface BucketCall<T>{T run(SiloBucketFiles files)throws Exception;}
    private <T> T bucket(HttpServletRequest req,String action,String path,BucketCall<T> operation) {
        requireAdmin(req);
        String tenant=tenant(req);
        boolean success=false;
        try {
            T result=operation.run(silo.files(settings,tenant));
            success=true;
            return result;
        } catch(ResponseStatusException failure){throw failure;}
        catch(io.minio.errors.ErrorResponseException failure){
            String code=failure.errorResponse().code();
            if("AccessDenied".equals(code))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Silo 未授权此操作");
            if("PreconditionFailed".equals(code))throw new ResponseStatusException(HttpStatus.CONFLICT,"文件已变化，请刷新后再试");
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Silo 未能完成操作");
        }catch(Exception unavailable){
            BUCKET_LOG.warn("Silo operation {} failed: {}",action,unavailable.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Silo 暂不可用，请稍后重试");
        }finally{
            BUCKET_LOG.info("Silo admin tenant={} actor={} action={} pathHash={} success={}",tenant,identity.user(req),
                action,UserAssetService.hash(String.valueOf(path).getBytes(StandardCharsets.UTF_8)),success);
        }
    }

    @GetMapping("/silo/objects")
    ApiResponse<?> objects(HttpServletRequest req,@RequestParam(value="prefix",defaultValue="") String prefix,
                            @RequestParam(value="after",defaultValue="") String after,
                            @RequestParam(value="pageSize",defaultValue="50") int pageSize){
        return ApiResponse.success(bucket(req,"list",prefix,files->files.list(prefix,after,pageSize)));
    }

    @GetMapping("/silo/content")
    ResponseEntity<byte[]> object(HttpServletRequest req,@RequestParam("path") String path,@RequestParam("etag") String tag){
        byte[] body=bucket(req,"download",path,files->files.read(path,tag));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options","nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                .filename(path.substring(path.lastIndexOf('/')+1),StandardCharsets.UTF_8).build().toString()).body(body);
    }

    @PostMapping("/silo/content")
    ApiResponse<?> uploadObject(HttpServletRequest req,@RequestParam("path") String path,
            @RequestParam(value="etag",defaultValue="") String tag,@RequestParam("file") MultipartFile file){
        return bucket(req,tag.isEmpty()?"upload":"replace",path,files->{
            try(var stream=file.getInputStream()){files.put(path,tag,stream,file.getSize(),false);}
            return ApiResponse.success(true);
        });
    }

    @PostMapping("/silo/folder")
    ApiResponse<?> folder(HttpServletRequest req,@RequestBody SiloBucketFiles.Change change){
        return bucket(req,"mkdir",change.path(),files->{
            files.put(change.path(),"",java.io.InputStream.nullInputStream(),0,true);
            return ApiResponse.success(true);
        });
    }

    @PostMapping("/silo/rename")
    ApiResponse<?> rename(HttpServletRequest req,@RequestBody SiloBucketFiles.Change change){
        return bucket(req,"rename",change.path(),files->{files.rename(change);return ApiResponse.success(true);});
    }

    @PostMapping("/silo/remove")
    ApiResponse<?> remove(HttpServletRequest req,@RequestBody SiloBucketFiles.Change change){
        return bucket(req,"remove",change.path(),files->{files.remove(change);return ApiResponse.success(true);});
    }

    private void authorizeMode(HttpServletRequest request, boolean admin) {
        tenant(request);
        if (admin) requireAdmin(request);
    }

    private String tenant(HttpServletRequest request) {
        String tenant = identity.tenant(request);
        if (tenant==null || identity.user(request)==null || request.getAttribute(OpenPageService.REQUEST_SCOPE)!=null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"需要企业用户身份");
        return tenant;
    }

    private EnterpriseAdminService.UserView requireTenantUser(HttpServletRequest request,String id) {
        var user = users.getUserView(id);
        if (!tenant(request).equals(user.tenantId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"用户不存在");
        return user;
    }

    private void requireManager(HttpServletRequest request) {
        tenant(request);
        if (!users.hasPermission(identity.user(request),SharedSpaceService.MANAGE))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"需要权限管理权限");
    }

    private void requireAdmin(HttpServletRequest request) {
        requireManager(request);
        if (!platformAdmin(request) && !elevated(request)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请重新登录 Silo 管理员账号");
    }

    // Scope delegated administration to this tenant and the authenticated platform session.
    private boolean platformAdmin(HttpServletRequest request) {
        return "session".equals(request.getAttribute(ApiAuthenticationFilter.AUTHENTICATION_TYPE))
            && request.getAttribute(ApiAuthenticationFilter.CURRENT_USER_VIEW) instanceof EnterpriseAdminService.UserView actor
            && identity.user(request).equals(actor.id()) && tenant(request).equals(actor.tenantId())
            && "enabled".equalsIgnoreCase(actor.status()) && users.isPlatformSuperAdmin(actor);
    }

    private boolean elevated(HttpServletRequest request) {
        var session = request.getSession(false);
        return session != null && session.getAttribute(SESSION) instanceof Elevation grant
            && grant.expires()>System.currentTimeMillis() && grant.tenant().equals(tenant(request))
            && grant.user().equals(identity.user(request)) && grant.tokenHash().equals(tokenHash(request));
    }

    private static String tokenHash(HttpServletRequest request) {
        String value = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (value==null || !value.startsWith("Bearer "))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"需要企业会话凭证");
        return UserAssetService.hash(value.getBytes(StandardCharsets.UTF_8));
    }
}
