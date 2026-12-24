package com.chatchat.api.runtime.coding.monitor;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/** Diagnostic only. Match completed periods within a native session. Never decide execution or billing. */
final class CycleUsage {
    private record Scope(String view, String session) {}
    private record Step(String key, long end) {}
    private record Usage(long end, long tokens) {}
    private static final class Window {
        final Map<String,String> starts = new HashMap<>();
        final List<Step> steps = new ArrayList<>();
        final List<Usage> meters = new ArrayList<>();
        final List<long[]> intervals = new ArrayList<>();
        int width, offset;

        void reset() {
            width = offset = 0;
            steps.clear();
        }

        void append(String key, long end) {
            if (key.isBlank() || end <= 0) { reset(); return; }
            int size = steps.size();
            if (size > 0 && steps.get(size-1).end() > end) { reset(); size=0; }
            if (width > 0 && !steps.get(size-width).key().equals(key)) {
                width = offset = 0;
            }
            steps.add(new Step(key,end));
            if (steps.size()>36) steps.remove(0);
            size=steps.size();
            if (width>0) {
                if (++offset < width) return;
                offset=0;
            } else {
                for (int n=1; n<=12 && 2*n<=size; n++) {
                    int length=n==1?3:2*n;
                    if (size<length) continue;
                    boolean same=true;
                    for(int i=size-length+n; i<size; i++)
                        if(!steps.get(i).key().equals(steps.get(i-n).key())) { same=false; break; }
                    if(same) { width=n; break; }
                }
                if (width==0) return;
            }
            long start=steps.get(size-width-1).end();
            if (!intervals.isEmpty() && start<intervals.get(intervals.size()-1)[1]) return;
            intervals.add(new long[]{start,end,width});
        }
    }

    private final Map<Scope,Window> windows=new HashMap<>();
    void observe(String view, String type, Map<String,Object> event) {
        String session=Objects.toString(event.get("sessionId"),"");
        if(session.isBlank()) return;
        var w=windows.computeIfAbsent(new Scope(view,session), k->new Window());
        String call=Objects.toString(event.get("toolCallId"),"");
        if ("tool.started".equals(type)) {
            if(!call.isBlank()) w.starts.put(call,Objects.toString(event.get("argumentSha256"),
                    Objects.toString(event.get("retryTarget"),"")));
            return;
        }
        long time;
        try { time=Instant.parse(Objects.toString(event.get("nativeOccurredAt"),"")).toEpochMilli(); }
        catch(DateTimeParseException invalid) { time=0; }
        if ("model.request.completed".equals(type)) {
            if(time>0 && event.get("usage") instanceof Map<?,?> u && u.get("inputTokens") instanceof Number in
                    && u.get("outputTokens") instanceof Number out)
                w.meters.add(new Usage(time,in.longValue()+out.longValue()));
            return;
        }
        String target=w.starts.remove(call);
        String tool=Objects.toString(event.get("tool"),"");
        String digest=Objects.toString(event.get("resultSha256"),"");
        boolean sql=Set.of("runtime_python_analysis_query","runtime_python_analysis_explore").contains(tool);
        if (!"tool.completed".equals(type) || target==null || target.isBlank() || tool.isBlank()
                || (sql ? !"reused".equals(event.get("sqlComputation")) : digest.isBlank())) {
            w.reset(); return;
        }
        w.append(tool+"/"+target+"/"+(sql?"":digest),time);
    }

    void addTo(Map<String,Long> totals) {
        for(var w:windows.values()) {
            if(w.intervals.isEmpty())continue;
            w.meters.sort(Comparator.comparingLong(Usage::end));
            int index=0;
            for(var span:w.intervals) {
                totals.merge("repeatCycles",1L,Long::sum);
                totals.merge("cycleCalls",span[2],Long::sum);
                totals.merge("cycleMs",span[1]-span[0],Long::sum);
                while(index<w.meters.size() && w.meters.get(index).end()<=span[1]) {
                    var u=w.meters.get(index++);
                    if(u.end()>span[0]) totals.merge("cycleTokens",u.tokens(),Long::sum);
                }
            }
        }
    }
}
