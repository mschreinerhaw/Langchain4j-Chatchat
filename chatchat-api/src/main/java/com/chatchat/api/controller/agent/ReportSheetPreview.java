package com.chatchat.api.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.*;
import java.util.*;
import java.util.zip.ZipInputStream;

/** Bounded first-sheet preview. Never evaluate formulas or send the workbook to the viewer. */
final class ReportSheetPreview {
    private ReportSheetPreview() {}

    static void write(byte[] bytes, OutputStream output) throws IOException {
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            int remaining = 8 * 1024 * 1024, entries = 0;
            byte[] buffer = new byte[8192];
            while (zip.getNextEntry() != null) {
                if (++entries > 256) throw new IOException("Too many workbook entries");
                int n;
                while ((n = zip.read(buffer)) != -1)
                    if ((remaining -= n) < 0) throw new IOException("Workbook exceeds preview limit");
            }
        }
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var sheet = workbook.getSheetAt(0);
            var formatter = new DataFormatter(Locale.ROOT);
            formatter.setUseCachedValuesForFormulaCells(true);
            var rows = new ArrayList<List<String>>();
            boolean partial = false;
            for (var row : sheet) {
                if (rows.size() == 50) { partial = true; break; }
                var cells = new ArrayList<String>();
                if (row.getLastCellNum() > 20) partial = true;
                for (int i = 0; i < Math.min(row.getLastCellNum(), 20); i++) {
                    String text = formatter.formatCellValue(row.getCell(i));
                    if (text.length() > 256) { text = text.substring(0, 256) + "…"; partial = true; }
                    cells.add(text);
                }
                rows.add(cells);
            }
            new ObjectMapper().writeValue(output, Map.of("sheet", sheet.getSheetName(), "rows", rows, "partial", partial));
        }
    }
}
