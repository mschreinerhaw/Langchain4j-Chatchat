package com.chatchat.api.model;

import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/platform/models")
public class PlatformModelController {
    private final PlatformModelCatalogService catalog;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final ObjectProvider<NativeModelCompatibilityProbe> probes;
    @org.springframework.beans.factory.annotation.Autowired
    private PlatformInternetPolicy internetPolicy;
    @GetMapping("/search-providers")
    public ApiResponse<?> searchProviders(){return ApiResponse.success(internetPolicy.providers());}
    @PostMapping("/search-providers")
    public ApiResponse<?> saveSearchProvider(@RequestBody com.fasterxml.jackson.databind.JsonNode draft){return ApiResponse.success(internetPolicy.saveProvider(draft));}
    @DeleteMapping("/search-providers/{id}")
    public ApiResponse<?> deleteSearchProvider(@org.springframework.web.bind.annotation.PathVariable("id") String id){internetPolicy.deleteProvider(id);return ApiResponse.success(null);}

    @GetMapping
    public ApiResponse<List<PlatformModelCatalogService.ModelView>> list() {
        return ApiResponse.success(catalog.list());
    }

    @PutMapping
    public ApiResponse<PlatformModelCatalogService.ModelView> save(
        @RequestBody PlatformModelCatalogService.ModelDraft draft) {
        return ApiResponse.success(catalog.save(draft));
    }

    public record ModelIdentity(String type, String name) { }

    @GetMapping("/compatibility")
    public ApiResponse<?> capabilityProfile(@RequestParam("name") String name) throws Exception {
        long version = catalog.capabilityPublicationVersion(name);
        String profile = catalog.capabilityProfile(name, version);
        if (profile != null) return ApiResponse.success(json.readTree(profile));
        var model = catalog.resolveChatModel(name);
        var value = json.createObjectNode().put("contractVersion", "model_compatibility.v1")
            .put("source", "UNVERIFIED").put("model", name)
            .put("providerModel", model == null ? null : model.providerModelName())
            .put("publicationVersion", version).putNull("testedAt");
        value.putObject("capabilities");
        return ApiResponse.success(value);
    }

    @GetMapping("/compatibility/progress/{progressId}")
    public ApiResponse<?> compatibilityProgress(HttpServletRequest request,
            @org.springframework.web.bind.annotation.PathVariable("progressId") String progressId) {
        var probe = probes.getIfAvailable();
        if (probe == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Native runtime unavailable");
        return ApiResponse.success(probe.progress(request, progressId));
    }

    @PostMapping("/compatibility")
    public ApiResponse<?> testCompatibility(HttpServletRequest request, @RequestBody ModelIdentity identity) {
        if (identity == null || !"chat".equals(identity.type()) || identity.name() == null || identity.name().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择已发布的对话模型");
        }
        var probe = probes.getIfAvailable();
        if (probe == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Native Cline 未启用");
        return ApiResponse.success(probe.run(request, identity.name()));
    }

    @PostMapping("/publish")
    public ApiResponse<PlatformModelCatalogService.ModelView> publish(@RequestBody ModelIdentity identity) {
        return ApiResponse.success(catalog.publish(identity.type(), identity.name()));
    }

    @PostMapping("/default")
    public ApiResponse<Void> setDefault(@RequestBody ModelIdentity identity) {
        catalog.setDefault(identity.type(), identity.name());
        return ApiResponse.success(null);
    }

    @DeleteMapping
    public ApiResponse<Void> delete(@RequestParam("type") String type,
                                    @RequestParam("name") String name) {
        catalog.delete(type, name);
        return ApiResponse.success(null);
    }
}
