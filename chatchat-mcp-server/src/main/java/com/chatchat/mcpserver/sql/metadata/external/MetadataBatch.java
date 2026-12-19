package com.chatchat.mcpserver.sql.metadata.external;

import java.util.*;
import java.util.regex.Pattern;

/** Only catalogue facts cross the ingestion boundary. Never retain connection or default values. */
final class MetadataBatch {
    enum Kind {
        SOURCE("ld_datasource","id name type description status"),
        TABLE("ld_rs_table","id datasource_id name status db_name schema_name table_type description comment table_comment table_rows"),
        FIELD("ld_rs_table_column","id table_id name data_type length scale is_primary_key is_notnull position description comment column_comment");
        final String table;
        final List<String> keys;
        Kind(String table,String fields) { this.table=table; this.keys=List.of(fields.split(" ")); }
        static Kind of(String name) {
            return Arrays.stream(values()).filter(k->k.table.equalsIgnoreCase(name)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("仅支持指定的三张元数据表"));
        }
    }
    private static final Pattern SECRET=Pattern.compile("(?i)(?:password|passwd|pwd|token|secret|api[_-]?key|authorization|cookie|密码|口令|密钥)[\"']?\\s*[:=：]|://|bearer\\s|-----BEGIN|<script");
    final Map<String,Map<String,String>> sources=new TreeMap<>(), tables=new TreeMap<>(), fields=new TreeMap<>();
    private final Set<List<String>> paths=new HashSet<>();
    private long chars;

    void add(Kind kind,Map<String,String> input) {
        var row=new TreeMap<String,String>();
        for (String key:kind.keys) {
            String value=Objects.toString(input.get(key),"").strip();
            if (value.isBlank()) continue;
            chars+=value.length();
            if (chars>32_000_000 || value.length()>2048 || SECRET.matcher(value).find() || value.contains("\0"))
                throw new IllegalArgumentException("元数据过大或包含敏感信息，请清理后重试");
            row.put(key,value);
        }
        String id=required(row,"id");
        if(!id.matches("[0-9]{1,20}")) throw new IllegalArgumentException("ID 必须为不超过 20 位的数字文本");
        String name=required(row,"name");
        if(name.length()>512) throw new IllegalArgumentException("名称超长");
        if(kind!=Kind.FIELD && !Set.of("0","1").contains(required(row,"status")))
            throw new IllegalArgumentException("status 必须为 0 或 1");
        List<String> path=switch(kind) {
            case SOURCE -> { required(row,"type"); yield List.of("source",name); }
            case TABLE -> List.of("table",required(row,"datasource_id"),row.getOrDefault("db_name",""),row.getOrDefault("schema_name",""),name);
            case FIELD -> List.of("field",required(row,"table_id"),name);
        };
        var target=rows(kind);
        if (!paths.add(path) || target.putIfAbsent(id,row)!=null)
            throw new IllegalArgumentException(kind.table+" 标识或对象路径重复");
        if (sources.size()>1000 || tables.size()>20000 || fields.size()>100000)
            throw new IllegalArgumentException("超出单批元数据容量");
    }

    Map<String,Map<String,String>> rows(Kind kind) {
        return switch(kind){case SOURCE -> sources;case TABLE -> tables;case FIELD -> fields;};
    }

    void requireOnly(Kind selected) {
        for(var kind:Kind.values())if(kind!=selected && !rows(kind).isEmpty())
            throw new IllegalArgumentException("仅允许导入 "+selected.table+"，请拆分 SQL 文件");
        if(rows(selected).isEmpty())throw new IllegalArgumentException("未读取到 "+selected.table+" 数据");
    }

    void validate() {
        if(sources.isEmpty()) throw new IllegalArgumentException("缺少数据源记录");
        for(var table:tables.values()) if(!sources.containsKey(table.get("datasource_id")))
            throw new IllegalArgumentException("表关联的数据源不存在");
        for(var field:fields.values()) if(!tables.containsKey(field.get("table_id")))
            throw new IllegalArgumentException("字段关联的表不存在");
    }

    private static String required(Map<String,String> row,String key) {
        if(!row.containsKey(key))throw new IllegalArgumentException("缺少必填字段 "+key);
        return row.get(key);
    }
}
