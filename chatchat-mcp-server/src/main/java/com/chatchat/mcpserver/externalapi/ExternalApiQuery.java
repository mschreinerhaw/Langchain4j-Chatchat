package com.chatchat.mcpserver.externalapi;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;

import java.util.*;

/** Only emit a single projection over tables in the namespace checked by ImportNamespaces. */
final class ExternalApiQuery {
    private ExternalApiQuery() {}

    static String compile(String sql, String prefix) {
        if (sql == null || sql.isBlank() || sql.length() > 16000)
            throw new IllegalArgumentException("请填写不超过 16000 字符的 SQL 查询");
        try {
            var statements=CCJSqlParserUtil.parseStatements(sql.strip());
            if (statements.size()!=1 || !(statements.get(0) instanceof PlainSelect select)) throw invalid();
            // Rebuild only the supported clauses. Reject extra clauses instead of silently
            // dropping a filter or executing provider-specific directives.
            var safe = new PlainSelect();
            safe.setSelectItems(select.getSelectItems());
            safe.setDistinct(select.getDistinct());
            safe.setFromItem(select.getFromItem());
            safe.setJoins(select.getJoins());
            safe.setWhere(select.getWhere());
            safe.setOrderByElements(select.getOrderByElements());
            if (!safe.toString().equals(select.toString())
                    || (select.getDistinct()!=null && !"DISTINCT".equals(select.getDistinct().toString()))) throw invalid();
            for (var item : safe.getSelectItems()) {
                if (item.getAlias()!=null) identifier(item.getAlias().getName());
                if (!"*".equals(item.getExpression().toString())) expression(item.getExpression());
            }
            qualify(safe.getFromItem(),prefix);
            if (safe.getJoins()!=null) for (var join : safe.getJoins()) {
                qualify(join.getRightItem(),prefix);
                if (join.getOnExpressions().isEmpty()) throw invalid();
                join.getOnExpressions().forEach(ExternalApiQuery::expression);
            }
            if (safe.getWhere()!=null) expression(safe.getWhere());
            if (safe.getOrderByElements()!=null)
                safe.getOrderByElements().forEach(order -> expression(order.getExpression()));
            return safe.toString();
        } catch (net.sf.jsqlparser.JSQLParserException ex) {
            throw invalid();
        }
    }

    private static void qualify(FromItem item,String prefix) {
        if (!(item instanceof Table table)) throw invalid();
        identifier(table.getFullyQualifiedName());
        if (table.getAlias()!=null) identifier(table.getAlias().getName());
        if (!table.toString().equals(table.getName()+(table.getAlias()==null?"":table.getAlias().toString()))) throw invalid();
        if (!prefix.isEmpty()) table.setSchemaName(prefix.substring(0,prefix.length()-1));
    }

    private static void identifier(String value) {
        if (value==null || !value.matches("[\\p{L}_][\\p{L}0-9_$]*")) throw invalid();
    }

    private static void expression(Expression value) {
        if (value instanceof Column c) {
            identifier(c.getColumnName());
            if (c.getTable()!=null) identifier(c.getTable().getFullyQualifiedName());
        } else if (value instanceof BinaryExpression b && Set.of("=","<>","!=",">","<",">=","<=",
                "AND","OR","+","-","*","/").contains(b.getStringExpression())) {
            expression(b.getLeftExpression());
            expression(b.getRightExpression());
        } else if (value instanceof IsNullExpression test) {
            expression(test.getLeftExpression());
        } else if (value instanceof Function f && Set.of("COALESCE","NULLIF","CONCAT","TRIM","LOWER","UPPER")
                .contains(f.getName().toUpperCase(Locale.ROOT)) && f.getParameters()!=null) {
            f.getParameters().forEach(ExternalApiQuery::expression);
        } else if (!(value instanceof LongValue || value instanceof DoubleValue || value instanceof NullValue
                || value instanceof StringValue str && !str.getValue().contains("\\"))) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请填写单条只读 SELECT，使用所选库内的表名，支持列别名、JOIN ON、WHERE 和 ORDER BY");
    }
}
