package com.chatchat.mcpserver.externalapi;

import com.fasterxml.jackson.databind.node.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipInputStream;

final class ExternalApiWorkbook {
    static final List<String> FIELDS=List.of("id","api_id","api_name","description","state","params","response_columns","version");
    private static final List<String> HELP=List.of("唯一标识，更新时保留，长数字按文本填写","英文名称","中文简称",
        "Skills 描述，说明用途和数据范围","0 已发布，1 已下架","可选，请求参数 JSON","可选，返回字段 JSON","可选，来源版本");
    private ExternalApiWorkbook() {}

    static ArrayNode read(byte[] bytes) {
        if (bytes.length>5_242_880) throw new IllegalArgumentException("Excel 文件不能超过 5 MB");
        var rows=JsonNodeFactory.instance.arrayNode();
        try {
            try (var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
                int entries=0;
                long total=0;
                while (zip.getNextEntry()!=null) {
                    byte[] buffer=new byte[8192];
                    for (int n;(n=zip.read(buffer))!=-1;) {
                        total+=n;
                        if (total>24_000_000) throw new IllegalArgumentException("工作簿过大");
                    }
                    if (++entries>100) throw new IllegalArgumentException("工作簿过大");
                }
            }
            try (var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
                if (book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty()) throw new IllegalArgumentException("不支持宏和外部链接");
                var sheet=book.getSheetAt(0);
                var header=sheet.getRow(0);
                if (header==null || header.getLastCellNum()!=FIELDS.size()) throw templateError();
                for (int i=0;i<FIELDS.size();i++) if (!FIELDS.get(i).equals(text(header.getCell(i)))) throw templateError();
                for (var line:sheet) {
                    if (line.getRowNum()==0) continue;
                    if (line.getLastCellNum()>FIELDS.size()) throw templateError();
                    var row=JsonNodeFactory.instance.objectNode();
                    for (int i=0;i<FIELDS.size();i++) {
                        String value=text(line.getCell(i));
                        if (!value.isBlank()) row.put(FIELDS.get(i),value);
                    }
                    if (!row.isEmpty()) rows.add(row);
                    if (rows.size()>500) throw new IllegalArgumentException("每批最多 500 条，请拆分文件");
                }
            }
        } catch (IOException | org.apache.poi.UnsupportedFileFormatException | org.apache.poi.ooxml.POIXMLException ex) {
            throw templateError();
        }
        if (rows.isEmpty()) throw new IllegalArgumentException("请在第一张表填写 API 数据");
        return rows;
    }

    private static String text(Cell cell) {
        if (cell==null || cell.getCellType()==CellType.BLANK) return "";
        if (cell.getCellType()==CellType.STRING) return cell.getStringCellValue().strip();
        if (cell.getCellType()==CellType.NUMERIC && Math.abs(cell.getNumericCellValue())<1e15)
            return java.math.BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
        throw new IllegalArgumentException("请使用文本格式，禁止公式或超长数字单元格");
    }

    private static IllegalArgumentException templateError() {
        return new IllegalArgumentException("请使用下载的 .xlsx 模板并保留第一行列名和顺序");
    }

    static byte[] write(Consumer<Consumer<List<String>>> data) {
        var book=new SXSSFWorkbook(100);
        book.setZip64Mode(org.apache.commons.compress.archivers.zip.Zip64Mode.AsNeeded);
        try (book;var out=new ByteArrayOutputStream()) {
            var sheet=book.createSheet("API");
            var style=book.createCellStyle();
            style.setDataFormat(book.createDataFormat().getFormat("@"));
            var heading=book.createCellStyle();
            heading.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
            heading.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            var help=book.createSheet("填写说明");
            help.setColumnWidth(0,24*256);
            help.setColumnWidth(1,75*256);
            var header=sheet.createRow(0);
            sheet.createFreezePane(0,1);
            for (int i=0;i<FIELDS.size();i++) {
                sheet.setDefaultColumnStyle(i,style);
                sheet.setColumnWidth(i,(i==3?48:i==4?12:26)*256);
                var cell=header.createCell(i);
                cell.setCellValue(FIELDS.get(i));
                cell.setCellStyle(heading);
                var hint=help.createRow(i);
                hint.createCell(0).setCellValue(FIELDS.get(i));
                hint.createCell(1).setCellValue(HELP.get(i));
            }
            int[] index={1};
            data.accept(values->{
                var row=sheet.createRow(index[0]++);
                for (int i=0;i<values.size();i++) {
                    if (values.get(i).length()>32767) throw new IllegalArgumentException("字段超出 Excel 单元格长度限制");
                    row.createCell(i).setCellValue(values.get(i));
                }
            });
            book.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("无法生成 Excel 文件");
        } finally {
            book.dispose();
        }
    }
}
