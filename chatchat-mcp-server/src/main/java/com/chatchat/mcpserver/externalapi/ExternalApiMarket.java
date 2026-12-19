package com.chatchat.mcpserver.externalapi;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class ExternalApiMarket {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ExternalApiReader reader;
    private final ExternalApiContract contracts;
    private final ApiServiceConfigService services;
    private final HttpEndpointConfigService gateways;

    public record Source(String id,ExternalApiSource config,long lastAttempt,String result) {}
    public record Item(String id,String name,String title,String status,String serviceId,String revision,boolean changed) {}
    public record Page(List<Item> items,long total) {}
    public record Review(String revision,String gatewayId,String toolName,boolean readOnlyVerified) {}
    public record Stats(int received,int changed,int missing,int invalid) {}

    @PostConstruct
    void init() {
        db.execute("""
            create table if not exists mcp_external_source(
            id varchar(36) primary key, config text not null, last_attempt bigint not null, result varchar(128) not null,
            interval_minutes integer not null, next_due bigint not null)
            """);
        db.execute("""
            create table if not exists mcp_external_candidate(
            id varchar(64) primary key, source_id varchar(36) not null, name varchar(128), title varchar(200),
            state varchar(20) not null, revision varchar(64) not null, definition text not null,
            service_id varchar(64), reviewed_revision varchar(64))
            """);
        db.execute("create table if not exists mcp_external_read_review (service_id varchar(64) primary key, fingerprint varchar(64) not null)");
        db.execute("create index if not exists idx_external_source_page on mcp_external_candidate(source_id,name,id)");
    }

    List<Source> sources() {
        return db.query("select * from mcp_external_source order by id",(r,n)-> {
            var c=decode(r.getString("config"),ExternalApiSource.class);
            return new Source(r.getString("id"),new ExternalApiSource(c.name(),c.datasourceId(),c.tableName(),
                c.format(),c.columns(),c.join(),r.getInt("interval_minutes")),r.getLong("last_attempt"),r.getString("result"));
        });
    }

    String add(ExternalApiSource source,String actor) {
        String id=UUID.randomUUID().toString();
        db.update("insert into mcp_external_source(id,config,last_attempt,result,interval_minutes,next_due) values(?,?,0,'NEW',?,0)",
            id,encode(source),source.intervalMinutes());
        log.info("External API source created actor={} source={}",actor,id);
        return id;
    }

    void remove(String id,String actor) {
        tx.executeWithoutResult(transaction->{
            lock(id);
            if (db.queryForObject("select count(*) from mcp_external_candidate where source_id=? and service_id is not null",
                    Integer.class,id)>0) throw new IllegalStateException("已注册模板的来源只能暂停同步");
            db.update("delete from mcp_external_candidate where source_id=?",id);
            db.update("delete from mcp_external_source where id=?",id);
        });
        log.info("Unregistered external API source removed actor={} source={}",actor,id);
    }

    void schedule(String id,int minutes,String actor) {
        if (minutes<0 || minutes>10080 || db.update(
            "update mcp_external_source set interval_minutes=?,next_due=? where id=?",minutes,
            System.currentTimeMillis()+minutes*60000L,id)!=1) throw new IllegalArgumentException("Invalid schedule");
        log.info("External API schedule actor={} source={} minutes={}",actor,id,minutes);
    }

    @Scheduled(fixedDelayString="${chatchat.external-api.poll-ms:60000}",initialDelay=60000)
    public void poll() {
        for (String id:db.queryForList("select id from mcp_external_source where interval_minutes>0 and next_due<=?",
                String.class,System.currentTimeMillis())) {
            try { sync(id,"scheduler",true); }
            catch (RuntimeException ignored) { /* Failure recorded independently of the rolled-back snapshot. */ }
        }
    }

    Stats sync(String id,String actor,boolean scheduled) {
        long started=System.currentTimeMillis();
        try {
            return tx.execute(transaction->{
                var source=lock(id);
                if (scheduled && (source.intervalMinutes()==0 || db.queryForObject(
                    "select next_due from mcp_external_source where id=?",Long.class,id)>started)) return null;
                Map<String,String> previous=new HashMap<>();
                db.query("select id,revision from mcp_external_candidate where source_id=? and state<>'MISSING'",
                    (RowCallbackHandler)r->previous.put(r.getString(1),r.getString(2)),id);
                var missing=new HashSet<String>();
                db.query("select id from mcp_external_candidate where source_id=? and state='MISSING'",
                    (RowCallbackHandler)r->missing.add(r.getString(1)),id);
                int[] counts=new int[3];
                try {
                    reader.read(source,row->{
                        String key=hash(id+"|"+row.id());
                        var item=contracts.normalize(row);
                        String data=encode(item), revision=hash(data);
                        counts[0]++;
                        if ("INVALID".equals(item.status())) counts[2]++;
                        String old=previous.remove(key);
                        if (revision.equals(old)) return;
                        if (old!=null || missing.contains(key)) {
                            db.update("update mcp_external_candidate set name=?,title=?,state=?,revision=?,definition=? where id=?",
                                item.name(),item.title(),item.status(),revision,data,key);
                        } else {
                            db.update("insert into mcp_external_candidate(name,title,state,revision,definition,id,source_id) values(?,?,?,?,?,?,?)",
                                item.name(),item.title(),item.status(),revision,data,key,id);
                        }
                        counts[1]++;
                    });
                } catch (Exception failed) { throw new IllegalStateException("Metadata read failed"); }
                db.batchUpdate("update mcp_external_candidate set state='MISSING' where id=?",previous.keySet(),250,
                    (p,key)->p.setString(1,key));
                Stats stats=new Stats(counts[0],counts[1],previous.size(),counts[2]);
                finish(id,started,encode(stats));
                log.info("External API sync actor={} source={} stats={}",actor,id,stats);
                return stats;
            });
        } catch (RuntimeException failure) {
            finish(id,started,"FAILED");
            log.warn("External API sync failed actor={} source={} type={}",actor,id,failure.getClass().getSimpleName());
            throw new IllegalStateException("同步失败，请检查资产、字段映射、唯一标识和读取权限");
        }
    }

    private void finish(String id,long start,String result) {
        db.update("update mcp_external_source set last_attempt=?,result=?,next_due=cast(? as bigint)+interval_minutes*60000 where id=? and last_attempt<=?",
            start,result,System.currentTimeMillis(),id,start);
    }

    private ExternalApiSource lock(String id) {
        return db.queryForObject("select config,interval_minutes from mcp_external_source where id=? for update",
            (r,n)->{
                var c=decode(r.getString(1),ExternalApiSource.class);
                return new ExternalApiSource(c.name(),c.datasourceId(),c.tableName(),c.format(),c.columns(),c.join(),r.getInt(2));
            },id);
    }

    Page list(String source,String query,int page) {
        if (page<1 || page>100000 || query.length()>120) throw new IllegalArgumentException("Invalid page");
        String term="%"+query.strip().toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
        String where=" from mcp_external_candidate where source_id=? and (lower(name) like ? escape '!' or lower(title) like ? escape '!')";
        var rows=db.query("select id,name,title,state,service_id,revision,reviewed_revision"+where+" order by name,id limit 30 offset ?",(r,n)->
            new Item(r.getString("id"),r.getString("name"),r.getString("title"),r.getString("state"),r.getString("service_id"),
                r.getString("revision"),r.getString("service_id")!=null && !r.getString("revision").equals(r.getString("reviewed_revision"))),
            source,term,term,(page-1)*30);
        return new Page(rows,db.queryForObject("select count(*)"+where,Long.class,source,term,term));
    }

    ExternalApiContract.Definition detail(String source,String key,String revision) {
        return decode(db.queryForObject("select definition from mcp_external_candidate where source_id=? and id=? and revision=? and state<>'MISSING'",
            String.class,source,key,revision),ExternalApiContract.Definition.class);
    }

    String register(String source,String key,Review review,String actor) {
        return tx.execute(transaction->{
            lock(source);
            var definition=detail(source,key,review.revision());
            if (!"REVIEW".equals(definition.status()) || !review.readOnlyVerified()
                    || db.queryForObject("select count(*) from mcp_external_candidate where id=? and service_id is not null",
                        Integer.class,key)!=0) throw new IllegalArgumentException("Not eligible for registration");
            var gateway=gateways.getById(review.gatewayId());
            if (!gateway.isEnabled() || !Set.of("GET","POST").contains(gateway.getMethod()))
                throw new IllegalArgumentException("Only reviewed query gateways can be bound");
            var draft=new ApiServiceConfig();
            draft.setToolName(review.toolName());
            draft.setGatewayId(gateway.getId());
            draft.setEnabled(false);
            draft.setTitle(definition.title());
            draft.setDescription(definition.description());
            draft.setInputSchemaJson(encode(definition.input()));
            draft.setOutputSchemaJson(encode(definition.output()));
            var saved=services.createExternalDraft(draft);
            db.update("insert into mcp_external_read_review(service_id,fingerprint) values(?,?)",
                saved.getId(),ExternalApiReview.fingerprint(saved,gateway));
            db.update("update mcp_external_candidate set service_id=?,reviewed_revision=? where id=?",saved.getId(),review.revision(),key);
            log.info("External API draft actor={} source={} item={} revision={} gateway={} service={}",
                actor,source,key,review.revision(),gateway.getId(),saved.getId());
            return saved.getId();
        });
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception ex) { throw new IllegalArgumentException("Invalid metadata"); }
    }
    private <T> T decode(String value,Class<T> type) {
        try { return json.readValue(value,type); }
        catch (Exception ex) { throw new IllegalStateException("Invalid market record"); }
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }
}
