package com.chatchat.mcpserver.imports;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.ss.util.CellReference;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/** Parse statements individually and stream only the requested worksheet. */
public final class ImportFiles {
    private ImportFiles() {}

    // JSqlParser builds an expression tree for the whole VALUES list. Limit that tree
    // to 500 rows for plain dumps. Anything outside this narrow grammar uses the
    // normal parser unchanged. Validate all boundaries before invoking the consumer.
    private static final java.util.regex.Pattern HEADER=java.util.regex.Pattern.compile(
        "(?i)^\\s*insert\\s+into\\s+[\\w.`\\x22]+\\s*(?:\\([\\w,\\s`\\x22]+\\)\\s*)?values\\s*(?=\\()");
    private static final java.util.regex.Pattern VALUE=java.util.regex.Pattern.compile(
        "(?i)\\s*(?:null|[0-9]++|'(?:[^'\\\\]++|'')*+')\\s*([,)])");
    private static final java.util.regex.Pattern NEXT=java.util.regex.Pattern.compile("\\s*,\\s*\\(");

    public static void statements(String sql,Consumer<Statement> consume) {
        var header=HEADER.matcher(sql);
        if(sql.length()<8192 || !header.find()){
            parse(sql,consume);
            return;
        }
        var literal=VALUE.matcher(sql);
        var next=NEXT.matcher(sql);
        var starts=new ArrayList<Integer>();
        int pos=header.end();
        int row=0;
        while(true){
            if(row++%500==0)starts.add(pos);
            pos++;
            do {
                if(!literal.region(pos,sql.length()).lookingAt()){
                    parse(sql,consume);
                    return;
                }
                pos=literal.end();
            } while(sql.charAt(pos-1)==',');
            if(!next.region(pos,sql.length()).lookingAt())break;
            pos=next.end()-1;
        }
        if(starts.size()==1 || !sql.substring(pos).strip().matches(";?")){
            parse(sql,consume);
            return;
        }
        String prefix=header.group();
        for(int i=0;i<starts.size();i++){
            int end=i+1==starts.size()?pos:sql.lastIndexOf(',',starts.get(i+1));
            parse(prefix+sql.substring(starts.get(i),end),consume);
        }
    }

    private static void parse(String sql,Consumer<Statement> consume) {
        try {
            CCJSqlParserUtil.streamStatements(consume::accept,
                new ByteArrayInputStream(sql.getBytes(StandardCharsets.UTF_8)),"UTF-8");
        } catch(net.sf.jsqlparser.JSQLParserException ex) {
            if(ex.getCause() instanceof IllegalArgumentException bad)throw bad;
            throw new IllegalArgumentException("请检查 INSERT INTO … VALUES 语句和文件编码");
        }
    }

    public static void sheet(byte[] input,String name,List<String> headers,int expandedLimit,Consumer<List<String>> consume) {
        try {
            try(var zip=new java.util.zip.ZipInputStream(new ByteArrayInputStream(input))){
                int entries=0;
                var buf=new byte[8192];
                while(zip.getNextEntry()!=null){
                    if(++entries>100)throw new IOException();
                    for(int n;(n=zip.read(buf))!=-1;)if((expandedLimit-=n)<0)throw new IOException();
                }
            }
            try(var pkg=OPCPackage.open(new ByteArrayInputStream(input))){
                for(var part:pkg.getParts()){
                    String type=part.getContentType().toLowerCase(Locale.ROOT);
                    if(type.contains("macroenabled") || type.contains("vba") || type.contains("externallink"))
                        throw new IOException();
                }
                var reader=new XSSFReader(pkg);
                reader.setUseReadOnlySharedStringsTable(true);
                var sheets=(XSSFReader.SheetIterator)reader.getSheetsData();
                while(sheets.hasNext()){
                    try(var stream=sheets.next()){
                        if(!name.equalsIgnoreCase(sheets.getSheetName()))continue;
                        var xml=XMLHelper.newXMLReader();
                        var rows=new Rows(reader.getSharedStringsTable(),headers,consume);
                        xml.setContentHandler(rows);
                        xml.parse(new InputSource(stream));
                        if(!rows.header)throw new IOException();
                        return;
                    }
                }
                throw new IllegalArgumentException("未找到工作表 "+name+"，请核对目标表或下载模板");
            }
        }catch(IllegalArgumentException e){throw e;}
        catch(Exception e){throw new IllegalArgumentException("请检查 "+name+" 的工作表、表头和数据格式，禁止公式、宏和外部链接");}
    }

    private static final class Rows extends DefaultHandler {
        final SharedStrings strings;
        final List<String> headers;
        final Consumer<List<String>> accept;
        final StringBuilder text=new StringBuilder();
        String[] row;
        boolean header,reading;
        int col;
        String type;
        Rows(SharedStrings strings,List<String> headers,Consumer<List<String>> accept){
            this.strings=strings;this.headers=headers;this.accept=accept;
        }
        @Override public void startElement(String uri,String tag,String q,Attributes a)throws SAXException {
            switch(tag){
                case "row" -> {row=new String[headers.size()];col=-1;}
                case "c" -> {
                    int next=a.getValue("r")==null?col+1:new CellReference(a.getValue("r")).getCol();
                    if(next<=col || next>=row.length)throw new SAXException();
                    col=next;
                    type=Objects.toString(a.getValue("t"),"n");
                    text.setLength(0);
                }
                case "v","t" -> reading=true;
                case "f" -> throw new SAXException();
            }
        }
        @Override public void characters(char[] ch,int start,int length){if(reading)text.append(ch,start,length);}
        @Override public void endElement(String uri,String tag,String q)throws SAXException {
            switch(tag){
                case "v","t" -> reading=false;
                case "c" -> {
                    String value=text.toString();
                    if(!value.isEmpty())row[col]=switch(type){
                        case "s" -> strings.getItemAt(Integer.parseInt(value)).getString().strip();
                        case "inlineStr","str" -> value.strip();
                        case "n" -> {
                            var number=new java.math.BigDecimal(value);
                            if(number.precision()>15 || number.scale() < -14 || number.scale()>30 || number.precision()-number.scale()>15)
                                throw new IllegalArgumentException("长数字请按文本格式填写");
                            yield number.stripTrailingZeros().toPlainString();
                        }
                        default -> throw new SAXException();
                    };
                }
                case "row" -> {
                    Arrays.setAll(row,i->Objects.toString(row[i],""));
                    if(!header){
                        for(int i=0;i<row.length;i++)if(!headers.get(i).equalsIgnoreCase(row[i]))throw new SAXException();
                        header=true;
                    }else if(Arrays.stream(row).anyMatch(v->!v.isBlank()))accept.accept(Arrays.asList(row));
                }
            }
        }
    }
}
