package com.chatchat.mcpserver.sql.metadata.external;

import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;
import com.chatchat.mcpserver.sql.metadata.MetadataScopes;
import java.sql.*;
import java.util.*;

/** Catalogs on MySQL, schemas within the connected database on PostgreSQL and similar drivers. */
public final class ImportNamespaces {
    private ImportNamespaces() {}

    public static List<String> available(Connection connection,SqlDatasourceConfig asset) throws SQLException {
        var metadata=connection.getMetaData();
        var names=new TreeSet<String>();
        if ("trino".equalsIgnoreCase(asset.getDatabaseType())) {
            for(String name:MetadataScopes.trinoNamespaces(connection))if(name.contains("."))names.add(name);
        } else {
            boolean catalogs=metadata.supportsCatalogsInDataManipulation() && !metadata.supportsSchemasInDataManipulation();
            try(var rows=catalogs?metadata.getCatalogs():metadata.getSchemas()){
                while(rows.next()){
                    String name=rows.getString(1);
                    if(name!=null && !name.isBlank() && !name.contains("."))names.add(name);
                }
            }
        }
        var scope=MetadataScopes.split(asset.getMetadataScopeValue());
        return names.stream().filter(name->scope.isEmpty() || scope.contains(name))
            .filter(name->name.matches("[\\p{L}0-9_$-]{1,128}([.][\\p{L}0-9_$-]{1,128})?")).toList();
    }

    public static String prefix(Connection connection,SqlDatasourceConfig asset,String database) throws SQLException {
        if(database==null)return ""; // Existing configurations may have qualified table names.
        if(!available(connection,asset).contains(database))
            throw new IllegalArgumentException("数据库或模式不可用，请重新选择");
        String quote=connection.getMetaData().getIdentifierQuoteString().strip();
        if(quote.isEmpty() && !database.matches("[A-Za-z_][A-Za-z0-9_]*"))
            throw new IllegalArgumentException("驱动不支持引用此数据库名称");
        return quote+database.replace(".",quote+"."+quote)+quote+".";
    }
}
