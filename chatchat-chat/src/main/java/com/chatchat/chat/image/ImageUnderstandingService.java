package com.chatchat.chat.image;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.knowledgebase.search.document.infrastructure.extract.DocumentTextExtractor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class ImageUnderstandingService {

    private static final List<String> SUPPORTED_MODES = List.of("auto", "screenshot", "document", "chart");

    private final ImageAssetRepository assetRepository;
    private final ImageAnalysisResultRepository resultRepository;
    private final ObjectMapper objectMapper;
    private final DocumentTextExtractor documentTextExtractor;

    @Autowired
    public ImageUnderstandingService(ImageAssetRepository assetRepository,
                                     ImageAnalysisResultRepository resultRepository,
                                     ObjectMapper objectMapper,
                                     DocumentTextExtractor documentTextExtractor) {
        this.assetRepository = assetRepository;
        this.resultRepository = resultRepository;
        this.objectMapper = objectMapper;
        this.documentTextExtractor = documentTextExtractor;
    }

    @Value("${chatchat.images.storage-dir:./data/images}")
    private String storageDir;

    /**
     * Saves the image bytes into local file storage.
     *
     * @param tenantId the tenant id value
     * @param userId the user id value
     * @param originalFileName the original file name value
     * @param contentType the content type value
     * @param bytes the file bytes
     * @return the saved image asset
     */
    @Transactional
    public ImageAssetEntity saveImage(String tenantId,
                                      String userId,
                                      String originalFileName,
                                      String contentType,
                                      byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("image file is empty");
        }
        if (!isSupportedImage(contentType, originalFileName)) {
            throw new IllegalArgumentException("only png, jpg, jpeg, webp and gif images are supported");
        }
        ImageInfo imageInfo = readImageInfo(bytes);
        String fileId = UUID.randomUUID().toString();
        Path target = storageRoot().resolve(fileId + extensionOf(originalFileName, contentType));
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to save image file", ex);
        }

        ImageAssetEntity entity = new ImageAssetEntity();
        entity.setFileId(fileId);
        entity.setTenantId(normalize(tenantId, "default"));
        entity.setUserId(normalize(userId, "anonymous"));
        entity.setOriginalFileName(safeFileName(originalFileName));
        entity.setContentType(normalize(contentType, "application/octet-stream"));
        entity.setFilePath(target.toAbsolutePath().normalize().toString());
        entity.setSizeBytes((long) bytes.length);
        entity.setWidth(imageInfo.width());
        entity.setHeight(imageInfo.height());
        entity.setSha256(sha256(bytes));
        entity.setCreatedAt(Instant.now());
        return assetRepository.save(entity);
    }

    /**
     * Analyzes an uploaded image and stores the result.
     *
     * @param fileId the file id value
     * @param question the user question value
     * @param mode the analysis mode value
     * @param tenantId the tenant id value
     * @param userId the user id value
     * @return the stored analysis result
     */
    @Transactional
    public ImageAnalysisResultEntity analyze(String fileId,
                                             String question,
                                             String mode,
                                             String tenantId,
                                             String userId) {
        return analyze(fileId, question, mode, tenantId, userId, null);
    }

    /**
     * Extracts text from an uploaded image belonging to the caller.
     *
     * @param fileId the file id value
     * @param question the user question value
     * @param mode the analysis mode value
     * @param tenantId the tenant id value
     * @param userId the user id value
     * @param modelName the current conversation model name
     * @return the stored analysis result
     */
    @Transactional
    public ImageAnalysisResultEntity analyze(String fileId,
                                             String question,
                                             String mode,
                                             String tenantId,
                                             String userId,
                                             String modelName) {
        if (tenantId == null || tenantId.isBlank() || userId == null || userId.isBlank())
            throw new SecurityException("Authenticated image owner required");
        return analyzeOwned(fileId, question, mode, tenantId, userId, Set.of(userId), modelName);
    }

    @Transactional
    public ImageAnalysisResultEntity analyzeOwned(String fileId, String question, String mode, String tenantId,
            String userId, Set<String> ownerAliases, String modelName) {
        if (userId == null || userId.isBlank() || ownerAliases == null || !ownerAliases.contains(userId))
            throw new SecurityException("Authenticated image owner required");
        ImageAssetEntity asset = assetRepository.findById(requireText(fileId, "fileId"))
            .orElseThrow(() -> new IllegalArgumentException("image file not found: " + fileId));
        requireOwner(tenantId, ownerAliases, asset.getTenantId(), asset.getUserId());
        return analyzeContent(asset,question,mode,userId,modelName,null);
    }

    /** Bytes have already been authorized and integrity-checked by the workspace asset boundary. No local original is written. */
    @Transactional
    public ImageAnalysisResultEntity analyzeStoredBytes(String fileId,String tenant,String user,String name,String type,String hash,
                                                       byte[] bytes,String question,String modelName) {
        if(bytes==null || bytes.length==0 || bytes.length>10*1024*1024 || !type.startsWith("image/"))
            throw new IllegalArgumentException("Image must be at most 10 MiB");
        if(question!=null && question.length()>2000)throw new IllegalArgumentException("Image question exceeds 2000 characters");
        var info=readImageInfo(bytes);
        var asset=new ImageAssetEntity();asset.setFileId(fileId);asset.setTenantId(tenant);asset.setUserId(user);
        asset.setOriginalFileName(name);asset.setContentType(type);asset.setSha256(hash);asset.setSizeBytes((long)bytes.length);
        asset.setWidth(info.width());asset.setHeight(info.height());
        return analyzeContent(asset,question,"auto",user,modelName,bytes);
    }

    private ImageAnalysisResultEntity analyzeContent(ImageAssetEntity asset,String question,String mode,String userId,String modelName,byte[] bytes) {
        String normalizedMode = normalizeMode(mode);
        String imageType = inferImageType(asset, question, normalizedMode);
        String extractedText = bytes == null ? extractOcrText(asset) : extractOcrBytes(asset, bytes);
        boolean textExtracted = extractedText != null && !extractedText.isBlank();
        String summary = textExtracted
            ? "已提取图片文字。视觉关系和图表结构还需通过 Cline 分析。"
            : "未提取到图片文字。视觉分析还需通过 Cline 完成。";
        Map<String, Object> structuredData = ocrStructuredData(asset, imageType, normalizedMode, extractedText, modelName);

        ImageAnalysisResultEntity result = new ImageAnalysisResultEntity();
        result.setFileId(asset.getFileId());
        result.setTenantId(asset.getTenantId());
        result.setUserId(normalize(userId, asset.getUserId()));
        result.setQuestion(trimToNull(question));
        result.setMode(normalizedMode);
        result.setImageType(imageType);
        result.setExtractedText(extractedText);
        result.setSummary(summary);
        result.setStructuredDataJson(writeJson(structuredData));
        result.setConfidence(textExtracted ? fallbackConfidence(normalizedMode, imageType, extractedText) : 0D);
        result.setAnalysisSource("tika_ocr");
        result.setStatus(textExtracted ? "PARTIAL" : "FAILED");
        if(bytes==null)return resultRepository.save(result);
        // Workspace callers archive this derived result through their authorized Silo/PG boundary.
        // Do not create an unscoped legacy image-library record for a workspace asset.
        result.setId(UUID.randomUUID().toString());result.setCreatedAt(Instant.now());result.setUpdatedAt(Instant.now());
        return result;
    }

    /**
     * Gets the analysis result.
     *
     * @param analysisId the analysis id value
     * @return the result
     */
    @Transactional(readOnly = true)
    public ImageAnalysisResultEntity getAnalysis(String analysisId, String tenantId, Set<String> ownerAliases) {
        var result = resultRepository.findById(requireText(analysisId, "analysisId"))
            .orElseThrow(() -> new IllegalArgumentException("image analysis not found: " + analysisId));
        requireOwner(tenantId, ownerAliases, result.getTenantId(), result.getUserId());
        return result;
    }

    private static void requireOwner(String tenant, Set<String> aliases, String objectTenant, String objectOwner) {
        if (tenant == null || tenant.isBlank() || aliases == null || objectOwner == null
                || !tenant.equals(objectTenant) || !aliases.contains(objectOwner)) {
            throw new SecurityException("Image is outside the authenticated owner's scope");
        }
    }

    /**
     * Builds image context text for planner or LLM prompt injection.
     *
     * @param analysisIds the analysis ids value
     * @return the image context text
     */
    @Transactional(readOnly = true)
    public String buildContext(List<String> analysisIds) {
        if (analysisIds == null || analysisIds.isEmpty()) {
            return "";
        }
        List<String> ids = analysisIds.stream()
            .filter(id -> id != null && !id.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
        if (ids.isEmpty()) {
            return "";
        }
        List<ImageAnalysisResultEntity> results = resultRepository.findByIdIn(ids);
        if (results.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder("Uploaded image analysis context:\n");
        for (ImageAnalysisResultEntity result : results) {
            builder.append("- analysisId=").append(result.getId())
                .append(", fileId=").append(result.getFileId())
                .append(", imageType=").append(result.getImageType())
                .append(", confidence=").append(result.getConfidence() == null ? "unknown" : result.getConfidence())
                .append("\n  summary: ").append(nullToEmpty(result.getSummary()))
                .append("\n  extractedText: ").append(nullToEmpty(result.getExtractedText()))
                .append("\n");
        }
        builder.append("Use the image analysis as contextual evidence. If confidence is low, say what should be verified.");
        return builder.toString();
    }

    /**
     * Converts the asset to API view.
     *
     * @param asset the asset value
     * @return the view
     */
    public ImageAssetView toAssetView(ImageAssetEntity asset) {
        return new ImageAssetView(
            asset.getFileId(),
            asset.getTenantId(),
            asset.getUserId(),
            asset.getOriginalFileName(),
            asset.getContentType(),
            asset.getSizeBytes(),
            asset.getWidth(),
            asset.getHeight(),
            asset.getSha256(),
            asset.getCreatedAt()
        );
    }

    /**
     * Converts the analysis to API view.
     *
     * @param result the result value
     * @return the view
     */
    public ImageAnalysisView toAnalysisView(ImageAnalysisResultEntity result) {
        return new ImageAnalysisView(
            result.getId(),
            result.getFileId(),
            result.getTenantId(),
            result.getUserId(),
            result.getQuestion(),
            result.getMode(),
            result.getImageType(),
            result.getExtractedText(),
            result.getSummary(),
            readJson(result.getStructuredDataJson()),
            result.getConfidence(),
            result.getAnalysisSource(),
            result.getStatus(),
            result.getCreatedAt(),
            result.getUpdatedAt()
        );
    }

    private Path storageRoot() {
        return Path.of(storageDir).toAbsolutePath().normalize();
    }

    private boolean isSupportedImage(String contentType, String fileName) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        return type.startsWith("image/")
            || name.endsWith(".png")
            || name.endsWith(".jpg")
            || name.endsWith(".jpeg")
            || name.endsWith(".bmp")
            || name.endsWith(".tif")
            || name.endsWith(".tiff")
            || name.endsWith(".webp")
            || name.endsWith(".gif");
    }

    private ImageInfo readImageInfo(byte[] bytes) {
        try (var input=ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers=ImageIO.getImageReaders(input);if(!readers.hasNext())return new ImageInfo(null,null);
            var reader=readers.next();
            try {
                reader.setInput(input);int width=reader.getWidth(0),height=reader.getHeight(0);
                if(width<1 || height<1 || (long)width*height>40_000_000L)throw new IllegalArgumentException("Image dimensions exceed supported limits");
                return new ImageInfo(width,height);
            }finally{reader.dispose();}
        } catch (IOException ex) {
            return new ImageInfo(null, null);
        }
    }

    private String inferImageType(ImageAssetEntity asset, String question, String mode) {
        if (!"auto".equals(mode)) {
            return mode;
        }
        String text = ((asset.getOriginalFileName() == null ? "" : asset.getOriginalFileName())
            + " " + (question == null ? "" : question)).toLowerCase(Locale.ROOT);
        if (containsAny(text, "chart", "graph", "trend", "dashboard", "折线", "柱状", "趋势", "看板", "图表")) {
            return "chart";
        }
        if (containsAny(text, "excel", "table", "report", "contract", "pdf", "表格", "报表", "合同", "单据")) {
            return "document";
        }
        Integer width = asset.getWidth();
        Integer height = asset.getHeight();
        if (width != null && height != null && width > 900 && height > 500) {
            return "screenshot";
        }
        return "screenshot";
    }

    private String extractOcrText(ImageAssetEntity asset) {
        if (asset == null || asset.getFilePath() == null || asset.getFilePath().isBlank()) {
            return "";
        }
        String fileName = nullToEmpty(asset.getOriginalFileName());
        if (!documentTextExtractor.supports(fileName)) {
            return "";
        }
        String text = documentTextExtractor.extractText(Path.of(asset.getFilePath()), fileName);
        return truncate(text, 16000);
    }


    private String extractOcrBytes(ImageAssetEntity asset,byte[] bytes) {
        if(!documentTextExtractor.supports(asset.getOriginalFileName()))return "";
        return truncate(documentTextExtractor.extractText(new ByteArrayInputStream(bytes),asset.getOriginalFileName()),16000);
    }

    private Map<String, Object> ocrStructuredData(ImageAssetEntity asset,
                                                       String imageType,
                                                       String mode,
                                                       String extractedText,
                                                       String modelName) {
        Map<String, Object> data = baseStructuredData(asset, imageType, mode);
        data.put("visionModelEnabled", false);
        data.put("visionAttempted", false);
        data.put("requestedModelName", trimToNull(modelName));
        data.put("visionStatus", "CLINE_VISION_REQUIRED");
        data.put("ocrEnabled", true);
        data.put("ocrEngine", "tika+tesseract");
        data.put("sourceType", DocumentTextExtractor.OCR_CHUNK_TYPE);
        data.put("textLength", extractedText == null ? 0 : extractedText.length());
        data.put("confidenceTier", "low");
        data.put("limitations", List.of(
            "OCR回退仅提供纯文本",
            "不重建表格结构",
            "不提供视觉关系推理",
            "复杂中文排版、模糊、倾斜或手写内容置信度较低"
        ));
        return data;
    }

    private Map<String, Object> baseStructuredData(ImageAssetEntity asset, String imageType, String mode) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("fileId", asset.getFileId());
        data.put("fileName", asset.getOriginalFileName());
        data.put("contentType", asset.getContentType());
        data.put("imageType", imageType);
        data.put("mode", mode);
        data.put("width", asset.getWidth());
        data.put("height", asset.getHeight());
        data.put("sizeBytes", asset.getSizeBytes());
        return data;
    }

    private double fallbackConfidence(String mode, String imageType, String extractedText) {
        if (extractedText == null || extractedText.isBlank()) {
            return 0.2D;
        }
        double base = "auto".equals(mode) && imageType != null ? 0.52D : 0.6D;
        return Math.min(0.68D, base + Math.min(0.08D, extractedText.length() / 4000.0D));
    }

    private String firstText(String... values) {
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private String normalizeMode(String mode) {
        String normalized = normalize(mode, "auto").toLowerCase(Locale.ROOT);
        return SUPPORTED_MODES.contains(normalized) ? normalized : "auto";
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (JsonProcessingException ex) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private boolean containsAny(String text, String... terms) {
        if (text == null || terms == null) {
            return false;
        }
        for (String term : terms) {
            if (term != null && !term.isBlank() && text.contains(term.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private String extensionOf(String fileName, String contentType) {
        String name = safeFileName(fileName).toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot);
            if (List.of(".png", ".jpg", ".jpeg", ".bmp", ".tif", ".tiff", ".webp", ".gif").contains(ext)) {
                return ext;
            }
        }
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.contains("png")) {
            return ".png";
        }
        if (type.contains("webp")) {
            return ".webp";
        }
        if (type.contains("gif")) {
            return ".gif";
        }
        if (type.contains("bmp")) {
            return ".bmp";
        }
        if (type.contains("tiff") || type.contains("tif")) {
            return ".tiff";
        }
        return ".jpg";
    }

    private String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception ex) {
            return null;
        }
    }

    private String safeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "image";
        }
        return Path.of(fileName).getFileName().toString();
    }

    private String normalize(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    private String nullToEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value == null ? "" : value;
        }
        return value.substring(0, Math.max(0, maxLength - 3)) + "...";
    }

    private record ImageInfo(Integer width, Integer height) {
    }


    public record ImageAssetView(
        String fileId,
        String tenantId,
        String userId,
        String originalFileName,
        String contentType,
        Long sizeBytes,
        Integer width,
        Integer height,
        String sha256,
        Instant createdAt
    ) {
    }

    public record ImageAnalysisView(
        String id,
        String fileId,
        String tenantId,
        String userId,
        String question,
        String mode,
        String imageType,
        String extractedText,
        String summary,
        Map<String, Object> structuredData,
        Double confidence,
        String analysisSource,
        String status,
        Instant createdAt,
        Instant updatedAt
    ) {
    }
}
