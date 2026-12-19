package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.runtime.coding.nativecline.TemplateWorkflowDirectory.Entry;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Derived, principal-scoped lookup. Every hit requires current Java and MCP authorization. */
@Component
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
final class WorkflowCatalogIndex {
    private static final long RETENTION_MS = java.time.Duration.ofHours(24).toMillis();
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    WorkflowCatalogVectors vectors;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final boolean postgres;

    WorkflowCatalogIndex(JdbcTemplate jdbc,PlatformTransactionManager manager) throws java.sql.SQLException {
        this.jdbc=jdbc;
        var source=Objects.requireNonNull(jdbc.getDataSource());
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        String engine;
        try(var connection=source.getConnection()) {
            engine=connection.getMetaData().getDatabaseProductName();
        }
        postgres="PostgreSQL".equals(engine);
        enabled=postgres || ("H2".equals(engine) && "PostgreSQL".equalsIgnoreCase(jdbc.queryForObject(
            "select setting_value from information_schema.settings where setting_name='MODE'",String.class)));
        if(enabled) {
            String collation="PostgreSQL".equals(engine) ? " collate \"C\"" : "";
            jdbc.execute("""
                create table if not exists workflow_catalog_snapshot (
                    scope_id varchar(64) primary key, policy_version varchar(64) not null, expires_ms bigint not null
                )
                """);
            jdbc.execute("""
                create table if not exists workflow_catalog_item (
                    scope_id varchar(64) references workflow_catalog_snapshot(scope_id) on delete cascade,
                    item_id varchar(64)%s not null, template_key text not null, asset_id varchar(64) not null,
                    kind text not null, search_text text not null, primary key(scope_id,item_id)
                )
                """.formatted(collation));
            jdbc.execute("create index if not exists workflow_catalog_expiry on workflow_catalog_snapshot(expires_ms)");
            jdbc.execute("create index if not exists workflow_catalog_asset on workflow_catalog_item(scope_id,asset_id,item_id)");
        }
    }

    boolean enabled() { return enabled; }

    record Hit(String id,String key) {}
    record Window(String policy,Hit anchor,List<Hit> hits,String ranking) {
        Window(String policy,Hit anchor,List<Hit> hits) { this(policy,anchor,hits,""); }
    }

    void publish(String scope,String policy,Collection<Entry> entries,String tenant) {
        publish(scope,policy,entries);
        if(postgres && vectors!=null && !entries.isEmpty()) vectors.enqueue(scope,tenant,entries);
    }

    static String text(Entry e) {
        return (e.label()+" "+e.row().path("title").asText()+" "+e.template()+" "+
            e.row().path("description").asText()).toLowerCase(Locale.ROOT);
    }

    void publish(String scope,String policy,Collection<Entry> entries) {
        if(!enabled || entries.isEmpty()) return;
        tx.executeWithoutResult(status -> {
            long now=System.currentTimeMillis();
            jdbc.update("delete from workflow_catalog_snapshot where expires_ms<=?",now);
            if(jdbc.update("""
                insert into workflow_catalog_snapshot(scope_id,policy_version,expires_ms)
                values(?,?,?) on conflict do nothing
                """,scope,policy,now+RETENTION_MS)==0) return;
            jdbc.batchUpdate("""
                insert into workflow_catalog_item(scope_id,item_id,template_key,asset_id,kind,search_text)
                values(?,?,?,?,?,?)
                """,entries,512,(statement,e)->{
                String key=e.row().path("templateKey").asText();
                statement.setString(1,scope);
                statement.setString(2,e.id());
                statement.setString(3,key);
                statement.setString(4,e.assetId());
                statement.setString(5,key.substring(0,key.indexOf(':')));
                statement.setString(6,text(e));
            });
        });
    }

    Window select(String scope,JsonNode args,String after) {
        if(!enabled) return null;
        boolean semantic=args.path("semantic").asBoolean(false);
        String[] cursor=args.path("cursor").asText("").split(":");
        if(semantic && (after.isEmpty() || cursor.length==4)) {
            Window ranked=postgres && vectors!=null ? vectors.search(scope,args,after) : null;
            if(!after.isEmpty() && (ranked==null || !ranked.ranking().equals(cursor[2])))
                throw new IllegalArgumentException("Restart the query without a cursor");
            if(ranked!=null) return ranked;
        }
        return tx.execute(status -> {
            var policies=jdbc.queryForList("""
                select policy_version from workflow_catalog_snapshot
                where scope_id=? and expires_ms>?
                """+(postgres?" for share":" for update"),String.class,scope,System.currentTimeMillis());
            if(policies.isEmpty()) return null;
            var sql=new StringBuilder("select item_id,template_key from workflow_catalog_item where scope_id=?");
            var params=new ArrayList<Object>();
            params.add(scope);
            if(!after.isEmpty()) { sql.append(" and item_id>=?"); params.add(after); }
            if(args.has("templateId")) { sql.append(" and item_id=?"); params.add(args.get("templateId").asText()); }
            if(args.has("assetId")) { sql.append(" and asset_id=?"); params.add(args.get("assetId").asText()); }
            if(args.has("type")) { sql.append(" and kind=?"); params.add(args.get("type").asText().strip()); }
            String query=args.path("query").asText("").strip().toLowerCase(Locale.ROOT);
            if(!query.isEmpty()) { sql.append(" and position(? in search_text)>0"); params.add(query); }
            sql.append(" order by item_id limit ?");
            params.add(args.path("limit").asInt(20)+(after.isEmpty()?1:2));
            if(args.has("offset")) { sql.append(" offset ?"); params.add(args.get("offset").asInt()); }
            var hits=jdbc.query(sql.toString(),(rs,i)->new Hit(rs.getString(1),rs.getString(2)),params.toArray());
            Hit anchor=null;
            if(!after.isEmpty()) {
                if(hits.isEmpty() || !after.equals(hits.get(0).id())) throw new SecurityException();
                anchor=hits.remove(0);
            }
            return new Window(policies.get(0),anchor,hits);
        });
    }
}
