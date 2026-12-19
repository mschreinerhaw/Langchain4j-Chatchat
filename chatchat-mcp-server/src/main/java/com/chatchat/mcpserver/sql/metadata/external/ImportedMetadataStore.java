package com.chatchat.mcpserver.sql.metadata.external;

import com.chatchat.mcpserver.sql.datasource.*;
import com.chatchat.mcpserver.sql.metadata.*;
import com.chatchat.mcpserver.sql.resolution.TableLocation;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class ImportedMetadataStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final MetadataInputs inputs;
    private final SqlDatasourceConfigService assets;
    public record Config(String name,String format,String assetId,List<String> tables,int minutes,String database) {
        public Config(String name,String format,String assetId,List<String> tables,int minutes) {
            this(name,format,assetId,tables,minutes,null);
        }
    }
    public record Source(String id,Config config,long updated,String revision,String status,int sources,int tables,int fields) {}
    record Document(Map<String,String> table,List<Map<String,String>> fields) {}
    record Binding(String assetId,String password,String revision) {
        @Override public String toString(){return "Binding[redacted]";}
    }

    @PostConstruct void init(){
        db.execute("""
            create table if not exists mcp_meta_import(
            id varchar(36) primary key, config text not null, updated bigint not null, due bigint not null,
            revision varchar(64) not null, status varchar(20) not null, ns int not null, nt int not null, nf int not null)
            """);
        db.execute("""
            create table if not exists mcp_meta_source(
            batch varchar(36) not null, sid varchar(20) not null, info text not null,
            asset varchar(64) unique, fingerprint varchar(64), primary key(batch,sid))
            """);
        db.execute("""
            create table if not exists mcp_meta_document(
            batch varchar(36) not null, sid varchar(20) not null, tid varchar(20) not null,
            document text not null, search_text text not null, primary key(batch,sid,tid))
            """);
    }

    List<String> databases(String assetId){return inputs.databases(assetId);}

    List<?> assets(){
        return assets.listEnabled().stream().map(a->Map.of("id",a.getId(),"name",a.getName(),
            "type",Objects.toString(a.getDatabaseType(),"generic"),"scope",MetadataScopes.defaults(a))).toList();
    }

    List<Source> list(){
        return db.query("select * from mcp_meta_import order by updated desc",(r,n)->new Source(
            r.getString("id"),decode(r.getString("config"),Config.class),r.getLong("updated"),r.getString("revision"),
            r.getString("status"),r.getInt("ns"),r.getInt("nt"),r.getInt("nf")));
    }

    String create(Config config,MetadataBatch data,String actor){
        if(config.name()==null || config.name().isBlank() || config.name().length()>100 || config.minutes()<0 || config.minutes()>10080)
            throw new IllegalArgumentException("请检查名称和同步周期");
        String id=UUID.randomUUID().toString();
        boolean jdbc="DB".equals(config.format());
        if(!jdbc && data==null || jdbc && (config.assetId()==null || config.tables()==null))
            throw new IllegalArgumentException("来源配置不完整");
        var batch=jdbc?inputs.database(config.assetId(),config.tables(),config.database()):data;
        return tx.execute(t->{
            db.update("insert into mcp_meta_import values(?,?,0,0,'','NEW',0,0,0)",id,encode(config));
            save(id,config,batch,actor);
            return id;
        });
    }

    private Config lock(String id){
        return decode(db.queryForObject("select config from mcp_meta_import where id=? for update",String.class,id),Config.class);
    }

    // Serialize file batches per source. Revalidate the combined snapshot before replacing the index.
    void merge(String id,MetadataBatch incoming,String actor){
        tx.executeWithoutResult(t->{
            var config=lock(id);
            if("DB".equals(config.format()))throw new IllegalArgumentException("数据库来源不能追加文件");
            var merged=new MetadataBatch();
            java.util.function.BiConsumer<MetadataBatch.Kind,Map<String,String>> retain=(kind,row)->{
                if(!incoming.rows(kind).containsKey(row.get("id")))merged.add(kind,row);
            };
            db.query("select info from mcp_meta_source where batch=?",r->{
                retain.accept(MetadataBatch.Kind.SOURCE,decode(r.getString(1),Map.class));
            },id);
            db.query("select document from mcp_meta_document where batch=?",r->{
                var doc=decode(r.getString(1),Document.class);
                retain.accept(MetadataBatch.Kind.TABLE,doc.table());
                for(var field:doc.fields())retain.accept(MetadataBatch.Kind.FIELD,field);
            },id);
            for(var kind:MetadataBatch.Kind.values())
                incoming.rows(kind).values().forEach(row->merged.add(kind,row));
            save(id,config,merged,actor);
        });
    }

    void reload(String id,MetadataBatch batch,String actor){
        tx.executeWithoutResult(t->{
            Config c=lock(id);
            if("scheduler".equals(actor) && db.queryForObject("select due from mcp_meta_import where id=?",Long.class,id)>System.currentTimeMillis())return;
            if("DB".equals(c.format())!=(batch==null))throw new IllegalArgumentException("导入方式与来源不匹配");
            save(id,c,batch==null?inputs.database(c.assetId(),c.tables(),c.database()):batch,actor);
        });
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void scheduled(){
        for(String id:db.queryForList("select id from mcp_meta_import where due>0 and due<=?",String.class,System.currentTimeMillis())){
            try { reload(id,null,"scheduler"); }
            catch(RuntimeException e) {
                db.update("update mcp_meta_import set status='FAILED',due=? where id=? and due>0 and due<=?",
                    System.currentTimeMillis()+300000,id,System.currentTimeMillis());
                log.warn("Metadata sync failed source={} previous snapshot retained",id);
            }
        }
    }

    void schedule(String id,int minutes){
        tx.executeWithoutResult(t->{
            Config c=lock(id);
            if(!"DB".equals(c.format()) || minutes<0 || minutes>10080)throw new IllegalArgumentException("无效的同步周期");
            db.update("update mcp_meta_import set config=?,due=? where id=?",
                encode(new Config(c.name(),c.format(),c.assetId(),c.tables(),minutes,c.database())),due(minutes),id);
        });
    }

    private long due(int minutes){return minutes==0?0:System.currentTimeMillis()+60000L*minutes;}

    private void save(String id,Config config,MetadataBatch batch,String actor){
        batch.validate();
        String revision;
        try {
            var hash=MessageDigest.getInstance("SHA-256");
            for(var group:List.of(batch.sources,batch.tables,batch.fields))
                hash.update(encode(group).getBytes(StandardCharsets.UTF_8));
            revision=HexFormat.of().formatHex(hash.digest());
        } catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
        if(!revision.equals(db.queryForObject("select revision from mcp_meta_import where id=?",String.class,id))){
            clear(id);
            db.batchUpdate("insert into mcp_meta_source(batch,sid,info) values(?,?,?)",
                batch.sources.values(),200,(p,row)->{
                    p.setString(1,id);p.setString(2,row.get("id"));p.setString(3,encode(row));
                });
            var fields=batch.fields.values().stream().collect(java.util.stream.Collectors.groupingBy(r->r.get("table_id")));
            db.batchUpdate("insert into mcp_meta_document(batch,sid,tid,document,search_text) values(?,?,?,?,?)",
                batch.tables.values(),200,(p,row)->{
                    var doc=new Document(row,fields.getOrDefault(row.get("id"),List.of()));
                    p.setString(1,id);p.setString(2,row.get("datasource_id"));p.setString(3,row.get("id"));
                    p.setString(4,encode(doc));
                    StringBuilder text=new StringBuilder(String.join(" ",row.values()));
                    doc.fields().forEach(f->text.append(" ").append(String.join(" ",f.values())));
                    p.setString(5,text.toString().toLowerCase(Locale.ROOT));
                });
        }
        db.update("update mcp_meta_import set revision=?,updated=?,due=?,status='OK',ns=?,nt=?,nf=? where id=?",
            revision,System.currentTimeMillis(),due(config.minutes()),batch.sources.size(),batch.tables.size(),batch.fields.size(),id);
        log.info("Metadata indexed actor={} source={} revision={} tables={} fields={}",actor,id,revision,batch.tables.size(),batch.fields.size());
    }

    private void clear(String id){
        db.update("delete from mcp_meta_document where batch=?",id);
        db.update("delete from mcp_meta_source where batch=?",id);
    }

    void remove(String id,String actor){
        tx.executeWithoutResult(t->{lock(id);clear(id);db.update("delete from mcp_meta_import where id=?",id);});
        log.info("Metadata removed actor={} source={}",actor,id);
    }

    List<?> sources(String id){
        return db.query("select sid,info,asset from mcp_meta_source where batch=? order by sid",(r,n)->
            Map.of("sid",r.getString(1),"info",decode(r.getString(2),Map.class),"asset",Objects.toString(r.getString(3),"")),id);
    }

    List<Document> search(String id,String sid,String query,int page){
        if(page<1 || page>1000 || query.length()>128)throw new IllegalArgumentException("查询超出范围");
        String term="%"+query.toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
        return db.query("select document from mcp_meta_document where batch=? and sid=? and search_text like ? escape '!' order by tid limit 20 offset ?",
            (r,n)->decode(r.getString(1),Document.class),id,sid,term,(page-1)*20);
    }

    void bind(String id,String sid,Binding request,String actor){
        tx.executeWithoutResult(t->{
            lock(id);
            if(request==null){
                db.update("update mcp_meta_source set asset=null,fingerprint=null where batch=? and sid=?",id,sid);
                return;
            }
            if(!Objects.equals(request.revision(),db.queryForObject("select revision from mcp_meta_import where id=?",String.class,id)))
                throw new IllegalArgumentException("来源已变化，请刷新后重新确认");
            var info=decode(db.queryForObject("select info from mcp_meta_source where batch=? and sid=?",String.class,id,sid),Map.class);
            var asset=assets.getEnabled(request.assetId());
            if(!"0".equals(info.get("status")) || !asset.isEnabled() || request.password()==null || request.password().isBlank()
                || asset.getPassword()==null || !MessageDigest.isEqual(asset.getPassword().getBytes(StandardCharsets.UTF_8),
                    request.password().getBytes(StandardCharsets.UTF_8)))
                throw new IllegalArgumentException("请核对启用状态并重新输入已登记的数据库密码");
            if(!SqlDatasourceConfigService.normalizeDatabaseTypeToken((String)info.get("type")).equals(
                    SqlDatasourceConfigService.normalizeDatabaseTypeToken(asset.getDatabaseType())))
                throw new IllegalArgumentException("数据库类型不一致");
            var scopes=MetadataScopes.defaults(asset);
            if(scopes.isEmpty())throw new IllegalArgumentException("请先在数据库资产明确设置元数据范围");
            var matching=db.query("select document from mcp_meta_document where batch=? and sid=?",
                (r,n)->{
                    var table=decode(r.getString(1),Document.class).table();
                    return "0".equals(table.get("status")) && scopes.contains(namespace(table));
                },id,sid);
            if(!matching.contains(true))throw new IllegalArgumentException("当前资产范围内没有可用的表");
            if(db.queryForObject("select count(*) from mcp_meta_source where asset=?",Integer.class,asset.getId())>0)
                throw new IllegalArgumentException("资产已有绑定，请先解除原绑定");
            db.update("update mcp_meta_source set asset=?,fingerprint=? where batch=? and sid=?",
                asset.getId(),MetadataScopes.fingerprint(asset),id,sid);
        });
        log.info("Metadata binding actor={} source={} datasource={} asset={}",actor,id,sid,request==null?"removed":request.assetId());
    }

    private static String namespace(Map<String,String> t){
        String database=t.getOrDefault("db_name",""),schema=t.getOrDefault("schema_name","");
        return database.isBlank()?schema:schema.isBlank()?database:database+"."+schema;
    }

    public MetadataIndex discovery(SqlDatasourceConfig asset){
        if(!asset.isEnabled() || asset.getPassword()==null || asset.getPassword().isBlank())return null;
        var scope=MetadataScopes.defaults(asset);
        if(scope.isEmpty())return null;
        String type=SqlDatasourceConfigService.normalizeDatabaseTypeToken(asset.getDatabaseType());
        var tables=new ArrayList<TableLocation>();
        Map<String,List<MetadataColumn>> columns=new HashMap<>();
        long[] updated={0};
        db.query("""
            select i.updated,d.document from mcp_meta_source s join mcp_meta_import i on i.id=s.batch
            join mcp_meta_document d on d.batch=s.batch and d.sid=s.sid
            where s.asset=? and s.fingerprint=? order by d.tid
            """,(org.springframework.jdbc.core.RowCallbackHandler)r->{
            updated[0]=r.getLong(1);
            var doc=decode(r.getString(2),Document.class);
            var t=doc.table();
            String database=t.getOrDefault("db_name",""),schema=t.getOrDefault("schema_name",""),name=t.get("name");
            String namespace=namespace(t);
            if(!"0".equals(t.get("status")) || namespace.isBlank() || !scope.contains(namespace))return;
            tables.add(new TableLocation(asset.getId(),database,schema,name,t.getOrDefault("table_type","TABLE"),null,comments(t),null,0));
            String key="trino".equals(type)?MetadataIndex.tableKey(database,schema,name):(database+"."+name).toLowerCase(Locale.ROOT);
            var list=columns.computeIfAbsent(key,k->new ArrayList<>());
            for(var f:doc.fields())list.add(new MetadataColumn(asset.getId(),database,schema,name,f.get("name"),f.get("data_type"),
                f.get("data_type"),"0".equals(f.get("is_primary_key"))?"PRI":null,comments(f),
                "0".equals(f.get("is_notnull")),ordinal(f.get("position"))));
        },asset.getId(),MetadataScopes.fingerprint(asset));
        if(updated[0]==0)return null;
        return new MetadataIndex(asset.getId(),type,tables,Map.of(),Map.of(),columns,scope,updated[0],false,null,List.of(),null,List.of());
    }
    private static Integer ordinal(String value){
        try{return Integer.valueOf(value);}catch(NumberFormatException ex){return null;}
    }
    private static String comments(Map<String,String> row){
        return java.util.stream.Stream.of("description","comment","table_comment","column_comment")
            .map(row::get).filter(Objects::nonNull).distinct().collect(java.util.stream.Collectors.joining(" "));
    }
    private String encode(Object o){
        try{return json.writeValueAsString(o);}catch(Exception e){throw new IllegalArgumentException("元数据无法编码");}
    }
    private <T>T decode(String text,Class<T> type){
        try{return json.readValue(text,type);}catch(Exception e){throw new IllegalStateException("元数据无法读取");}
    }
}
