package com.chatchat.mcpserver.sql.datasource;

import com.chatchat.mcpserver.sql.template.*;
import com.chatchat.mcpserver.templatepublication.admin.ToolReleaseRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Service
@RequiredArgsConstructor
public class SqlTemplateGrants {
    // [] historically means unrestricted. '!' cannot occur in a valid SQL template code.
    private static final String NONE="!NONE";
    private final SqlDatasourceConfigRepository assets;
    private final SqlTemplateConfigRepository templates;
    private final SqlTemplateService rules;
    private final ToolReleaseRepository releases;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final jakarta.persistence.EntityManager entities;

    public record Item(String code,String title,String source,String status,boolean granted,boolean grantable){}
    public record View(String name,String version,boolean unrestricted,List<Item> items){}
    public record Change(String version,Boolean grant,List<String> codes,boolean enableAllowlist){}
    public record Audit(long time,String actor,String assetName,boolean activated,List<String> added,List<String> removed){}

    @PostConstruct void init(){
        db.execute("""
            create table if not exists mcp_sql_template_grant_audit(
              id varchar(36) primary key, asset_id varchar(128) not null, changed_at bigint not null,
              actor varchar(256) not null, asset_name text not null, before_json text not null, after_json text not null)
            """);
        db.execute("create index if not exists ix_sql_grant_asset on mcp_sql_template_grant_audit(asset_id,changed_at)");
    }

    private Set<String> codes(String raw){
        if(raw==null || raw.isBlank())return Set.of();
        try {
            var result=new LinkedHashSet<String>();
            for(String code:json.readValue(raw,String[].class)){
                if(code==null || code.isBlank())throw new IllegalArgumentException();
                result.add(code.trim().toUpperCase(Locale.ROOT));
            }
            return result;
        } catch(Exception e){throw new IllegalArgumentException("模板白名单格式异常，请核对原配置");}
    }
    private String encode(Collection<String> codes){
        try{return json.writeValueAsString(codes);}
        catch(Exception e){throw new IllegalStateException("保存模板授权失败",e);}
    }

    @Transactional(readOnly=true)
    public View view(String id){
        return describe(assets.findById(id).orElseThrow(()->new IllegalArgumentException("数据库资产不存在")));
    }

    private View describe(SqlDatasourceConfig asset){
        var allowed=codes(asset.getAllowedTemplatesJson());
        var stale=new LinkedHashSet<>(allowed);
        stale.remove(NONE);
        var items=new ArrayList<Item>();
        var rows=templates.findAll();
        var running=new HashSet<String>();
        releases.findAllById(rows.stream().map(SqlTemplateConfig::getReleasedCapabilityId).filter(Objects::nonNull).toList())
            .forEach(r->{if("RUNNING".equals(r.getState()))running.add(r.getId());});
        for(var row:rows){
            try{rules.validateAuthoringBinding(row,asset);}
            catch(IllegalArgumentException incompatible){continue;}
            String code=row.getCode();
            boolean studio=row.getPublicationGroupId()!=null;
            boolean active=studio && row.isEnabled() && running.contains(row.getReleasedCapabilityId());
            boolean draft=studio && ("DRAFT".equals(row.getPublicationState()) || "TESTED".equals(row.getPublicationState()));
            String status=studio?(active?"已发布":draft?("TESTED".equals(row.getPublicationState())?"已测试":"草稿"):"已下线")
                :(row.isEnabled()?"已启用":"已停用");
            String source=studio?"SQL Studio":rules.isDefaultCode(code)?"内置模板":"手工 SQL 模板";
            items.add(new Item(code,row.getTitle(),source,status,stale.remove(code),studio?active||draft:row.isEnabled()));
        }
        for(String code:stale)items.add(new Item(code,code,"历史配置","失效或绑定不匹配",true,false));
        items.sort(Comparator.comparing(Item::granted).reversed().thenComparing(Item::code));
        return new View(asset.getName(),String.valueOf(asset.getUpdatedAt()),allowed.isEmpty(),items);
    }

    @Transactional
    public SqlDatasourceConfig change(String id,Change change,String actor){
        if(change==null || change.grant()==null)throw new IllegalArgumentException("请指定授权或撤销操作");
        var asset=assets.findOneById(id).orElseThrow(()->new IllegalArgumentException("数据库资产不存在"));
        var view=describe(asset);
        if(!view.version().equals(change.version()))throw new IllegalArgumentException("资产配置已变化，请刷新授权列表后重试");
        if(view.unrestricted() && (!change.grant() || !change.enableAllowlist()))
            throw new IllegalArgumentException("请先确认启用模板白名单");
        if(change.codes()==null || change.codes().isEmpty())throw new IllegalArgumentException("请勾选模板");
        var selected=new HashSet<>(change.codes());
        var before=codes(asset.getAllowedTemplatesJson());
        var after=new LinkedHashSet<>(before);
        after.remove(NONE);
        for(var item:view.items()){
            if(!selected.remove(item.code()))continue;
            if(change.grant()){
                if(!item.grantable())throw new IllegalArgumentException("不可授权已停用或已下线的模板");
                after.add(item.code());
            } else after.remove(item.code());
        }
        if(!selected.isEmpty())throw new IllegalArgumentException("模板不存在或不适用于当前数据库资产");
        if(after.isEmpty())after.add(NONE);
        if(after.equals(before))throw new IllegalArgumentException("所选模板授权状态未变化");
        var next=encode(after);
        asset.setAllowedTemplatesJson(next);
        assets.saveAndFlush(asset);
        // The database rounds Instant to microseconds. Return that persisted version
        // even when OpenEntityManagerInView reuses this managed instance.
        entities.refresh(asset);
        db.update("insert into mcp_sql_template_grant_audit(id,asset_id,changed_at,actor,asset_name,before_json,after_json) values(?,?,?,?,?,?,?)",
            UUID.randomUUID().toString(),id,System.currentTimeMillis(),actor,asset.getName(),encode(before),next);
        return asset;
    }

    private List<String> difference(Set<String> a,Set<String> b){
        return a.stream().filter(code->!NONE.equals(code)&&!b.contains(code)).toList();
    }

    public List<Audit> history(String id,int page){
        if(page<1 || page>100000)throw new IllegalArgumentException("无效页码");
        return db.query("select * from mcp_sql_template_grant_audit where asset_id=? order by changed_at desc,id desc limit 20 offset ?",(r,n)->{
            var before=codes(r.getString("before_json"));
            var after=codes(r.getString("after_json"));
            return new Audit(r.getLong("changed_at"),r.getString("actor"),r.getString("asset_name"),before.isEmpty(),
                difference(after,before),difference(before,after));
        },id,(page-1)*20);
    }
}
