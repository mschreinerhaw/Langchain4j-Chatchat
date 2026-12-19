package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.mcpserver.sql.calendar.CalendarData.Kind;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Values;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipInputStream;

final class CalendarFiles {
    private CalendarFiles(){}

    static CalendarData parse(String format,byte[] bytes) {
        if(bytes.length==0 || bytes.length>5_000_000)throw new IllegalArgumentException("请选择 5 MB 以内的非空文件");
        try {
            return switch(format) {
                case "SQL" -> sql(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\uFEFF",""));
                case "EXCEL" -> excel(bytes);
                default -> throw new IllegalArgumentException("未知文件类型");
            };
        }catch(IOException | net.sf.jsqlparser.JSQLParserException e){
            throw new IllegalArgumentException("无法解析日历文件，请检查 UTF-8 SQL 或 Excel 模板格式");
        }
    }

    private static CalendarData sql(String sql) throws net.sf.jsqlparser.JSQLParserException {
        var data=new CalendarData();
        for(var stmt:CCJSqlParserUtil.parseStatements(sql)){
            if(!(stmt instanceof Insert insert) || !(insert.getSelect() instanceof Values values)
                    || insert.getWithItemsList()!=null || insert.getConflictAction()!=null || insert.getReturningClause()!=null
                    || insert.getOutputClause()!=null || (insert.getDuplicateUpdateSets()!=null && !insert.getDuplicateUpdateSets().isEmpty()))
                throw new IllegalArgumentException("仅支持日历表 INSERT INTO … VALUES 语句");
            Kind kind=Kind.of(identifier(insert.getTable().getName()));
            var columns=insert.getColumns()==null?kind.columns:
                insert.getColumns().stream().map(c->identifier(c.getColumnName())).toList();
            if(!kind.columns.containsAll(columns) || new HashSet<>(columns).size()!=columns.size())
                throw new IllegalArgumentException("日历列名无效或重复");
            var list=values.getExpressions();
            if(list instanceof ParenthesedExpressionList<?>)addSql(data,kind,columns,list);
            else for(var value:list){
                if(!(value instanceof ParenthesedExpressionList<?> row))throw new IllegalArgumentException("请使用 VALUES 数据行");
                addSql(data,kind,columns,row);
            }
        }
        return data;
    }
    private static String identifier(String name){
        return name.replace("`","").replace("\"","").toUpperCase(Locale.ROOT);
    }
    private static void addSql(CalendarData data,Kind kind,List<String> columns,ExpressionList<?> values){
        if(columns.size()!=values.size())throw new IllegalArgumentException("列数不一致，省略列名时必须提供全部九列");
        var row=new Integer[9];
        for(int i=0;i<columns.size();i++){
            var value=values.get(i);
            if(value instanceof NullValue)continue;
            if(!(value instanceof StringValue || value instanceof LongValue))throw new IllegalArgumentException("仅支持整数或 NULL");
            row[kind.columns.indexOf(columns.get(i))]=integer(value instanceof StringValue s?s.getValue():value.toString());
        }
        data.add(kind,row);
    }
    private static Integer integer(String value){
        if(value.isBlank())return null;
        try{return Integer.valueOf(value.strip());}
        catch(NumberFormatException e){throw new IllegalArgumentException("日历字段须为整数，日期使用 yyyyMMdd");}
    }

    static byte[] workbook(CalendarData data) throws IOException {
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()){
            var heading=book.createCellStyle();
            heading.setFillForegroundColor(IndexedColors.LIGHT_CORNFLOWER_BLUE.getIndex());
            heading.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            for(Kind kind:Kind.values()){
                var sheet=book.createSheet(kind.table);
                sheet.createFreezePane(0,1);
                var header=sheet.createRow(0);
                for(int i=0;i<9;i++){
                    sheet.setColumnWidth(i,15*256);
                    var cell=header.createCell(i);
                    cell.setCellValue(kind.columns.get(i));
                    cell.setCellStyle(heading);
                }
                if(data.rows.containsKey(kind)){
                    int pos=1;
                    for(var values:data.rows.get(kind).values()){
                        var row=sheet.createRow(pos++);
                        for(int i=0;i<9;i++)if(values[i]!=null)row.createCell(i).setCellValue(values[i]);
                    }
                }
            }
            book.write(out);
            return out.toByteArray();
        }
    }

    private static CalendarData excel(byte[] bytes) throws IOException {
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))){
            int size=0,entries=0;
            var buf=new byte[8192];
            while(zip.getNextEntry()!=null){
                if(++entries>100)throw new IOException();
                for(int n;(n=zip.read(buf))!=-1;)if((size+=n)>40_000_000)throw new IOException();
            }
        }
        var data=new CalendarData();
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))){
            if(book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty())throw new IOException();
            for(var sheet:book){
                Kind kind=Kind.of(sheet.getSheetName());
                var header=sheet.getRow(0);
                if(header==null || header.getLastCellNum()!=9)throw new IOException();
                for(int i=0;i<9;i++)if(!kind.columns.get(i).equalsIgnoreCase(text(header.getCell(i))))throw new IOException();
                for(var line:sheet){
                    if(line.getRowNum()==0)continue;
                    if(line.getLastCellNum()>9)throw new IOException();
                    var row=new Integer[9];
                    for(int i=0;i<9;i++)row[i]=integer(text(line.getCell(i)));
                    if(Arrays.stream(row).anyMatch(Objects::nonNull))data.add(kind,row);
                }
            }
        }
        return data;
    }
    private static String text(Cell cell) throws IOException {
        if(cell==null || cell.getCellType()==CellType.BLANK)return "";
        if(cell.getCellType()==CellType.STRING)return cell.getStringCellValue().strip();
        if(cell.getCellType()==CellType.NUMERIC && !DateUtil.isCellDateFormatted(cell))
            return java.math.BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
        throw new IOException();
    }
}
