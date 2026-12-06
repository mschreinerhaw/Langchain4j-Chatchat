package com.chatchat.api.enterprise.controller;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ReportPdfTest {
    @Test
    void trailingEmptyPrintPagesDoNotBecomeFooterOnlyPages() throws Exception {
        try (var source = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            addContent(source);
            source.addPage(new PDPage());
            addContent(source);
            source.addPage(new PDPage());
            source.addPage(new PDPage());
            source.save(bytes);
            var result = ReportPdf.render(bytes.toByteArray(), "");
            assertThat(result.pages()).isEqualTo(3);
            try (var rendered = Loader.loadPDF(result.bytes())) {
                assertThat(rendered.getNumberOfPages()).isEqualTo(3);
                assertThat(new PDFTextStripper().getText(rendered)).contains("1 / 3", "2 / 3", "3 / 3");
            }
        }
    }

    private static void addContent(PDDocument source) throws Exception {
        var page = new PDPage();
        source.addPage(page);
        try (var content = new PDPageContentStream(source, page)) {
            content.addRect(70, 760, 220, 1);
            content.fill();
        }
    }
}
