package com.chatchat.api.model;

import com.chatchat.common.response.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/platform/models")
public class PlatformModelController {
    private final PlatformModelCatalogService catalog;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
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

    @PostMapping("/compatibility")
    public ApiResponse<?> testCompatibility(@RequestBody ModelIdentity identity) throws Exception {
        throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "CLINE_MODEL_CAPABILITY_TEST_REQUIRED");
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
