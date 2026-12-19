package com.chatchat.mcpserver.externalapi;

import com.fasterxml.jackson.databind.node.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import com.chatchat.mcpserver.imports.ImportFiles;

import java.io.*;
import java.util.*;
import java.util.function.Consumer;

final class ExternalApiWorkbook {
    static final List<String> FIELDS=List.of("id","api_id","api_name","description","state","params","response_columns","version");
    private static final List<String> HELP=List.of("唯一标识，更新时保留，长数字按文本填写","英文名称","中文简称",
        "Skills 描述，说明用途和数据范围","0 已发布，1 已下架","可选，请求参数 JSON","可选，返回字段 JSON","可选，来源版本");
    private ExternalApiWorkbook() {}

    static ArrayNode read(byte[] bytes) {
        if (bytes.length>5_242_880) throw new IllegalArgumentException("Excel 文件不能超过 5 MB");
        var rows=JsonNodeFactory.instance.arrayNode();
        ImportFiles.sheet(bytes,"API",FIELDS,24_000_000,values->{
            if(rows.size()>=10_000)throw new IllegalArgumentException("每个文件最多 10000 条，请拆分文件");
            var row=rows.addObject();
            for(int i=0;i<FIELDS.size();i++)if(!values.get(i).isBlank())row.put(FIELDS.get(i),values.get(i));
        });
        if(rows.isEmpty())throw new IllegalArgumentException("请在 API 工作表填写数据");
        return rows;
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
