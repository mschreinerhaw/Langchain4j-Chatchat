package com.chatchat.mcpserver.externalapi;

import java.util.*;

/** Identifiers only. Related columns can reference the single, explicitly bound lookup table. */
public record ExternalApiSource(String name, String datasourceId, String tableName, Format format,
                                Map<String,String> columns, Join join, int intervalMinutes,String database) {
    public ExternalApiSource(String name,String datasourceId,String tableName,Format format,
                             Map<String,String> columns,Join join,int intervalMinutes) {
        this(name,datasourceId,tableName,format,columns,join,intervalMinutes,null);
    }
    public enum Format { STANDARD, LIVEDATA, MAPPED, PUSH, DDL, EXCEL;
        boolean manual() { return this==PUSH || this==DDL || this==EXCEL; }
    }
    public record Join(String tableName, String localColumn, String remoteColumn) {}
    private static final List<String> FIELDS = List.of("id","name","title","description","input","output","state","version");
    private static final Map<String,String> STANDARD = Map.of(
        "id","id","name","api_id","title","api_name","description","description",
        "input","params","output","response_columns","state","state","version","version");

    public ExternalApiSource {
        if (format!=null && format.manual()) {
            if (intervalMinutes!=0 || join!=null) throw new IllegalArgumentException("Push sources require manual synchronization");
            datasourceId="push";
            tableName="inbox";
        }
        if (name == null || name.isBlank() || name.length()>100 || datasourceId == null || datasourceId.isBlank()
                || datasourceId.length()>64 || format==null || intervalMinutes<0 || intervalMinutes>10080)
            throw new IllegalArgumentException("Invalid API source");
        if(database!=null){
            if(format.manual() || database.isBlank())throw new IllegalArgumentException("请选择数据库");
            identifier(tableName);
            if(join!=null)identifier(join.tableName());
        }
        table(tableName);
        if (format != Format.MAPPED) {
            if (join != null) throw new IllegalArgumentException("Join requires mapped format");
            columns = new LinkedHashMap<>(STANDARD);
            if (format == Format.LIVEDATA) columns.put("id","dedup_row_id");
        }
        if (columns==null || !FIELDS.containsAll(columns.keySet())
                || !columns.keySet().containsAll(List.of("id","name","title","description","state")))
            throw new IllegalArgumentException("Missing or unknown field mapping");
        columns=Map.copyOf(columns);
        if (join!=null) {
            table(join.tableName());
            identifier(join.localColumn());
            identifier(join.remoteColumn());
        }
        for (var e:columns.entrySet()) {
            String value=e.getValue();
            if (join!=null && !e.getKey().equals("id") && value.startsWith("related.")) value=value.substring(8);
            identifier(value);
        }
    }

    private static void table(String value) {
        if (value==null || value.split("[.]",-1).length>2) throw new IllegalArgumentException("Invalid table");
        for (String part:value.split("[.]",-1)) identifier(part);
    }

    private static void identifier(String value) {
        if (value==null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,62}"))
            throw new IllegalArgumentException("Expected a simple SQL identifier");
    }

    String select() { return select(""); }
    String select(String prefix) {
        if (format.manual()) throw new IllegalStateException("Push sources have no SQL projection");
        var projection=new StringJoiner(", ");
        for (String field:FIELDS) {
            String col=columns.get(field);
            projection.add(col==null ? "NULL" : col.startsWith("related.") ? col : "src."+col);
        }
        String sql="select "+projection+" from "+prefix+tableName+" src";
        if (join!=null) sql+=" left join "+prefix+join.tableName()+" related on src."+join.localColumn()+"=related."+join.remoteColumn();
        return sql;
    }
}
