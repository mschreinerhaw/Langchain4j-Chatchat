package com.chatchat.chat.image;

import com.chatchat.knowledgebase.search.document.infrastructure.extract.DocumentTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ImageUnderstandingServiceTest {
    private final ImageAssetRepository assets = mock(ImageAssetRepository.class);
    private final ImageAnalysisResultRepository results = mock(ImageAnalysisResultRepository.class);
    private final DocumentTextExtractor ocr = mock(DocumentTextExtractor.class);
    private final ImageUnderstandingService service = new ImageUnderstandingService(assets, results, new ObjectMapper(), ocr);

    @Test
    void workspaceBytesReturnOcrWithoutCreatingAnotherAssetOrResultRecord() {
        when(ocr.supports("pasted.png")).thenReturn(true);
        when(ocr.extractText(any(InputStream.class), eq("pasted.png"))).thenReturn("Invoice total 128.00");
        byte[] bytes = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aY5cAAAAASUVORK5CYII=");

        var result = service.analyzeStoredBytes("asset", "tenant", "owner", "pasted.png", "image/png",
            "hash", bytes, "Read the invoice", "vision");

        assertThat(result.getExtractedText()).contains("Invoice total 128.00");
        assertThat(result.getAnalysisSource()).isEqualTo("tika_ocr");
        assertThat(result.getStatus()).isEqualTo("PARTIAL");
        assertThat(service.toAnalysisView(result).structuredData()).containsEntry("visionStatus", "CLINE_VISION_REQUIRED");
        verifyNoInteractions(assets, results);
    }

    @Test
    void crossTenantAndCrossOwnerImageExtractionAreDeniedBeforeReading() {
        when(assets.findById("file-1")).thenReturn(Optional.of(asset()));

        assertThatThrownBy(() -> service.analyze("file-1", "Read", "auto", "tenant-a", "someone-else"))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.analyze("file-1", "Read", "auto", "tenant-b", "legacy-owner"))
            .isInstanceOf(SecurityException.class);
        verifyNoInteractions(ocr, results);
    }

    @Test
    void verifiedLegacyAliasStillReadsOwnedImageAndStoresResultUnderStableOwner() {
        when(assets.findById("file-1")).thenReturn(Optional.of(asset()));
        when(ocr.supports("invoice.png")).thenReturn(true);
        when(ocr.extractText(Path.of("invoice.png"), "invoice.png")).thenReturn("Invoice total 128.00");
        when(results.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.analyzeOwned("file-1", "Read", "document", "tenant-a",
            "stable-id", Set.of("stable-id", "legacy-owner"), "configured-model");

        assertThat(result.getUserId()).isEqualTo("stable-id");
        assertThat(result.getTenantId()).isEqualTo("tenant-a");
        assertThat(result.getExtractedText()).contains("Invoice total 128.00");
    }

    @Test
    void storedResultsRequireTenantAndOwnerOnEveryRead() {
        var result = new ImageAnalysisResultEntity();
        result.setTenantId("tenant-a");
        result.setUserId("stable-id");
        when(results.findById("analysis")).thenReturn(Optional.of(result));

        assertThat(service.getAnalysis("analysis", "tenant-a", Set.of("stable-id"))).isSameAs(result);
        assertThatThrownBy(() -> service.getAnalysis("analysis", "tenant-b", Set.of("stable-id")))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.getAnalysis("analysis", "tenant-a", Set.of("someone-else")))
            .isInstanceOf(SecurityException.class);
    }

    private ImageAssetEntity asset() {
        var asset = new ImageAssetEntity();
        asset.setFileId("file-1");
        asset.setTenantId("tenant-a");
        asset.setUserId("legacy-owner");
        asset.setOriginalFileName("invoice.png");
        asset.setContentType("image/png");
        asset.setFilePath("invoice.png");
        asset.setSizeBytes(1024L);
        asset.setWidth(800);
        asset.setHeight(600);
        asset.setSha256("hash");
        return asset;
    }
}
