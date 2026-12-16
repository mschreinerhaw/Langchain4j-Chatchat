package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.datacapability.calendar.TradingCalendarService;
import com.chatchat.mcpserver.sql.calendar.DynamicDateParamService.CalendarFlags;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.*;
import org.springframework.web.bind.annotation.*;

/** Read-only view of the configured JDBC calendar and the existing per-market registry. */
@RestController
@RequestMapping("/api/v1/dynamic-date-params/trading-calendar")
public final class SystemCalendarQuery {
    private static final String SHANGHAI = "SSE";
    private final TradingCalendarService markets;
    private final DynamicDateParamService central;
    private final Clock clock;
    private final String defaultMarket;

    @Autowired
    public SystemCalendarQuery(TradingCalendarService markets,DynamicDateParamService central,
            @Value("${chatchat.calendar.default-market:}") String defaultMarket,
            @Value("${chatchat.calendar.business-zone:${spring.jackson.time-zone:${TZ:Asia/Shanghai}}}") String zone) {
        this(markets,central,defaultMarket,Clock.system(ZoneId.of(zone)));
    }
    SystemCalendarQuery(TradingCalendarService markets,DynamicDateParamService central,String defaultMarket,Clock clock) {
        this.markets=markets;
        this.central=central;
        this.defaultMarket=defaultMarket;
        this.clock=clock;
    }

    public record Request(String tool,String market,LocalDate date,LocalDate start,LocalDate end,Integer offset) {}

    @PostMapping("/query")
    public ApiResponse<Map<String,Object>> query(@RequestBody Request input) {
        return ApiResponse.success(lookup(input));
    }

    Map<String,Object> lookup(Request input) {
        var result=new LinkedHashMap<String,Object>();
        String market=input.market()==null?defaultMarket:input.market();
        var now=ZonedDateTime.now(clock);
        result.put("market",market.isEmpty()?SHANGHAI:market);
        result.put("timeZone",clock.getZone().getId());
        result.put("status","UNKNOWN");
        boolean context="get_calendar_context".equals(input.tool());
        if(context) {
            result.put("systemDate",now.toLocalDate().toString());
            result.put("systemTime",now.toOffsetDateTime().toString());
            result.put("isTradingDay","UNKNOWN");
            result.put("isWorkday","UNKNOWN");
        }
        try {
            if(input.market()!=null) TradingCalendarService.market(market);
            // Only an absent market may fall back. Missing dates in a known market stay unknown.
            if(SHANGHAI.equals(market) && defaultMarket.isEmpty()) market="";
            if(!market.isEmpty() && !markets.maintained(market)) {
                if(!SHANGHAI.equals(market)) result.put("requestedMarket",market);
                result.put("market",SHANGHAI);
                market=SHANGHAI.equals(market) || defaultMarket.isEmpty() || !markets.maintained(SHANGHAI) ? "" : SHANGHAI;
            }
            boolean work=switch(input.tool()) {
                case "get_workdays","is_workday","offset_workday" -> true;
                case "get_calendar_context","get_trading_days","is_trading_day","offset_trading_day",
                     "get_next_trading_day","get_previous_trading_day" -> false;
                default -> throw new IllegalArgumentException();
            };
            boolean range=Set.of("get_workdays","get_trading_days").contains(input.tool());
            LocalDate date=context?now.toLocalDate():range?input.start():input.date();
            if(date==null || date.getYear()<1000 || date.getYear()>9999) return result;
            int offset=switch(input.tool()) {
                case "get_previous_trading_day" -> -1;
                case "get_next_trading_day" -> 1;
                case "offset_trading_day","offset_workday" -> Objects.requireNonNull(input.offset());
                default -> 0;
            };
            if(offset < -3660 || offset > 3660) return result;
            LocalDate end=range?input.end():date;
            if(end==null || end.isBefore(date) || end.isAfter(date.plusYears(10))) return result;
            if(!range) result.put("date",date.toString());
            if(!market.isEmpty() && !work && Math.abs(offset)==1) {
                result.put("resultDate",markets.adjacent(market,date,offset>0).getDate().toString());
            } else {
                int direction=offset<0?-1:1;
                var limit=offset==0?end:date.plusYears(10L*direction);
                var view=view(market,date,limit);
                var flags=view.apply(date);
                if(context) {
                    if(flags==null) return result;
                    if(flags.trading()!=null) result.put("isTradingDay",flags.trading());
                    if(flags.workday()!=null) result.put("isWorkday",flags.workday());
                    if(flags.trading()==null || flags.workday()==null) return result;
                } else if(range) {
                    var dates=new ArrayList<String>();
                    for(LocalDate day=date;!day.isAfter(end);day=day.plusDays(1))
                        if(flag(view.apply(day),work)) dates.add(day.toString());
                    result.put("dates",dates);
                } else {
                    boolean current=flag(flags,work);
                    if(input.tool().startsWith("is_")) result.put(work?"isWorkday":"isTradingDay",current);
                    else {
                        int remaining=Math.abs(offset);
                        while(remaining>0) {
                            if(date.equals(limit)) return result;
                            date=date.plusDays(direction);
                            if(flag(view.apply(date),work)) remaining--;
                        }
                        result.put("resultDate",date.toString());
                    }
                }
            }
            result.put("status","OK");
        } catch(RuntimeException unavailable) {
            // A missing row, flag or unavailable source must not be converted to a closed day.
        }
        return result;
    }

    private static boolean flag(CalendarFlags flags,boolean work) {
        return Boolean.TRUE.equals(Objects.requireNonNull(work?flags.workday():flags.trading()));
    }
    private Function<LocalDate,CalendarFlags> view(String market,LocalDate date,LocalDate limit) {
        if(market.isEmpty()) return central.maintainedCalendar();
        if(date.equals(limit)) return d->{
            var row=markets.day(market,d);
            return new CalendarFlags(row.isTrading(),row.getWorkday());
        };
        var days=new HashMap<LocalDate,CalendarFlags>();
        for(var row:markets.range(market,date.isBefore(limit)?date:limit,date.isBefore(limit)?limit:date))
            days.put(row.getDate(),new CalendarFlags(row.isTrading(),row.getWorkday()));
        return days::get;
    }
}
