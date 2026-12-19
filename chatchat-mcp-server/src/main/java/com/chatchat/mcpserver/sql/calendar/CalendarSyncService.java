package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.mcpserver.sql.calendar.CalendarData.Kind;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.metadata.external.ImportNamespaces;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class CalendarSyncService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SqlDatasourceConfigService assets;
    private final DynamicJdbcDriverLoader drivers;
    private volatile Snapshot cache;

    public record Source(String assetId,String database,int minutes) {}
    public record State(Source source,String mode,long updated,long due,String status,long revision) {}
    public record Coverage(int count,Integer start,Integer end) {}
    public record Status(State state,Coverage trading,Coverage working) {}
    record Snapshot(long revision,CalendarData data) {
        Integer mapped(Kind kind,int date){
            var table=data.rows.get(kind);
            var row=table==null?null:table.get(date);
            return row==null?null:row[1];
        }
        DynamicDateParamService.CalendarFlags flags(LocalDate day){
            int n=number(day);
            Integer trade=mapped(Kind.TRADING,n),work=mapped(Kind.WORKING,n);
            return new DynamicDateParamService.CalendarFlags(trade==null?null:n==trade,work==null?null:n==work);
        }
        int offset(int n,int offset){
            Integer mapped=mapped(Kind.TRADING,n);
            if(mapped==null)throw missing(n);
            if(offset==0)return mapped;
            if(offset < -100000 || offset>100000)throw new IllegalArgumentException("交易日偏移超出范围");
            LocalDate day=CalendarData.date(n);
            for(int remaining=Math.abs(offset);remaining>0;){
                day=day.plusDays(Integer.signum(offset));
                int current=number(day);
                Integer value=mapped(Kind.TRADING,current);
                if(value==null)throw missing(current);
                if(current==value)remaining--;
            }
            return number(day);
        }
        private static int number(LocalDate date){return Integer.parseInt(date.format(DateTimeFormatter.BASIC_ISO_DATE));}
        private static IllegalStateException missing(int date){return new IllegalStateException("交易日历未覆盖 "+date);}
    }

    @PostConstruct void init(){
        for(var kind:Kind.values()){
            db.execute("create table if not exists "+kind.table+" (ZRR integer not null,"+kind.day+
                " integer not null,ND integer,JD integer,YF_XH integer,XQ integer,NY integer,NZ integer,XQ_XH integer,primary key(ZRR,"+kind.day+"))");
        }
        db.execute("""
            create table if not exists mcp_calendar_sync(
            id integer primary key, asset_id varchar(64), database_name varchar(260), minutes integer not null,
            source_mode varchar(16) not null, updated bigint not null, due bigint not null, status varchar(20) not null, revision bigint not null)
            """);
        db.update("insert into mcp_calendar_sync select 1,null,null,0,'NONE',0,0,'EMPTY',0 where not exists(select 1 from mcp_calendar_sync where id=1)");
    }

    private State state(boolean lock){
        return db.queryForObject("select * from mcp_calendar_sync where id=1"+(lock?" for update":""),(r,n)->
            new State(new Source(r.getString("asset_id"),r.getString("database_name"),r.getInt("minutes")),
                r.getString("source_mode"),r.getLong("updated"),r.getLong("due"),r.getString("status"),r.getLong("revision")));
    }

    Snapshot snapshot(){
        var last=cache;
        if(last!=null && last.revision()==state(false).revision())return last;
        return tx.execute(t->{
            var current=state(true);
            var data=new CalendarData();
            for(var kind:Kind.values()){
                db.query("select "+String.join(",",kind.columns)+" from "+kind.table+" order by ZRR",
                    (RowCallbackHandler)r->data.add(kind,readRow(r)));
            }
            if(!data.rows.isEmpty())data.validate();
            var next=new Snapshot(current.revision(),data);
            cache=next;
            return next;
        });
    }

    private static Integer[] readRow(java.sql.ResultSet r)throws SQLException{
        Integer[] values=new Integer[9];
        for(int i=0;i<9;i++){
            var value=r.getBigDecimal(i+1);
            if(value!=null)values[i]=value.intValueExact();
        }
        return values;
    }

    private static Coverage coverage(CalendarData data,Kind kind){
        var table=data.rows.get(kind);
        return table==null?new Coverage(0,null,null):new Coverage(table.size(),table.firstKey(),table.lastKey());
    }
    Status status(){
        var data=snapshot().data();
        return new Status(state(false),coverage(data,Kind.TRADING),coverage(data,Kind.WORKING));
    }

    CalendarData database(Source input){
        if(input==null || input.assetId()==null || input.database()==null || input.database().isBlank()
            || input.minutes()<0 || input.minutes()>10080)throw new IllegalArgumentException("请选择数据库资产、数据库及有效同步周期");
        var asset=assets.getEnabled(input.assetId());
        var data=new CalendarData();
        try(var c=drivers.createDataSource(asset.getJdbcUrl(),asset.getUsername(),asset.getPassword(),asset.getDriverClass()).getConnection()){
            c.setReadOnly(true);
            c.setAutoCommit(false);
            String prefix=ImportNamespaces.prefix(c,asset,input.database());
            for(var kind:Kind.values()){
                try(var stmt=c.prepareStatement("select "+String.join(",",kind.columns)+" from "+prefix+kind.table+" order by ZRR")){
                    stmt.setQueryTimeout(60);
                    stmt.setFetchSize(512);
                    try(var r=stmt.executeQuery()){
                        while(r.next())data.add(kind,readRow(r));
                    }
                }
                if(!data.rows.containsKey(kind))throw new IllegalArgumentException(kind.table+" 未读取到数据");
            }
            c.rollback();
        }catch(SQLException e){throw new IllegalArgumentException("请核对所选库的两张日历表、九列定义及只读权限");}
        data.validate();
        return data;
    }

    Status apply(CalendarData input,Source source,String mode,long revision,String actor,boolean preview){
        input.validate();
        if(source==null){
            var previous=snapshot().data();
            var combined=new CalendarData();
            input.rows.forEach((kind,rows)->{
                var table=new TreeMap<>(previous.rows.getOrDefault(kind,new TreeMap<>()));
                table.putAll(rows);
                combined.rows.put(kind,table);
            });
            combined.validate();
        }
        if(preview)return new Status(state(false),coverage(input,Kind.TRADING),coverage(input,Kind.WORKING));
        tx.executeWithoutResult(t->{
            State before=state(true);
            if(before.revision()!=revision)throw new IllegalStateException("日历已更新，请刷新确认后重试");
            for(var entry:input.rows.entrySet()){
                var kind=entry.getKey();
                var rows=entry.getValue();
                if(source==null){
                    db.update("delete from "+kind.table+" where ZRR between ? and ?",rows.firstKey(),rows.lastKey());
                }else db.update("delete from "+kind.table);
                db.batchUpdate("insert into "+kind.table+" ("+String.join(",",kind.columns)+") values (?,?,?,?,?,?,?,?,?)",
                    rows.values(),500,(p,row)->{for(int i=0;i<9;i++)p.setObject(i+1,row[i]);});
            }
            long now=System.currentTimeMillis();
            var config=source==null?new Source(before.source().assetId(),before.source().database(),0):source;
            db.update("update mcp_calendar_sync set asset_id=?,database_name=?,minutes=?,source_mode=?,updated=?,due=?,status='OK',revision=revision+1 where id=1",
                config.assetId(),config.database(),config.minutes(),mode,now,config.minutes()==0?0:now+60000L*config.minutes());
        });
        log.info("Calendar update actor={} mode={} revision={} trading={} working={}",actor,mode,revision+1,
            coverage(input,Kind.TRADING),coverage(input,Kind.WORKING));
        return status();
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void scheduled(){
        State current=state(false);
        if(current.due()==0 || current.due()>System.currentTimeMillis())return;
        try{
            apply(database(current.source()),current.source(),"DB",current.revision(),"scheduler",false);
        }catch(RuntimeException ex){
            db.update("update mcp_calendar_sync set status='FAILED',due=? where id=1 and revision=?",
                System.currentTimeMillis()+300000,current.revision());
            log.warn("Calendar scheduled sync failed, retained revision={}",current.revision());
        }
    }
}
