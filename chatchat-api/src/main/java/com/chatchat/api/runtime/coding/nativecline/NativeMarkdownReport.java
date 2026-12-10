package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.evidence.VisualReportArtifacts;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.parser.Parser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Relative images in a sealed Markdown report resolve within its own delivery version. */
public final class NativeMarkdownReport {
    public static final int MAX_REPORT_BYTES = 512_000;
    public static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final Parser MARKDOWN = Parser.builder().build();

    private NativeMarkdownReport() {}

    public record ImageFile(String path, byte[] bytes) {}
    public record Bundle(byte[] markdown, List<ImageFile> images) {}

    static boolean isPartial(String markdown) {
        return markdown.lines().findFirst().orElse("").equals("<!-- runtime-report-status: partial -->");
    }

    static List<String> references(byte[] content) {
        if (content.length > MAX_REPORT_BYTES) throw new IllegalArgumentException("Markdown report exceeds the preview limit.");
        String markdown;
        try {
            markdown = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Write the Markdown report in UTF-8.", invalid);
        }
        if (markdown.isBlank()) throw new IllegalArgumentException("Write a nonempty Markdown report.");
        var references = new LinkedHashSet<String>();
        MARKDOWN.parse(markdown).accept(new AbstractVisitor() {
            @Override public void visit(Image image) {
                references.add(image.getDestination());
            }
        });
        if (references.size() > 64) throw new IllegalArgumentException("Markdown report exceeds the 64-image limit.");
        return List.copyOf(references);
    }

    static String resolveImage(String entry, String reference) {
        if (!reference.matches("(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.[pP][nN][gG]"))
            throw new IllegalArgumentException("Use a relative PNG path below the Markdown report directory.");
        return entry.substring(0, entry.lastIndexOf('/') + 1) + reference;
    }

    static String relativeImage(UserAssetService.File entry, UserAssetService.File image) {
        if (image == null || !sameDelivery(entry, image)) return null;
        String entryPath = NativeHtmlReport.path(entry);
        String directory = entryPath.substring(0, entryPath.lastIndexOf('/') + 1);
        String imagePath = NativeHtmlReport.path(image);
        return imagePath.startsWith(directory) ? imagePath.substring(directory.length()) : null;
    }

    static void validateImage(byte[] content) {
        if (content.length > MAX_IMAGE_BYTES) throw new IllegalArgumentException("PNG image exceeds the preview limit.");
        try {
            VisualReportArtifacts.validatePng(content);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("A referenced PNG is unreadable. Repair the figure or remove an unavailable optional figure.", invalid);
        }
    }

    private static boolean sameDelivery(UserAssetService.File entry, UserAssetService.File image) {
        return "ARTIFACT".equals(image.kind()) && Objects.equals(entry.taskId(), image.taskId())
            && Objects.equals(entry.runId(), image.runId()) && NativeCodingTasks.sealedArtifact(image)
            && entry.sourceRef().split(":", 3)[1].equals(image.sourceRef().split(":", 3)[1]);
    }

    public static void writeZip(UserAssetService assets, UserAssetService.Owner owner,
                                UserAssetService.File entry, ZipOutputStream zip) throws IOException {
        var bundle = load(assets, owner, entry);
        add(zip, "report.md", bundle.markdown());
        for (var image : bundle.images())
            add(zip, image.path(), image.bytes());
    }

    public static Bundle load(UserAssetService assets, UserAssetService.Owner owner, UserAssetService.File entry) {
        if (!"ARTIFACT".equals(entry.kind()) || !NativeCodingTasks.sealedArtifact(entry)
                || !entry.fileName().toLowerCase(Locale.ROOT).endsWith(".md"))
            throw new IllegalArgumentException("Expected a sealed Markdown report");
        byte[] markdown = verifiedBytes(assets, owner, entry, MAX_REPORT_BYTES);
        var expected = references(markdown);
        var inventory = new java.util.HashMap<String,UserAssetService.File>();
        if (!expected.isEmpty()) {
            for (int offset=0; offset<=10000; offset+=100) {
                var page = assets.listPage(owner, null, entry.taskId(), 100, offset);
                for (var image : page) {
                    if (!image.fileName().toLowerCase(Locale.ROOT).endsWith(".png")) continue;
                    String relative = relativeImage(entry,image);
                    if (relative!=null && expected.contains(relative) && inventory.putIfAbsent(relative,image)!=null)
                        throw new IllegalArgumentException("Duplicate report image path");
                }
                if (page.size()<100) break;
            }
        }
        long total = markdown.length;
        var images = new ArrayList<ImageFile>();
        for (String reference : expected) {
            resolveImage(NativeHtmlReport.path(entry), reference);
            var image = inventory.get(reference);
            if (image==null || (total+=image.size())>64L*1024*1024)
                throw new IllegalArgumentException("Missing report image or report bundle exceeds its size limit");
            byte[] bytes = verifiedBytes(assets,owner,image,MAX_IMAGE_BYTES);
            validateImage(bytes);
            images.add(new ImageFile(reference, bytes));
        }
        return new Bundle(markdown, List.copyOf(images));
    }

    private static byte[] verifiedBytes(UserAssetService assets, UserAssetService.Owner owner,
                                        UserAssetService.File file, int limit) {
        if (file.size()>limit) throw new IllegalArgumentException("Report file exceeds its size limit");
        byte[] bytes = assets.read(owner,file.id());
        if (bytes.length!=file.size() || !UserAssetService.hash(bytes).equals(file.sha256()))
            throw new IllegalArgumentException("Report file integrity differs");
        return bytes;
    }

    private static void add(ZipOutputStream zip, String path, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(bytes);
        zip.closeEntry();
    }
}
