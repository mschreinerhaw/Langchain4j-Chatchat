package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeMarkdownReportTest {
    @Test void signedRulesAcceptBothReportFormatsWithTheirPngCompanions() {
        var mapper = new ObjectMapper();
        var markdown = mapper.valueToTree(NativeDeliveryPolicy.freeze(List.of("REPORT"), Map.of("reportMode","visual")));
        var html = mapper.valueToTree(NativeDeliveryPolicy.freeze(List.of("REPORT"), Map.of("reportMode","visual",
            "reportPresentation",Map.of("chartOutputMode","HTML_PNG"))));
        var report = Map.of("path","output/report/report.md","type","REPORT");
        var image = Map.of("path","output/report/charts/trend.png","type","CHART");
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(report)))).isTrue();
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(report,image)))).isTrue();
        assertThat(NativeDeliveryPolicy.accepts(html,mapper.valueToTree(List.of(report,image)))).isTrue();
        var htmlReport = Map.of("path","output/report/report.html","type","REPORT");
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(htmlReport,image)))).isTrue();
        assertThat(NativeDeliveryPolicy.accepts(html,mapper.valueToTree(List.of(htmlReport,image)))).isTrue();
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(report,htmlReport)))).isFalse();
        var extra = Map.of("path","output/report/report.html","type","AUXILIARY");
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(report,extra,image)))).isTrue();
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(extra,image)))).isFalse();
        assertThat(NativeDeliveryPolicy.accepts(markdown,mapper.valueToTree(List.of(report,
            Map.of("path","output/report/untrusted.exe","type","AUXILIARY"))))).isFalse();
    }

    @Test void discoversRealMarkdownImageReferencesAndRejectsEscapingPaths() {
        var bytes = ("![figure][chart]\n\n[chart]: charts/trend.png\n\n" +
            "```text\n![literal](missing.png)\n```").getBytes(StandardCharsets.UTF_8);
        assertThat(NativeMarkdownReport.references(bytes)).containsExactly("charts/trend.png");
        for (String path : List.of("../image.png","/charts/image.png","https://other/image.png","%2e%2e/image.png"))
            assertThatThrownBy(() -> NativeMarkdownReport.resolveImage("output/report/result.md",path))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void packsOnlyReferencedImagesFromTheSameTaskAndDeliveryVersion() throws Exception {
        var assets = mock(UserAssetService.class);
        var owner = new UserAssetService.Owner("tenant","user");
        byte[] body = "# Report\n\n![figure](charts/trend.png)".getBytes(StandardCharsets.UTF_8);
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8,8,BufferedImage.TYPE_INT_RGB),"png",png);
        var entry = file("entry","report.md","task","v2","report.md",body);
        var chart = file("chart","trend.png","task","v2","charts/trend.png",png.toByteArray());
        var old = file("old","trend.png","task","v1","charts/trend.png",png.toByteArray());
        var foreign = file("foreign","trend.png","other","v2","charts/trend.png",png.toByteArray());
        when(assets.listPage(owner,null,"task",100,0)).thenReturn(List.of(old,foreign,entry,chart));
        when(assets.read(owner,"entry")).thenReturn(body);
        when(assets.read(owner,"chart")).thenReturn(png.toByteArray());
        var output = new ByteArrayOutputStream();
        try(var zip = new ZipOutputStream(output)) {
            NativeMarkdownReport.writeZip(assets,owner,entry,zip);
        }
        var names = new ArrayList<String>();
        try(var zip = new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))) {
            for(var member=zip.getNextEntry();member!=null;member=zip.getNextEntry()){
                names.add(member.getName());
                assertThat(zip.readAllBytes()).isEqualTo("report.md".equals(member.getName())?body:png.toByteArray());
            }
        }
        assertThat(names).containsExactly("report.md","charts/trend.png");
    }

    private UserAssetService.File file(String id,String name,String task,String version,String path,byte[] bytes) {
        return new UserAssetService.File(id,"ARTIFACT",name,"application/octet-stream",UserAssetService.hash(bytes),
            bytes.length,"AVAILABLE",task,"run","coding-node:"+version+":output/report/"+path,1);
    }
}
