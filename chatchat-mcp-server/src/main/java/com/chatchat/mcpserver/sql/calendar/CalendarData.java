package com.chatchat.mcpserver.sql.calendar;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** A row maps one natural date to the current or preceding open date. */
final class CalendarData {
    enum Kind {
        TRADING("t_ld_trading_calendar","JYR"), WORKING("t_ld_working_calendar","GZR");
        final String table,day;
        final List<String> columns;
        Kind(String table,String day) {
            this.table=table;
            this.day=day;
            columns=List.of("ZRR",day,"ND","JD","YF_XH","XQ","NY","NZ","XQ_XH");
        }
        static Kind of(String table){
            for(var k:values())if(k.table.equalsIgnoreCase(table))return k;
            throw new IllegalArgumentException("文件仅支持交易日历表和工作日历表");
        }
    }
    final Map<Kind,TreeMap<Integer,Integer[]>> rows=new EnumMap<>(Kind.class);
    static LocalDate date(int n){
        try{
            if(n<10000101 || n>99991231)throw new IllegalArgumentException();
            return LocalDate.parse(Integer.toString(n),DateTimeFormatter.BASIC_ISO_DATE);
        }catch(RuntimeException e){throw new IllegalArgumentException("无效日期 "+n+"，请使用 yyyyMMdd");}
    }
    void add(Kind kind,Integer[] row){
        if(row.length!=9 || row[0]==null || row[1]==null)throw new IllegalArgumentException("ZRR 和 "+kind.day+" 不能为空");
        date(row[0]);date(row[1]);
        if(row[1]>row[0])throw new IllegalArgumentException(kind.day+" 不能晚于自然日 "+row[0]);
        var table=rows.computeIfAbsent(kind,k->new TreeMap<>());
        if(table.putIfAbsent(row[0],row)!=null)throw new IllegalArgumentException(kind.table+" 自然日重复 "+row[0]);
        if(table.size()>100000)throw new IllegalArgumentException("单张日历最多 10 万行");
    }
    void validate(){
        if(rows.isEmpty())throw new IllegalArgumentException("未读取到日历数据");
        rows.forEach((kind,table)->{
            if(table.size()>100000)throw new IllegalArgumentException("单张日历最多 10 万行");
            Integer previous=null;
            for(Integer[] row:table.values()){
                if(previous!=null && row[0].intValue()!=row[1].intValue() && !previous.equals(row[1]))
                    throw new IllegalArgumentException(kind.day+" 映射与前一日不一致 "+row[0]);
                if(!row[0].equals(table.lastKey()) && !table.containsKey(Integer.parseInt(date(row[0]).plusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE))))
                    throw new IllegalArgumentException(kind.table+" 自然日不连续，请检查 "+row[0]+" 之后的数据");
                previous=row[1];
            }
        });
    }
}
