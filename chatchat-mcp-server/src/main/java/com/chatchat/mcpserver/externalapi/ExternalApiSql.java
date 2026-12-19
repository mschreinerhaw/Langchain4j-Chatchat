package com.chatchat.mcpserver.externalapi;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Values;

import java.util.*;

/** Extract literal metadata. No connection or SQL execution. */
final class ExternalApiSql {
    private ExternalApiSql() {}

    static ArrayNode parse(String sql) {
        if (sql==null || sql.isBlank() || sql.length()>2_000_000)
            throw new IllegalArgumentException("请填写不超过 200 万字符的 SQL");
        var result=JsonNodeFactory.instance.arrayNode();
        String table=null;
        List<String> declared=null;
        try {
            for (var statement:CCJSqlParserUtil.parseStatements(sql)) {
                if (statement instanceof CreateTable create && table==null && create.getSelect()==null
                        && create.getColumnDefinitions()!=null) {
                    table=name(create.getTable().getFullyQualifiedName());
                    declared=create.getColumnDefinitions().stream().map(c->name(c.getColumnName())).toList();
                    if (new HashSet<>(declared).size()!=declared.size()) throw invalid();
                } else if (statement instanceof Insert insert && insert.getSelect() instanceof Values values
                        && insert.getReturningClause()==null && insert.getConflictAction()==null
                        && insert.getOutputClause()==null && insert.getWithItemsList()==null
                        && (insert.getDuplicateUpdateSets()==null || insert.getDuplicateUpdateSets().isEmpty())) {
                    String target=name(insert.getTable().getFullyQualifiedName());
                    if (table==null) table=target;
                    if (!table.equals(target)) throw invalid();
                    var columns=insert.getColumns()==null?declared:
                        insert.getColumns().stream().map(c->name(c.getColumnName())).toList();
                    if (columns==null || columns.size()!=new HashSet<>(columns).size()
                            || (declared!=null && !declared.containsAll(columns))) throw invalid();
                    var expressions=values.getExpressions();
                    if (expressions instanceof ParenthesedExpressionList<?>) add(result,columns,expressions);
                    else for (var expression:expressions) {
                        if (!(expression instanceof ParenthesedExpressionList<?> row)) throw invalid();
                        add(result,columns,row);
                    }
                } else throw invalid();
            }
        } catch (net.sf.jsqlparser.JSQLParserException ex) {
            throw invalid();
        }
        if (result.isEmpty()) throw new IllegalArgumentException("建表语句仅定义结构，请补充 INSERT INTO … VALUES 数据");
        return result;
    }

    private static String name(String value) {
        return value.replace("`","").replace("\"","").toLowerCase(Locale.ROOT);
    }

    private static void add(ArrayNode result,List<String> columns,ExpressionList<?> values) {
        if (columns.size()!=values.size() || result.size()>=500) throw invalid();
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
        return new IllegalArgumentException("仅支持单表 CREATE TABLE 和最多 500 行的 INSERT VALUES，值限字符串、整数或 NULL");
    }
}
