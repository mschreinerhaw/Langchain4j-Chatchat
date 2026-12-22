package com.chatchat.mcpserver.externalapi;

import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.metadata.external.ImportNamespaces;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

@Component
@RequiredArgsConstructor
class ExternalApiReader {
    private final SqlDatasourceConfigService assets;
    private final DynamicJdbcDriverLoader drivers;

    void read(ExternalApiSource source, Consumer<Metadata> accept) throws SQLException {
        var asset=assets.getEnabled(source.datasourceId());
        scan(drivers.createDataSource(asset.getJdbcUrl(),asset.getUsername(),asset.getPassword(),asset.getDriverClass()),
            source,accept,asset);
    }

    record Metadata(String id,String name,String title,String description,String input,String output,String state,String version) {}

    private static void scan(DataSource db,ExternalApiSource source,Consumer<Metadata> accept,SqlDatasourceConfig asset) throws SQLException {
        try (var connection=db.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            String prefix=ImportNamespaces.prefix(connection,asset,source.database());
            try (var stmt=connection.prepareStatement(source.select(prefix))) {
                stmt.setFetchSize(256);
                stmt.setQueryTimeout(60);
                stmt.setMaxRows(100001);
                var ids=new HashSet<String>();
                try (var rows=stmt.executeQuery()) {
                    int[] col=source.format()==ExternalApiSource.Format.SQL
                        ? labels(rows.getMetaData()) : new int[]{1,2,3,4,5,6,7,8};
                    while (rows.next()) {
                        String id=field(rows,col[0],180);
                        if (id.isBlank() || !ids.add(id) || ids.size()>100000)
                            throw new IllegalArgumentException("Invalid, duplicate or excessive API identities");
                        accept.accept(new Metadata(id,field(rows,col[1],128),field(rows,col[2],200),field(rows,col[3],2000),
                            field(rows,col[4],65536),field(rows,col[5],65536),field(rows,col[6],32),field(rows,col[7],100)));
                    }
                }
            } finally {
                connection.rollback();
            }
        }
    }

    private static int[] labels(ResultSetMetaData meta) throws SQLException {
        var index=new HashMap<String,Integer>();
        for(int i=1;i<=meta.getColumnCount();i++){
            String label=meta.getColumnLabel(i).toLowerCase(Locale.ROOT);
            if(index.put(label,i)!=null) throw new IllegalArgumentException("查询结果列名重复，请使用 AS 指定唯一列名");
        }
        var names=List.of("id","api_id","api_name","description","params","response_columns","state","version");
        for(String key:List.of("id","api_id","api_name","description","state"))
            if(!index.containsKey(key)) throw new IllegalArgumentException("查询结果缺少列 "+key);
        return names.stream().mapToInt(key->index.getOrDefault(key,0)).toArray();
    }

    private static String field(ResultSet rows,int column,int max) throws SQLException {
        if(column==0) return "";
        String text=rows.getString(column);
        if (text==null) return "";
        if (text.length()>max) throw new IllegalArgumentException("Metadata field too large");
        return text.strip();
    }
}
