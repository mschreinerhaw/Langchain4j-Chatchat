package com.chatchat.api.controller.datascience;

import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.chat.image.ImageAssetEntity;
import com.chatchat.chat.image.ImageUnderstandingService;
import com.chatchat.common.constants.AppConstants;
import com.chatchat.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@RequestMapping(AppConstants.API_V1 + "/images")
@Tag(name = "Image Understanding", description = "Upload images and store multimodal analysis results")
public class ImageUnderstandingController {

    private final ImageUnderstandingService imageUnderstandingService;
    private final ObjectAccessService access;

    @Value("${chatchat.images.max-upload-bytes:10485760}")
    private long maxUploadBytes;

    /**
     * Uploads an image into the file store.
     *
     * @param file the file value
     * @param tenantId the tenant id value
     * @param request the request value
     * @return the uploaded asset
     */
    @PostMapping("/upload")
    @Operation(summary = "Upload one image for multimodal analysis")
    public ApiResponse<ImageUnderstandingService.ImageAssetView> upload(@RequestPart("file") MultipartFile file,
                                                                        @RequestParam(value = "tenantId", required = false) String tenantId,
                                                                        HttpServletRequest request) {
        String tenant = requireTenant(request, tenantId);
        try {
            if (file == null || file.isEmpty()) {
                return ApiResponse.badRequest("image file is required");
            }
            if (file.getSize() > maxUploadBytes) {
                return ApiResponse.badRequest("image file is too large");
            }
            ImageAssetEntity asset = imageUnderstandingService.saveImage(
                tenant,
                access.user(request),
                file.getOriginalFilename(),
                file.getContentType(),
                file.getBytes()
            );
            return ApiResponse.success(imageUnderstandingService.toAssetView(asset), "image uploaded");
        } catch (IllegalArgumentException ex) {
            return ApiResponse.badRequest(ex.getMessage());
        } catch (Exception ex) {
            return ApiResponse.internalError("image upload failed: " + ex.getMessage());
        }
    }

    /**
     * Analyzes one uploaded image.
     *
     * @param requestBody the request body value
     * @param servletRequest the servlet request value
     * @return the analysis result
     */
    @PostMapping("/analyze")
    @Operation(summary = "Analyze one uploaded image and store the result")
    public ApiResponse<ImageUnderstandingService.ImageAnalysisView> analyze(@org.springframework.web.bind.annotation.RequestBody AnalyzeRequest requestBody,
                                                                           HttpServletRequest servletRequest) {
        String tenant = requireTenant(servletRequest, requestBody == null ? null : requestBody.tenantId());
        try {
            ImageUnderstandingService.ImageAnalysisView view = imageUnderstandingService.toAnalysisView(
                imageUnderstandingService.analyzeOwned(
                    requestBody == null ? null : requestBody.fileId(),
                    requestBody == null ? null : requestBody.question(),
                    requestBody == null ? "auto" : requestBody.mode(),
                    tenant, access.user(servletRequest), access.ownerAliases(servletRequest),
                    requestBody == null ? null : requestBody.modelName()
                )
            );
            return ApiResponse.success(view, "image analyzed");
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException ex) {
            return ApiResponse.badRequest(ex.getMessage());
        } catch (Exception ex) {
            return ApiResponse.internalError("image analysis failed: " + ex.getMessage());
        }
    }

    /**
     * Gets one image analysis result.
     *
     * @param analysisId the analysis id value
     * @return the analysis result
     */
    @GetMapping("/analysis/{analysisId}")
    @Operation(summary = "Get one stored image analysis result")
    public ApiResponse<ImageUnderstandingService.ImageAnalysisView> getAnalysis(@PathVariable("analysisId") String analysisId,
            HttpServletRequest request) {
        String tenant = requireTenant(request, null);
        try {
            return ApiResponse.success(imageUnderstandingService.toAnalysisView(
                imageUnderstandingService.getAnalysis(analysisId, tenant, access.ownerAliases(request))
            ));
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException ex) {
            return ApiResponse.badRequest(ex.getMessage());
        }
    }

    private String requireTenant(HttpServletRequest request, String requested) {
        String tenant = access.tenant(request);
        if (tenant == null || access.user(request) == null)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录后访问图片");
        if (requested != null && !requested.isBlank() && !tenant.equals(requested.strip()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "图片必须属于当前租户");
        return tenant;
    }

    public record AnalyzeRequest(
        String fileId,
        String question,
        String mode,
        String tenantId,
        String modelName
    ) {
    }
}
