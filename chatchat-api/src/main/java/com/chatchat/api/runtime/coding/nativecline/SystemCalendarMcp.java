package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.controller.mcp.McpControlPlaneClient;
import com.fasterxml.jackson.databind.*;
import java.time.LocalDate;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Public calendar facts only. No business identity, datasource, SQL or template arguments. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public record SystemCalendarMcp(McpControlPlaneClient client,ObjectMapper json) {
    public static final String SERVER="chatchat-system-calendar-mcp";
    private static final String PATH="/api/v1/dynamic-date-params/trading-calendar/query";
    private static final Map<String,String> METHODS=Map.of(
        "get_calendar_context","Business clock and today's trading and workday flags. Never infer data availability or guess UNKNOWN from weekdays.",
        "is_trading_day","Is this date a maintained market trading day?",
        "get_previous_trading_day","Nearest trading day strictly before date.",
        "get_next_trading_day","Nearest trading day strictly after date.",
        "get_trading_days","Trading dates in the inclusive range.",
        "offset_trading_day","Shift by trading days, excluding the base. Zero returns the maintained base.",
        "is_workday","Is this a system workday? The two-column calendar counts every maintained natural date, including weekends.",
        "offset_workday","Shift by system workdays, excluding the base. Zero returns the maintained base.",
        "get_workdays","System workdays in the inclusive range.");
    private static List<String> fields(String tool) {
        return switch(tool) {
            case "get_calendar_context" -> List.of();
            case "get_trading_days","get_workdays" -> List.of("start","end");
            case "offset_trading_day","offset_workday" -> List.of("date","offset");
            default -> List.of("date");
        };
    }
    public static List<Map<String,Object>> specifications() {
        return METHODS.keySet().stream().sorted().map(name->{
            var props=new LinkedHashMap<String,Object>();
            props.put("market",Map.of("type","string","pattern","^[A-Z][A-Z0-9_-]{0,31}$",
                "description","Unknown markets use SSE. Check returned market."));
            for(String field:fields(name)) props.put(field,field.equals("offset")
                ?Map.of("type","integer","minimum",-3660,"maximum",3660)
                :Map.of("type","string","format","date"));
            return Map.<String,Object>of("name",name,"description",METHODS.get(name),"inputSchema",
                Map.of("type","object","required",fields(name),"additionalProperties",false,"properties",props));
        }).toList();
    }
    public JsonNode call(String name,JsonNode args) {
        var unknown=json.createObjectNode().put("status","UNKNOWN");
        if(!METHODS.containsKey(name) || !args.isObject()) return unknown.put("error","INVALID_QUERY");
        var request=json.createObjectNode().put("tool",name);
        try {
            if(args.size()!=fields(name).size()+(args.has("market")?1:0)) throw new IllegalArgumentException();
            if(args.has("market")) {
                String market=args.path("market").textValue();
                if(market==null || !market.matches("[A-Z][A-Z0-9_-]{0,31}")) throw new IllegalArgumentException();
                request.put("market",market);
            }
            for(String key:fields(name)) {
                var value=args.path(key);
                if(key.equals("offset")) {
                    if(!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < -3660 || value.intValue()>3660)
                        throw new IllegalArgumentException();
                } else {
                    if(!value.isTextual() || !value.asText().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw new IllegalArgumentException();
                    LocalDate.parse(value.textValue());
                }
                request.set(key,value);
            }
        } catch(RuntimeException invalid) {return unknown.put("error","INVALID_QUERY");}
        try {
            var result=client.request("POST",PATH,request);
            if(result==null || !result.isObject() || !Set.of("OK","UNKNOWN").contains(result.path("status").asText())) return unknown;
            for(String key:List.of("status","systemDate","systemTime","timeZone","market","requestedMarket","date","isTradingDay","isWorkday","dates","resultDate"))
                if(result.hasNonNull(key)) unknown.set(key,result.get(key));
        } catch(RuntimeException unavailable) {
            // Do not forward internal service errors or calendar configuration to the model.
        }
        return unknown;
    }
}
