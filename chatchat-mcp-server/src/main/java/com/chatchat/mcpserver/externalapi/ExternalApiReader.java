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
                    while (rows.next()) {
                        String id=field(rows,1,180);
                        if (id.isBlank() || !ids.add(id) || ids.size()>100000)
                            throw new IllegalArgumentException("Invalid, duplicate or excessive API identities");
                        accept.accept(new Metadata(id,field(rows,2,128),field(rows,3,200),field(rows,4,2000),
                            field(rows,5,65536),field(rows,6,65536),field(rows,7,32),field(rows,8,100)));
                    }
                }
            } finally {
                connection.rollback();
            }
        }
    }

    private static String field(ResultSet rows,int column,int max) throws SQLException {
        String text=rows.getString(column);
        if (text==null) return "";
        if (text.length()>max) throw new IllegalArgumentException("Metadata field too large");
        return text.strip();
    }
}
