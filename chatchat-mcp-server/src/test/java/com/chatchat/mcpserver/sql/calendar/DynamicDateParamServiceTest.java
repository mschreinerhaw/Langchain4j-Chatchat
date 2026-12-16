package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig;

import com.chatchat.tools.builtin.DatabaseToolProperties;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DynamicDateParamServiceTest {

    private final DynamicDateParamService service = new DynamicDateParamService(
        new DynamicJdbcDriverLoader(new DatabaseToolProperties()),
        Clock.fixed(Instant.parse("2026-07-07T00:00:00Z"), ZoneId.of("Asia/Shanghai"))
    );

    @Test
    void resolvesNaturalDateAndMonthSqlPlaceholdersWithoutTradingCalendar() {
        String sql = service.resolveSqlPlaceholders(
            "select ${today} today_value, ${month} month_value, ${month_start} month_start, ${month_end} month_end",
            null
        );

        assertThat(sql).isEqualTo(
            "select 20260707 today_value, 202607 month_value, 20260701 month_start, 20260731 month_end"
        );
    }

    @Test
    void enrichesCurrentTradeDateAndResolvesTradeDateOffsetsFromCalendarTable() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:dynamic_trade_days;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("create schema dsc_cfg");
            statement.execute("create table dsc_cfg.t_xtjyr (ZRR int primary key, JYR int not null)");
            statement.execute("insert into dsc_cfg.t_xtjyr (ZRR, JYR) values " +
                "(20260703, 20260703), " +
                "(20260704, 20260703), " +
                "(20260705, 20260703), " +
                "(20260706, 20260706), " +
                "(20260707, 20260707), " +
                "(20260708, 20260708)");
        }

        SqlDatasourceConfig datasource = datasource(jdbcUrl);
        Map<String, Object> parameters = service.enrichParameters(
            Map.of(
                "previous_trade_date", "${trade_date-1}",
                "next_trade_date", "{{trade_date+1}}"
            ),
            datasource,
            "select * from customer_asset where stat_date = :trade_date"
        );
        String sql = service.resolveSqlPlaceholders(
            "select * from customer_asset where stat_date = ${trade_date-1}",
            datasource
        );

        assertThat(parameters)
            .containsEntry("today", "20260707")
            .containsEntry("natural_date", "20260707")
            .containsEntry("month", "202607")
            .containsEntry("month_start", "20260701")
            .containsEntry("month_end", "20260731")
            .containsEntry("trade_date", "20260707")
            .containsEntry("previous_trade_date", "20260706")
            .containsEntry("next_trade_date", "20260708");
        assertThat(sql).isEqualTo("select * from customer_asset where stat_date = 20260706");
    }

    @Test
    void checksTradingDayAndRejectsDatesMissingFromMcpCalendarResult() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:trading_day_check;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("create table trading_calendar (natural_day int primary key, trading_day int not null)");
            statement.execute("insert into trading_calendar values " +
                "(20260710, 20260710), (20260711, 20260710), (20260712, 20260710), (20260713, 20260713)");
        }
        SqlDatasourceConfig datasource = datasource(jdbcUrl);
        TradingCalendarConfig config = new TradingCalendarConfig();
        config.setEnabled(true);
        config.setDatasourceId(datasource.getId());
        config.setSqlTemplate("select natural_day, trading_day from trading_calendar order by natural_day");
        TradingCalendarConfigService configService = mock(TradingCalendarConfigService.class);
        when(configService.current()).thenReturn(config);
        when(configService.datasource(config)).thenReturn(datasource);
        DynamicDateParamService calendarService = new DynamicDateParamService(
            new DynamicJdbcDriverLoader(new DatabaseToolProperties()), configService,
            Clock.fixed(Instant.parse("2026-07-11T00:00:00Z"), ZoneId.of("Asia/Shanghai"))
        );

        assertThat(calendarService.checkTradingDay(LocalDate.of(2026, 7, 10)).tradingDay()).isTrue();
        assertThat(calendarService.checkTradingDay(LocalDate.of(2026, 7, 11)).tradingDay()).isFalse();
        // HTTP query workflows have no JDBC datasource but use the same configured calendar for system parameters.
        assertThat(calendarService.resolveTokenForSource(null, null, "trade_date")).isEqualTo("20260710");
        assertThat(calendarService.resolveTokenForSource(null, null, "trade_date+1")).isEqualTo("20260713");
        assertThatThrownBy(() -> calendarService.checkTradingDay(LocalDate.of(2026, 7, 14)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("不包含日期");
    }

    @Test
    void explicitMakeupDaysAndHolidayFlagsAreIndependentOfTrading() {
        var ds=datasource("jdbc:h2:mem:calendar_flags;DB_CLOSE_DELAY=-1");
        var config=new TradingCalendarConfig();
        config.setEnabled(true);
        config.setSqlTemplate("select * from (values (20260710,20260710,1),(20260711,20260710,1),"
            +"(20260712,20260710,0),(20260713,20260710,0),(20260714,20260714,1),"
            +"(20260716,20260716,null)) t(zrr,jyr,is_workday) order by zrr");
        var settings=mock(TradingCalendarConfigService.class);
        when(settings.current()).thenReturn(config);
        when(settings.datasource(config)).thenReturn(ds);
        var clock=Clock.fixed(Instant.parse("2026-07-10T17:00:00Z"),ZoneId.of("Asia/Shanghai"));
        var dates=new DynamicDateParamService(new DynamicJdbcDriverLoader(new DatabaseToolProperties()),settings,clock);
        var service=new SystemCalendarQuery(null,dates,"",clock);
        var sat=LocalDate.of(2026,7,11);
        var tue=sat.plusDays(3);
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_calendar_context",null,null,null,null,null)))
            .containsEntry("systemDate","2026-07-11").containsEntry("isTradingDay",false)
            .containsEntry("isWorkday",true).doesNotContainKeys("dataDate","dataAvailability");
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_previous_trading_day",null,sat,null,null,null)))
            .containsEntry("resultDate","2026-07-10");
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_next_trading_day",null,sat,null,null,null)))
            .containsEntry("resultDate","2026-07-14");
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_workday",null,tue,null,null,-1)))
            .containsEntry("resultDate","2026-07-11");
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_workdays",null,null,sat,tue,null)))
            .containsEntry("dates",java.util.List.of("2026-07-11","2026-07-14"));
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_trading_days",null,null,sat,tue,null)))
            .containsEntry("dates",java.util.List.of("2026-07-14"));
        assertThat(service.lookup(new SystemCalendarQuery.Request("is_workday",null,tue.plusDays(2),null,null,null)))
            .containsEntry("status","UNKNOWN");
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_trading_day",null,tue,null,null,1)))
            .containsEntry("status","UNKNOWN").doesNotContainKey("resultDate");
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_trading_days",null,null,sat,tue.plusDays(2),null)))
            .containsEntry("status","UNKNOWN").doesNotContainKey("dates");
    }

    @Test void onlyTradingDatesAreDefaultWorkdaysAndOnlyAbsentMarketsUseShanghai() {
        var settings=mock(TradingCalendarConfigService.class);
        var config=new TradingCalendarConfig();
        config.setEnabled(true);
        config.setSqlTemplate("select * from (values (20260710,20260710),(20260711,20260710),"
            +"(20260712,20260710),(20260713,20260713),(20260715,20260713)) t(zrr,jyr) order by zrr");
        when(settings.current()).thenReturn(config);
        when(settings.datasource(config)).thenReturn(datasource("jdbc:h2:mem:zrr;DB_CLOSE_DELAY=-1"));
        var clock=Clock.fixed(Instant.parse("2026-07-10T17:00:00Z"),ZoneId.of("Asia/Shanghai"));
        var dates=new DynamicDateParamService(new DynamicJdbcDriverLoader(new DatabaseToolProperties()),settings,clock);
        var markets=mock(com.chatchat.mcpserver.datacapability.calendar.TradingCalendarService.class);
        when(markets.maintained("HKEX")).thenReturn(true);
        var service=new SystemCalendarQuery(markets,dates,"",clock);
        var fri=LocalDate.of(2026,7,10);
        var mon=fri.plusDays(3);
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_calendar_context","UNLISTED",null,null,null,null)))
            .containsEntry("market","SSE").containsEntry("requestedMarket","UNLISTED")
            .containsEntry("isWorkday",false).containsEntry("isTradingDay",false).containsEntry("status","OK")
            .doesNotContainKeys("dataAvailability","dataDate");
        assertThat(service.lookup(new SystemCalendarQuery.Request("get_workdays",null,null,fri,mon,null)))
            .containsEntry("dates",java.util.List.of("2026-07-10","2026-07-13"));
        assertThat(service.lookup(new SystemCalendarQuery.Request("is_workday",null,fri,null,null,null)))
            .containsEntry("isWorkday",true);
        assertThat(service.lookup(new SystemCalendarQuery.Request("is_workday",null,fri.plusDays(5),null,null,null)))
            .containsEntry("isWorkday",false);
        assertThat(service.lookup(new SystemCalendarQuery.Request("is_workday",null,mon.plusDays(1),null,null,null)))
            .containsEntry("status","UNKNOWN");
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_workday","SSE",fri,null,null,1)))
            .containsEntry("resultDate",mon.toString());
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_workday","SSE",mon,null,null,-1)))
            .containsEntry("resultDate",fri.toString());
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_workday","SSE",fri.plusDays(1),null,null,0)))
            .containsEntry("resultDate",fri.plusDays(1).toString());
        assertThat(service.lookup(new SystemCalendarQuery.Request("offset_workday",null,mon,null,null,2)))
            .containsEntry("status","UNKNOWN").doesNotContainKey("resultDate");
        when(markets.day("HKEX",fri)).thenThrow(new IllegalArgumentException());
        assertThat(service.lookup(new SystemCalendarQuery.Request("is_trading_day","HKEX",fri,null,null,null)))
            .containsEntry("status","UNKNOWN").containsEntry("market","HKEX").doesNotContainKey("requestedMarket");
    }

    private SqlDatasourceConfig datasource(String jdbcUrl) {
        SqlDatasourceConfig datasource = new SqlDatasourceConfig();
        datasource.setId("ds-trade");
        datasource.setName("trade-day-db");
        datasource.setJdbcUrl(jdbcUrl);
        datasource.setUsername("sa");
        datasource.setPassword("");
        datasource.setDatabaseType("h2");
        return datasource;
    }
}
