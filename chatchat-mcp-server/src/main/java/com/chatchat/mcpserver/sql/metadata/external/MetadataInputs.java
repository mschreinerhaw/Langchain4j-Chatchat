package com.chatchat.mcpserver.sql.metadata.external;

import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Values;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;
import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.zip.ZipInputStream;
import static com.chatchat.mcpserver.sql.metadata.external.MetadataBatch.Kind;

@Component
@RequiredArgsConstructor
class MetadataInputs {
    private final SqlDatasourceConfigService assets;
    private final DynamicJdbcDriverLoader drivers;

    List<String> databases(String assetId) {
        var asset=assets.getEnabled(assetId);
        try(var connection=drivers.createDataSource(asset.getJdbcUrl(),asset.getUsername(),asset.getPassword(),asset.getDriverClass()).getConnection()){
            connection.setReadOnly(true);
            return ImportNamespaces.available(connection,asset);
        } catch(SQLException ex){
            throw new IllegalArgumentException("无法读取数据库列表，请检查连接及读取权限");
        }
    }

    MetadataBatch database(String assetId,List<String> names,String database) {
        var asset=assets.getEnabled(assetId);
        var result=new MetadataBatch();
        if(names.size()!=3 || names.stream().anyMatch(n->!n.matches("[A-Za-z_][A-Za-z0-9_]{0,62}([.][A-Za-z_][A-Za-z0-9_]{0,62})?")))
            throw new IllegalArgumentException("请指定三张表或视图的简单名称");
        try(var c=drivers.createDataSource(asset.getJdbcUrl(),asset.getUsername(),asset.getPassword(),asset.getDriverClass()).getConnection()) {
            c.setReadOnly(true);
            c.setAutoCommit(false);
            String prefix=ImportNamespaces.prefix(c,asset,database);
            if(database!=null && names.stream().anyMatch(n->n.contains(".")))
                throw new IllegalArgumentException("选库后只需填写表名");
            String q=c.getMetaData().getIdentifierQuoteString().strip();
            for(var kind:Kind.values()) {
                String projection=q+String.join(q+","+q,kind.keys)+q;
                String table=prefix+q+names.get(kind.ordinal()).replace(".",q+"."+q)+q;
                try(var statement=c.prepareStatement("select "+projection+" from "+table)) {
                    statement.setFetchSize(512);
                    statement.setQueryTimeout(60);
                    try(var rows=statement.executeQuery()) {
                        while(rows.next()){
                            Map<String,String> values=new HashMap<>();
                            for(int i=0;i<kind.keys.size();i++)values.put(kind.keys.get(i),rows.getString(i+1));
                            result.add(kind,values);
                        }
                    }
                }
            }
            c.rollback();
            return result;
        } catch(SQLException failure) {
            throw new IllegalArgumentException("读取元数据失败，请核对数据库权限、表名和模板列");
        }
    }

    static MetadataBatch sql(String text) {
        if(text.length()>5_000_000) throw new IllegalArgumentException("SQL 文件过大");
        var batch=new MetadataBatch();
        try {
            for(var statement:CCJSqlParserUtil.parseStatements(text)) {
                if(!(statement instanceof Insert insert) || insert.getColumns()==null || !(insert.getSelect() instanceof Values values)
                        || insert.getWithItemsList()!=null || insert.getConflictAction()!=null || insert.getReturningClause()!=null
                        || insert.getOutputClause()!=null || (insert.getDuplicateUpdateSets()!=null && !insert.getDuplicateUpdateSets().isEmpty()))
                    throw invalidSql();
                Kind kind=Kind.of(identifier(insert.getTable().getName()));
                var columns=insert.getColumns().stream().map(c->identifier(c.getColumnName())).toList();
                if(new HashSet<>(columns).size()!=columns.size()) throw invalidSql();
                var expressions=values.getExpressions();
                if(expressions instanceof ParenthesedExpressionList<?>) add(batch,kind,columns,expressions);
                else for(var value:expressions) {
                    if(!(value instanceof ParenthesedExpressionList<?> row))throw invalidSql();
                    add(batch,kind,columns,row);
                }
            }
        } catch(net.sf.jsqlparser.JSQLParserException ex) { throw invalidSql(); }
        return batch;
    }

    private static String identifier(String name) {
        return name.replace("`","").replace("\"","").toLowerCase(Locale.ROOT);
    }
    private static IllegalArgumentException invalidSql() {
        return new IllegalArgumentException("仅支持三张元数据表带列名的 INSERT INTO … VALUES 字面量");
    }
    private static void add(MetadataBatch batch,Kind kind,List<String> columns,ExpressionList<?> values) {
        if(columns.size()!=values.size())throw invalidSql();
        var row=new HashMap<String,String>();
        for(int i=0;i<columns.size();i++) {
            var value=values.get(i);
            if(value instanceof NullValue)continue;
            if(!(value instanceof StringValue || value instanceof LongValue))throw invalidSql();
            if(kind.keys.contains(columns.get(i)))
                row.put(columns.get(i),value instanceof StringValue s?s.getValue().replace("''","'"):value.toString());
        }
        batch.add(kind,row);
    }

    static byte[] template() throws IOException {
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
            var style=book.createCellStyle();
            style.setDataFormat(book.createDataFormat().getFormat("@"));
            for(var kind:Kind.values()) {
                var sheet=book.createSheet(kind.table);
                sheet.createFreezePane(0,1);
                var header=sheet.createRow(0);
                for(int i=0;i<kind.keys.size();i++){
                    header.createCell(i).setCellValue(kind.keys.get(i));
                    sheet.setColumnWidth(i,24*256);
                    sheet.setDefaultColumnStyle(i,style);
                }
            }
            book.write(out);
            return out.toByteArray();
        }
    }

    static MetadataBatch excel(byte[] input) {
        var batch=new MetadataBatch();
        try {
            try(var zip=new ZipInputStream(new ByteArrayInputStream(input))) {
                int total=0,entries=0;
                var buf=new byte[8192];
                while(zip.getNextEntry()!=null){
                    if(++entries>100)throw new IOException();
                    for(int n;(n=zip.read(buf))!=-1;)if((total+=n)>32_000_000)throw new IOException();
                }
            }
            try(var book=new XSSFWorkbook(new ByteArrayInputStream(input))) {
                if(book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty())throw new IOException();
                for(var kind:Kind.values()) {
                    var sheet=book.getSheet(kind.table);
                    if(sheet==null || sheet.getRow(0)==null)throw new IOException();
                    for(int i=0;i<kind.keys.size();i++)if(!kind.keys.get(i).equals(cell(sheet.getRow(0).getCell(i))))throw new IOException();
                    for(var line:sheet) {
                        if(line.getRowNum()==0)continue;
                        var row=new HashMap<String,String>();
                        for(int i=0;i<kind.keys.size();i++){
                            String value=cell(line.getCell(i));
                            if(!value.isBlank())row.put(kind.keys.get(i),value);
                        }
                        if(!row.isEmpty())batch.add(kind,row);
                    }
                }
            }
        } catch(IOException | RuntimeException failure) {
            throw new IllegalArgumentException("请检查模板三张工作表、关联标识与数据格式，禁止公式和宏，长数字使用文本");
        }
        return batch;
    }
    private static String cell(Cell cell) throws IOException {
        if(cell==null || cell.getCellType()==CellType.BLANK)return "";
        if(cell.getCellType()==CellType.STRING)return cell.getStringCellValue();
        if(cell.getCellType()==CellType.NUMERIC && Math.abs(cell.getNumericCellValue())<1e15)
            return java.math.BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
        throw new IOException();
    }
}
