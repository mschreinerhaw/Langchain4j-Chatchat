package com.chatchat.mcpserver.sql.calendar;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/dynamic-date-params/trading-calendar")
@RequiredArgsConstructor
public class TradingCalendarConfigController {
    private final CalendarSyncService calendars;
    private final DynamicDateParamService dynamic;
    private final AdminMenuAccessService access;

    private String admin(HttpServletRequest r){
        if(!access.enabled(r) || !"admin".equalsIgnoreCase(access.username(r)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Platform administrator required");
        return access.username(r);
    }
    @GetMapping("/config")
    public ApiResponse<?> status(HttpServletRequest r){
        admin(r);
        return ApiResponse.success(calendars.status());
    }

    @PostMapping("/sync")
    public ApiResponse<?> sync(HttpServletRequest r,@RequestBody CalendarSyncService.Source source,
                                @RequestParam("revision") long revision,@RequestParam("preview") boolean preview){
        String actor=admin(r);
        return ApiResponse.success(calendars.apply(calendars.database(source),source,"DB",revision,actor,preview));
    }

    @PostMapping("/file")
    public ApiResponse<?> file(HttpServletRequest r,@RequestParam("format") String format,@RequestParam("table") String table,
                               @RequestParam("revision") long revision,@RequestParam("preview") boolean preview)throws IOException{
        String actor=admin(r);
        var data=CalendarFiles.parse(format,r.getInputStream().readNBytes(5_000_001),CalendarData.Kind.of(table));
        return ApiResponse.success(calendars.apply(data,null,format,revision,actor,preview));
    }

    @GetMapping("/excel")
    public ResponseEntity<byte[]> download(HttpServletRequest r,@RequestParam(value="export",defaultValue="false") boolean export,
            @RequestParam(value="table",required=false) String table)throws IOException{
        admin(r);
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename=calendar.xlsx")
            .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .body(CalendarFiles.workbook(export?calendars.snapshot().data():new CalendarData(),table==null?null:CalendarData.Kind.of(table)));
    }

    @PostMapping("/function-test")
    public ApiResponse<?> test(@RequestBody Map<String,String> request){
        String function=request.get("functionName");
        if(function==null || !function.matches("today|natural_date|month|month_start|month_end|trade_date([+-][0-9]+)?"))
            throw new IllegalArgumentException("不支持的日期函数");
        return ApiResponse.success(Map.of("success",true,"functionName",function,"value",dynamic.resolveTokenForSource(null,null,function)));
    }

    @GetMapping("/check")
    public ApiResponse<?> check(@RequestParam(value="date",required=false) LocalDate date){
        LocalDate day=date==null?LocalDate.now():date;
        var snapshot=calendars.snapshot();
        int n=Integer.parseInt(day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        var flags=snapshot.flags(day);
        return ApiResponse.success(new Check(day,flags.trading(),java.util.Objects.toString(snapshot.mapped(CalendarData.Kind.TRADING,n),null),
            flags.workday(),snapshot.mapped(CalendarData.Kind.WORKING,n),
            flags.trading()==null?"日历未覆盖当前日期":flags.trading()?"当前日期是交易日":"当前日期不是交易日"));
    }
    public record Check(LocalDate date,Boolean tradingDay,String mappedTradingDay,Boolean workday,Integer mappedWorkday,String message) {}
}
