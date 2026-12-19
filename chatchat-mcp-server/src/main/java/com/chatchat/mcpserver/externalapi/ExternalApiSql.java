package com.chatchat.mcpserver.externalapi;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import com.chatchat.mcpserver.imports.ImportFiles;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Values;

import java.util.*;

/** Extract literal metadata. No connection or SQL execution. */
final class ExternalApiSql {
    private ExternalApiSql() {}

    static ArrayNode parse(String sql) {return parse(sql,null);}

    static ArrayNode parse(String sql,String targetTable) {
        if (sql==null || sql.isBlank() || sql.length()>5_242_880)
            throw new IllegalArgumentException("请选择不超过 5 MB 的 SQL 文件");
        var result=JsonNodeFactory.instance.arrayNode();
        class Schema {
            String table;
            List<String> declared;
        }
        var schema=new Schema();
        ImportFiles.statements(sql,statement->{
            if (statement instanceof CreateTable create && schema.table==null && create.getSelect()==null
                    && create.getColumnDefinitions()!=null) {
                schema.table=name(create.getTable().getFullyQualifiedName());
                schema.declared=create.getColumnDefinitions().stream().map(c->name(c.getColumnName())).toList();
                if (new HashSet<>(schema.declared).size()!=schema.declared.size()) throw invalid();
            } else if (statement instanceof Insert insert && insert.getSelect() instanceof Values values
                    && insert.getReturningClause()==null && insert.getConflictAction()==null
                    && insert.getOutputClause()==null && insert.getWithItemsList()==null
                    && (insert.getDuplicateUpdateSets()==null || insert.getDuplicateUpdateSets().isEmpty())) {
                String target=name(insert.getTable().getFullyQualifiedName());
                if (targetTable!=null && !targetTable.equalsIgnoreCase(name(insert.getTable().getName())))
                    throw new IllegalArgumentException("SQL 文件只能包含 "+targetTable+" 的数据");
                if (schema.table==null) schema.table=target;
                if (!schema.table.equals(target)) throw invalid();
                var columns=insert.getColumns()==null?schema.declared:
                    insert.getColumns().stream().map(c->name(c.getColumnName())).toList();
                if (columns==null || columns.size()!=new HashSet<>(columns).size()
                        || (schema.declared!=null && !schema.declared.containsAll(columns))) throw invalid();
                var expressions=values.getExpressions();
                if (expressions instanceof ParenthesedExpressionList<?>) add(result,columns,expressions);
                else for (var expression:expressions) {
                    if (!(expression instanceof ParenthesedExpressionList<?> row)) throw invalid();
                    add(result,columns,row);
                }
            } else throw invalid();
        });
        if (result.isEmpty()) throw new IllegalArgumentException("建表语句仅定义结构，请补充 INSERT INTO … VALUES 数据");
        return result;
    }

    private static String name(String value) {
        return value.replace("`","").replace("\"","").toLowerCase(Locale.ROOT);
    }

    private static void add(ArrayNode result,List<String> columns,ExpressionList<?> values) {
        if (columns.size()!=values.size() || result.size()>=10_000) throw invalid();
        var row=result.addObject();
        boolean physical=columns.contains("dedup_row_id");
        for (int i=0;i<columns.size();i++) {
            String field=columns.get(i);
            var value=values.get(i);
            String text;
            if (value instanceof StringValue s) text=s.getValue().replace("''","'");
            else if (value instanceof LongValue n) text=n.getStringValue();
            else if (value instanceof NullValue) text="";
            else throw invalid();
            if (physical && field.equals("id")) continue;
            if (field.equals("dedup_row_id")) field="id";
            if (ExternalApiWorkbook.FIELDS.contains(field)) row.put(field,text);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("仅支持单表 CREATE TABLE 和最多 10000 行的 INSERT VALUES，值限字符串、整数或 NULL");
    }
}
