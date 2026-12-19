package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CapabilityDisclosure;
import com.chatchat.api.runtime.coding.nativecline.TemplateWorkflowDirectory.Entry;
import com.chatchat.common.retrieval.embedding.EmbeddingSpace;
import com.chatchat.knowledgebase.search.config.SearchProperties.OpenSearch.Embedding;
import com.chatchat.knowledgebase.search.index.infrastructure.opensearch.OpenSearchEmbeddingClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Optional recall only. No access decision or executable contract comes from a vector. */
@Component
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified", name={"enabled","catalog.semantic-enabled"}, havingValue="true")
final class WorkflowCatalogVectors {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WorkflowCatalogVectors.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OpenSearchEmbeddingClient embeddings;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{
        var t=new Thread(r,"workflow-catalog-embedding"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean busy=new AtomicBoolean();
    private volatile boolean initialized;

    WorkflowCatalogVectors(JdbcTemplate jdbc,PlatformTransactionManager manager,OpenSearchEmbeddingClient embeddings) {
        this.jdbc=jdbc;
        this.embeddings=embeddings;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private synchronized boolean ready() {
        if(initialized) return true;
        if(!Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from pg_extension where extname='vector')",Boolean.class))) return false;
        jdbc.execute("""
            create table if not exists workflow_catalog_vector_source(
              scope_id varchar(64),item_id varchar(64),content_id varchar(64) not null,
              input_text text not null,retry_ms bigint not null default 0,
              primary key(scope_id,item_id),foreign key(scope_id,item_id)
              references workflow_catalog_item(scope_id,item_id) on delete cascade)
            """);
        jdbc.execute("create index if not exists workflow_vector_content on workflow_catalog_vector_source(content_id)");
        jdbc.execute("""
            create table if not exists workflow_catalog_vector(
              space_id varchar(64),content_id varchar(64),embedding vector not null,
              primary key(space_id,content_id))
            """);
        // Removing the extension with CASCADE drops the typed column but can leave the table.
        if(!Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select from pg_attribute where attrelid='workflow_catalog_vector'::regclass
                and attname='embedding' and not attisdropped)
                """,Boolean.class))) {
            tx.executeWithoutResult(status->{
                jdbc.execute("alter table workflow_catalog_vector add column if not exists embedding vector");
                jdbc.update("delete from workflow_catalog_vector where embedding is null");
                jdbc.execute("alter table workflow_catalog_vector alter column embedding set not null");
            });
        }
        initialized=true;
        return true;
    }

    private static String hash(String text) {
        return UserAssetService.hash(text.getBytes(StandardCharsets.UTF_8));
    }

    static String input(Entry entry) {
        return String.join("\n",entry.row().path("title").asText(),entry.template(),
                entry.row().path("description").asText());
    }

    void enqueue(String scope,String tenant,Collection<Entry> entries) {
        try {
            if(!ready()) return;
            tx.executeWithoutResult(status->{
                if(Boolean.TRUE.equals(jdbc.queryForObject(
                        "select exists(select 1 from workflow_catalog_vector_source where scope_id=?)",Boolean.class,scope))) return;
                jdbc.batchUpdate("""
                    insert into workflow_catalog_vector_source(scope_id,item_id,content_id,input_text)
                    values(?,?,?,?) on conflict do nothing
                    """,entries,512,(ps,e)->{
                    String text=input(e);
                    CapabilityDisclosure.check(text);
                    ps.setString(1,scope); ps.setString(2,e.id());
                    ps.setString(3,hash(tenant.length()+":"+tenant+text)); ps.setString(4,text);
                });
            });
            schedule();
        } catch(RuntimeException unavailable) { degraded(unavailable); }
    }

    @Scheduled(fixedDelay=10000,initialDelay=10000)
    void schedule() {
        if(busy.compareAndSet(false,true)) worker.execute(()->{
            try { refresh(); }
            catch(RuntimeException unavailable) { degraded(unavailable); }
            finally { busy.set(false); }
        });
    }
    @jakarta.annotation.PreDestroy void stop() { worker.shutdownNow(); }

    private record Pending(String key,String text) {}
    private static String space(Embedding config) {
        return hash(EmbeddingSpace.identity(config.getEndpoint(),config.getModel(),config.getDimension())
                +":"+config.getMaxInputChars());
    }
    private String vector(String text,Embedding config) {
        CapabilityDisclosure.check(text);
        var request=new Embedding();
        org.springframework.beans.BeanUtils.copyProperties(config,request);
        request.setRequestTimeoutMs(Math.min(4000,config.getRequestTimeoutMs()));
        List<Float> values=embeddings.embedForCatalog(text,request);
        if(values.isEmpty() || values.size()!=config.getDimension()
                || values.stream().anyMatch(v->v==null || !Float.isFinite(v))
                || values.stream().allMatch(v->v==0f)) return null;
        return values.toString();
    }

    void refresh() {
        var config=embeddings.snapshot();
        if(!config.isEnabled() || !ready()) return;
        String model=space(config);
        long now=System.currentTimeMillis();
        var batch=jdbc.query("""
            select distinct on (s.content_id) s.content_id,s.input_text
            from workflow_catalog_vector_source s join workflow_catalog_snapshot p using(scope_id)
            where p.expires_ms>? and s.retry_ms<=? and not exists
              (select from workflow_catalog_vector v where v.space_id=? and v.content_id=s.content_id)
            order by s.content_id limit 32
            """,(rs,i)->new Pending(rs.getString(1),rs.getString(2)),now,now,model);
        for(var item:batch) {
            if(Thread.currentThread().isInterrupted() || !embeddings.snapshot().isEnabled()
                    || !model.equals(space(embeddings.snapshot()))) return;
            // Claim without holding a PostgreSQL connection across model I/O.
            if(jdbc.update("update workflow_catalog_vector_source set retry_ms=? where content_id=? and retry_ms<=?",
                    System.currentTimeMillis()+60000,item.key(),now)==0) continue;
            String value=vector(item.text(),config);
            if(value!=null) {
                jdbc.update("""
                    insert into workflow_catalog_vector(space_id,content_id,embedding)
                    values(?,?,cast(? as vector)) on conflict do nothing
                    """,model,item.key(),value);
                jdbc.update("update workflow_catalog_vector_source set retry_ms=0 where content_id=?",item.key());
            }
        }
        if(batch.isEmpty() && now>=nextCleanup) {
            nextCleanup=now+3600000;
            jdbc.update("""
            delete from workflow_catalog_vector v where not exists
            (select from workflow_catalog_vector_source s where s.content_id=v.content_id)
            """);
        }
    }

    private long nextCleanup;

    WorkflowCatalogIndex.Window search(String scope,JsonNode args,String after) {
        try {
            var config=embeddings.snapshot();
            if(!config.isEnabled() || !ready()) return null;
            String model=space(config);
            var policies=jdbc.queryForList("""
                select p.policy_version from workflow_catalog_snapshot p where p.scope_id=? and p.expires_ms>?
                and not exists (select from workflow_catalog_item i
                    left join workflow_catalog_vector_source s using(scope_id,item_id)
                    left join workflow_catalog_vector v on v.content_id=s.content_id and v.space_id=?
                    where i.scope_id=p.scope_id and v.content_id is null)
                """,String.class,scope,System.currentTimeMillis(),model);
            if(policies.isEmpty()) return null;
            String value=vector(args.path("query").asText().strip(),config);
            if(value==null) return null;
            String rank=hash(model+value);
            var params=new ArrayList<Object>(List.of(value,model,scope,System.currentTimeMillis()));
            var sql=new StringBuilder("""
                select i.item_id,i.template_key,v.embedding <=> cast(? as vector) as distance
                from workflow_catalog_item i join workflow_catalog_snapshot p using(scope_id)
                join workflow_catalog_vector_source s using(scope_id,item_id)
                join workflow_catalog_vector v on v.content_id=s.content_id and v.space_id=?
                where i.scope_id=? and p.expires_ms>?
                """);
            if(args.has("assetId")) { sql.append(" and i.asset_id=?");params.add(args.get("assetId").asText()); }
            if(args.has("type")) { sql.append(" and i.kind=?");params.add(args.get("type").asText().strip()); }
            sql.append(" order by distance,i.item_id limit ? offset ?");
            params.add(args.path("limit").asInt(20)+(after.isEmpty()?1:2));
            params.add(after.isEmpty()?args.path("offset").asInt(0):
                    Integer.parseInt(args.path("cursor").asText().split(":")[0])-1);
            var hits=jdbc.query(sql.toString(),(rs,i)->new WorkflowCatalogIndex.Hit(rs.getString(1),rs.getString(2)),params.toArray());
            if(!after.isEmpty() && (hits.isEmpty() || !after.equals(hits.get(0).id()))) return null;
            var anchor=after.isEmpty()?null:hits.remove(0);
            return new WorkflowCatalogIndex.Window(policies.get(0),anchor,hits,rank);
        } catch(RuntimeException unavailable) {
            degraded(unavailable);
            return null;
        }
    }

    private void degraded(RuntimeException failure) {
        initialized=false;
        LOG.warn("Catalog vector search unavailable ({})",failure.getClass().getSimpleName());
    }
}
