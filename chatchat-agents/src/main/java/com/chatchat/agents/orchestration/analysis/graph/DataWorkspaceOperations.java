package com.chatchat.agents.orchestration.analysis.graph;

import com.chatchat.agents.orchestration.analysis.dataset.*;
import com.chatchat.agents.orchestration.analysis.dataset.AnalysisEvidenceCoordinator.Dataset;
import com.chatchat.agents.orchestration.analysis.context.*;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.analysis.AnalysisEvidenceSpillStore;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import java.math.*;
import java.util.*;

/** Scoped data execution, without another Agent loop, business partitioning or automatic synthesis. */
public final class DataWorkspaceOperations {
    private final Map<String,Dataset> datasets;
    private final AnalysisEvidenceSpillStore store;
    private final GovernanceIsolationScope scope;
    private final Runnable guard;
    private final Map<String,Object> metadata;
    public DataWorkspaceOperations(Map<String,Dataset> datasets, AnalysisEvidenceSpillStore store,
        GovernanceIsolationScope scope, Runnable guard,
        Map<String,Object> metadata) {
        this.datasets = datasets; this.store = store; this.scope = scope;
        this.guard = guard; this.metadata = metadata;
    }
    public Map<String,String> capabilities() {
        return Map.of(
            "CATALOG", "{operation,offset:0,limit:1..20}: discover scoped source/result handles and field names, with continuation",
            "QUERY_DATASET", "{operation,datasetReference,groupBy:[],aggregates:[{as,function:COUNT|SUM|AVG|MIN|MAX,field}],filters:[{field,operator:EQ|NE|GT|GE|LT|LE,value}]}: full scan; nested objects use dotted field paths (literal keys take precedence); COUNT counts matching rows; only explicit predicates; result handle and bounded preview. Null measures are excluded from numeric aggregates. SQL/Python remain external registered tools/provider operations.");
    }
    public boolean supports(String operation) { return capabilities().containsKey(operation); }
    public Map<String,Object> execute(Map<String,Object> request) {
        guard.run();
        String operation = String.valueOf(request.get("operation"));
        if ("CATALOG".equals(operation)) return catalog(request);
        Dataset source = datasets.get(String.valueOf(request.get("datasetReference")));
        if (source == null) throw new IllegalArgumentException("Unknown dataset in this run");
        return switch(operation) {
            case "QUERY_DATASET" -> query(request,source);
            default -> throw new IllegalArgumentException("Unregistered workspace operation");
        };
    }
    private Map<String,Object> catalog(Map<String,Object> request) {
        int offset = integer(request,"offset",0,0,Integer.MAX_VALUE), limit = integer(request,"limit",10,1,20);
        var entries = new ArrayList<>(datasets.entrySet());
        var items = entries.stream().skip(offset).limit(limit).map(entry -> {
            Set<String> fields = new LinkedHashSet<>();
            entry.getValue().handle().readPage(0,10).rows().forEach(row -> collectFields(row,"",fields,0));
            return Map.of("datasetReference",entry.getKey(),"recordCount",entry.getValue().recordCount(),
                "fields",fields,"fieldDiscovery", "FIRST_TEN_RECORDS; original fields and context remain readable");
        }).toList();
        return Map.of("operation","CATALOG","datasets",items,"totalDatasets",entries.size(),"nextOffset",offset+items.size(),"hasMore",offset+items.size()<entries.size());
    }
    private Map<String,Object> query(Map<String,Object> request, Dataset source) {
        List<String> groupFields = strings(request.getOrDefault("groupBy",List.of()));
        List<Map<String,Object>> aggregates = objects(request.get("aggregates")), filters = objects(request.getOrDefault("filters",List.of()));
        if (aggregates.isEmpty() || aggregates.size()>20 || groupFields.size()>8) throw new IllegalArgumentException("Supply 1..20 aggregates and at most 8 grouping fields");
        Set<String> fields = new HashSet<>();
        source.handle().scan(1000,page -> {guard.run();page.rows().forEach(row -> collectFields(row,"",fields,0));});
        if (!fields.containsAll(groupFields)) throw new IllegalArgumentException("Unknown group field");
        Set<String> aliases = new HashSet<>(groupFields);
        for(var aggregate:aggregates) {
            if (!Set.of("COUNT","SUM","AVG","MIN","MAX").contains(aggregate.get("function"))) throw new IllegalArgumentException("Unsupported aggregate");
            if (!(aggregate.get("as") instanceof String alias) || alias.isBlank() || !aliases.add(alias)) throw new IllegalArgumentException("Aggregate aliases must be unique");
            if (!"COUNT".equals(aggregate.get("function")) && !fields.contains(aggregate.get("field"))) throw new IllegalArgumentException("Unknown measure field");
        }
        for(var filter:filters) if (!fields.contains(filter.get("field")) || !Set.of("EQ","NE","GT","GE","LT","LE").contains(filter.get("operator"))) throw new IllegalArgumentException("Invalid predicate");
        Map<List<Object>,List<Accumulator>> groups = new LinkedHashMap<>();
        if(groupFields.isEmpty()) groups.put(List.of(),aggregates.stream().map(a -> new Accumulator()).toList());
        long[] scanned={0},matched={0};
        source.handle().scan(1000,page -> {
            guard.run();
            for(var row:page.rows()) {
                scanned[0]++;
                if (!filters.stream().allMatch(filter -> matches(row,filter))) continue;
                matched[0]++;
                List<Object> key = groupFields.stream().map(field -> fieldValue(row,field)).toList();
                if(!groups.containsKey(key) && groups.size()>=100_000) throw new IllegalArgumentException("Grouping result exceeds workspace capacity; choose a different computation");
                var values = groups.computeIfAbsent(key,k -> aggregates.stream().map(a -> new Accumulator()).toList());
                for(int i=0;i<aggregates.size();i++) values.get(i).add(row,aggregates.get(i));
            }
        });
        if (source.handle().recordCountExact() && scanned[0] != source.recordCount())
            throw new IllegalArgumentException("Source scan does not cover its declared record extent");
        List<Map<String,Object>> rows = new ArrayList<>();
        groups.forEach((key,values) -> {
            Map<String,Object> row = new LinkedHashMap<>();
            for(int i=0;i<groupFields.size();i++)row.put(groupFields.get(i),key.get(i));
            for(int i=0;i<aggregates.size();i++)row.put(String.valueOf(aggregates.get(i).get("as")),values.get(i).value(String.valueOf(aggregates.get(i).get("function"))));
            rows.add(row);
        });
        return retain(request,source,rows,Map.of("scannedRecords",scanned[0],"matchedRecords",matched[0],"sourceCountExact",source.handle().recordCountExact()));
    }
    private Map<String,Object> retain(Map<String,Object> request,Dataset source,List<Map<String,Object>> rows,Map<String,Object> counts) {
        String ref="workspace:"+ModelProtocolJson.sha256Hex(Map.of("source",source.handle().contentSha256(),"request",semanticRequest(request)));
        Map<String,Object> lineage=Map.of("sourceDatasetReference",String.valueOf(request.get("datasetReference")),"sourceContentSha256",source.handle().contentSha256(),"operation",semanticRequest(request),"executionCounts",counts);
        DatasetHandle handle=new InMemoryDatasetHandle(rows);
        if(store.isEnabled())handle=SpillDatasetHandle.capture(ref,handle,store,scope,1000);
        datasets.put(ref,new Dataset(ref,lineage,handle));
        if(store.isEnabled())store.checkpoint(scope,"workspace-result:"+ref,source.handle().contentSha256(),
            ModelProtocolJson.compact(Map.of("datasetReference",ref,"recordCount",rows.size(),"lineage",lineage,"storage",handle.descriptor())));
        metadata.put("harnessAvailableDatasetReferences",List.copyOf(datasets.keySet()));
        var receipt=new LinkedHashMap<String,Object>(counts);receipt.put("datasetReference",ref);receipt.put("resultLocation",handle.descriptor());receipt.put("resultRecords",rows.size());
        receipt.put("truncated",false);receipt.put("preview",rows.stream().limit(3).toList());receipt.put("previewTruncated",rows.size()>3);receipt.put("lineage",lineage);
        if (ModelProtocolJson.compact(receipt).length()>4000) {
            receipt.remove("preview");receipt.remove("lineage");
            receipt.put("previewOmitted",true);receipt.put("previewReason","Receipt context budget; use READ_RECORDS/READ_CONTEXT for original results and lineage");
        }
        return receipt;
    }
    private static Map<String,Object> semanticRequest(Map<String,Object> request){var copy=new LinkedHashMap<>(request);copy.remove("retryFailed");return copy;}
    private static Object fieldValue(Map<String,Object> row,String field) {
        if(row.containsKey(field))return row.get(field);
        Object value=row;
        for(String key:field.split("\\.")){if(!(value instanceof Map<?,?> map))return null;value=map.get(key);}
        return value;
    }
    private static void collectFields(Map<?,?> row,String prefix,Set<String> fields,int depth) {
        if(depth>16)throw new IllegalArgumentException("Object field nesting exceeds execution bounds");
        row.forEach((key,value) -> {String name=prefix+key;fields.add(name);if(value instanceof Map<?,?> nested)collectFields(nested,name+".",fields,depth+1);});
    }
    private static boolean matches(Map<String,Object> row,Map<String,Object> filter) {
        Object actual=fieldValue(row,String.valueOf(filter.get("field"))), expected=filter.get("value");
        String op=String.valueOf(filter.get("operator"));
        boolean equal=actual instanceof Number&&expected instanceof Number?decimal(actual).compareTo(decimal(expected))==0:Objects.equals(actual,expected);
        if("EQ".equals(op))return equal;if("NE".equals(op))return !equal;
        if(actual==null||expected==null)return false;
        if (!(actual instanceof Number && expected instanceof Number) && !(actual instanceof String && expected instanceof String))
            throw new IllegalArgumentException("Ordered predicate requires compatible numeric or string values");
        int cmp=actual instanceof Number&&expected instanceof Number?decimal(actual).compareTo(decimal(expected)):String.valueOf(actual).compareTo(String.valueOf(expected));
        return switch(op){case "GT" -> cmp>0;case "GE" -> cmp>=0;case "LT" -> cmp<0;case "LE" -> cmp<=0;default -> false;};
    }
    private static BigDecimal decimal(Object value){if(!(value instanceof Number))throw new IllegalArgumentException("Numeric computation received a non-numeric value");return new BigDecimal(value.toString());}
    private static int integer(Map<String,Object> values,String name,int fallback,int min,int max){Object raw=values.getOrDefault(name,fallback);if(!(raw instanceof Number number))throw new IllegalArgumentException(name+" must be an integer");BigDecimal n=new BigDecimal(number.toString());int value;try{value=n.intValueExact();}catch(ArithmeticException invalid){throw new IllegalArgumentException(name+" must be an integer");}if(value<min||value>max)throw new IllegalArgumentException(name+" outside execution bounds");return value;}
    private static List<String> strings(Object value){if(!(value instanceof List<?> list)||list.stream().anyMatch(item -> !(item instanceof String)))throw new IllegalArgumentException("Expected string array");return list.stream().map(String::valueOf).toList();}
    private static List<Map<String,Object>> objects(Object value){if(!(value instanceof List<?> list))throw new IllegalArgumentException("Expected object array");return list.stream().map(WorkspaceResultSchema::object).toList();}
    private static final class Accumulator {
        long records,numeric;BigDecimal sum=BigDecimal.ZERO,min,max;
        void add(Map<String,Object> row,Map<String,Object> aggregate){records++;if("COUNT".equals(aggregate.get("function")))return;Object value=fieldValue(row,String.valueOf(aggregate.get("field")));if(value==null)return;BigDecimal n=decimal(value);numeric++;sum=sum.add(n);min=min==null?n:min.min(n);max=max==null?n:max.max(n);}
        Object value(String function){return switch(function){case "COUNT" -> records;case "SUM" -> numeric==0?null:sum;case "AVG" -> numeric==0?null:sum.divide(BigDecimal.valueOf(numeric),MathContext.DECIMAL128);case "MIN" -> min;case "MAX" -> max;default -> throw new IllegalArgumentException("Unsupported aggregate");};}
    }
}
