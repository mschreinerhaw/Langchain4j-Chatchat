package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.mcpserver.sql.datasource.*;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CalendarSyncTest {
    final DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    final JdbcTemplate db=new JdbcTemplate(ds);
    final SqlDatasourceConfigService assets=mock(SqlDatasourceConfigService.class);
    final DynamicJdbcDriverLoader drivers=mock(DynamicJdbcDriverLoader.class);
    final CalendarSyncService service=new CalendarSyncService(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),assets,drivers);
    static final String SQL="""
        INSERT INTO `t_ld_trading_calendar` VALUES
          (20261218,20261218,2026,4,12,5,202612,202651,51),
          (20261219,20261218,2026,4,12,6,202612,202651,51),
          (20261220,20261218,2026,4,12,0,202612,202651,51),
          (20261221,20261221,2026,4,12,1,202612,202652,52);
        INSERT INTO t_ld_working_calendar(GZR,ZRR) VALUES ('20261219',20261219),(20261219,20261220);
        """;
    @BeforeEach void setup(){service.init();}
    CalendarData parse(String sql){return CalendarFiles.parse("SQL",sql.getBytes(StandardCharsets.UTF_8));}
    @Test void independentCoverageAndOffsets()throws Exception{
        service.apply(parse(SQL),null,"SQL",0,"admin",false);
        var snapshot=service.snapshot();
        var sat=LocalDate.of(2026,12,19);
        assertFalse(snapshot.flags(sat).trading());
        assertTrue(snapshot.flags(sat).workday());
        assertNull(snapshot.flags(sat.minusDays(1)).workday());
        assertEquals(20261218,snapshot.offset(20261219,0));
        assertEquals(20261218,snapshot.offset(20261219,-1));
        assertEquals(20261221,snapshot.offset(20261219,1));
        assertThrows(IllegalStateException.class,()->snapshot.offset(20261219,2));
        var dynamic=new DynamicDateParamService(drivers,Clock.fixed(Instant.parse("2026-12-19T08:00:00Z"),ZoneOffset.UTC));
        var f=DynamicDateParamService.class.getDeclaredField("syncedCalendar");f.setAccessible(true);f.set(dynamic,service);
        assertEquals("20261221",dynamic.resolveTokenForSource(new SqlDatasourceConfig(),null,"trade_date+1"));
        assertTrue(dynamic.maintainedCalendar().apply(sat).workday());
        service.apply(parse("insert into t_ld_working_calendar(ZRR,GZR) values(20261219,20261218),(20261220,20261218)"),null,"SQL",1,"admin",false);
        assertFalse(dynamic.maintainedCalendar().apply(sat).workday());
        assertEquals(4,service.status().trading().count());
    }
    @Test void excelAndValidation()throws Exception{
        var data=CalendarFiles.parse("EXCEL",CalendarFiles.workbook(parse(SQL)));
        service.apply(data,null,"EXCEL",0,"admin",true);
        assertEquals(0,service.status().trading().count());
        service.apply(data,null,"EXCEL",0,"admin",false);
        assertEquals(202651,db.queryForObject("select NZ from t_ld_trading_calendar where ZRR=20261218",Integer.class));
        assertThrows(IllegalStateException.class,()->service.apply(data,null,"EXCEL",0,"admin",false));
        assertThrows(IllegalArgumentException.class,()->parse("delete from t_ld_trading_calendar"));
        assertThrows(IllegalArgumentException.class,()->parse(SQL+SQL));
        assertThrows(IllegalArgumentException.class,()->parse(SQL.replace("20261218","20260230")));
        assertThrows(IllegalArgumentException.class,()->parse(SQL.replace("20261221,20261221","20261222,20261222")).validate());
        assertThrows(IllegalArgumentException.class,()->service.apply(parse("insert into t_ld_working_calendar(ZRR,GZR) values(20261221,20261218)"),null,"SQL",1,"admin",false));
        assertEquals(1,service.status().state().revision());
    }
    @Test void scheduledFailureKeepsPreviousSnapshot()throws Exception{
        service.apply(parse(SQL),null,"SQL",0,"admin",false);
        var cfg=new SqlDatasourceConfig();cfg.setMetadataScopeValue("FEED");
        when(assets.getEnabled("asset")).thenReturn(cfg);
        when(drivers.createDataSource(any(),any(),any(),any())).thenReturn(ds);
        db.execute("create schema FEED");
        for(var k:CalendarData.Kind.values())db.execute("create table FEED."+k.table+" as select * from "+k.table);
        var input=new CalendarSyncService.Source("asset","FEED",60);
        service.apply(service.database(input),input,"DB",1,"admin",false);
        db.update("delete from FEED.t_ld_working_calendar");
        db.update("update mcp_calendar_sync set due=1");
        service.scheduled();
        assertEquals("FAILED",service.status().state().status());
        assertEquals(2,service.status().working().count());
    }

    @Test void singleTableFilesNeverModifyOtherCalendar() throws Exception {
        var trade=CalendarData.Kind.TRADING;
        var work=CalendarData.Kind.WORKING;
        var original=parse(SQL);
        assertThrows(IllegalArgumentException.class,()->CalendarFiles.parse("SQL",SQL.getBytes(StandardCharsets.UTF_8),trade));
        var combined=CalendarFiles.workbook(original);
        var selected=CalendarFiles.parse("EXCEL",combined,work);
        assertEquals(java.util.Set.of(work),selected.rows.keySet());
        var single=CalendarFiles.workbook(original,trade);
        assertThrows(IllegalArgumentException.class,()->CalendarFiles.parse("EXCEL",single,work));
        service.apply(CalendarFiles.parse("EXCEL",single,trade),null,"EXCEL",0,"admin",false);
        service.apply(selected,null,"EXCEL",1,"admin",false);
        assertEquals(4,service.snapshot().data().rows.get(trade).size());
        assertEquals(2,service.snapshot().data().rows.get(work).size());
    }
}
