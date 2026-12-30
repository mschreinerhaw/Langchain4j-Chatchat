#!/bin/sh
# Run from an isolated source copy after offline.sh. Requires JDK17, Git and Lombok.
set -eu
umask 077
here=$(pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
src=$(find chatchat-agents -name AgentPlannerDataRequestsTest.java | head -1)
cp=$(python3 - <<'PY'
import xml.etree.ElementTree as et,glob
print(et.parse(glob.glob('chatchat-api/target/surefire-reports/TEST-*.xml')[0]).find('.//property[@name="java.class.path"]').get('value'))
PY
)
test -n "$cp"
test -n "$src"
mkdir "$tmp/oldsrc" "$tmp/oldclasses"
for file in $(git diff --diff-filter=M --name-only 3a117f6cd ee25da2ee -- chatchat-agents/src/main/java); do
 git show "3a117f6cd:$file" >"$tmp/oldsrc/${file##*/}"
done
javac -processorpath "${LOMBOK_JAR:?Set LOMBOK_JAR to local lombok jar}" -cp "$cp" -d "$tmp/oldclasses" "$tmp"/oldsrc/*.java
test -s "$tmp/oldclasses/com/chatchat/agents/orchestration/AgentPlanner.class"
src="$here/$src"
cd "$tmp"
mkdir -p harness
sed -n '1,/^class AgentPlannerDataRequestsTest/{ /^class AgentPlannerDataRequestsTest/!p; }' "$src" > ReplayPlan.java
echo 'class ReplayPlan {' >>ReplayPlan.java
sed -n '/private ToolRegistry businessRegistry/,/^    }/p' "$src" >>ReplayPlan.java
cat >>ReplayPlan.java <<'EOF'
 static Map<String,Object> node(int order,String tool,String... parents) {
    return Map.of("id",String.valueOf(order),"order",order,"tool",tool,"sourceIndex",order,"dependsOnTools",List.of(parents));
 }
 public static void main(String[] args) throws Exception {
    String base="mcp_chatchat_mcp_server_", g=base+"api_service_query", d=base+"customer_service_template_query", e=base+"api_template_execute", w=base+"web_search";
    var registry = new ReplayPlan().businessRegistry(g,d,e);
    var mapper = new ObjectMapper();
    var runtime = new AgentPlanner(registry, mapper);
    for(boolean original:List.of(true,false)) for(boolean v9:List.of(true,false)){
        var available=v9? List.of(d,e) : List.of(d,e,g,w);
        List<String> required=original?(v9?List.of(d):List.of(g,d,e)):List.of();
        List<Map<String,Object>> dag=!original?List.of():v9?List.of(node(1,d)):List.of(node(1,g),node(3,d,g),node(2,e,d));
        var context=new PlannerValidationContext(required,original,false,null,null,available,"Review",Map.of(),null,dag);
        var intent=mapper.createObjectNode().put("user_intent","Review").put("data_scope","EXTERNAL");
        intent.putArray("asset_keywords");
        var decision=runtime.assembleInterpretation(intent,context,original?List.of():List.of(d));
        var plan=decision.interpretationPlan();
        System.out.println("PLAN version="+args[0]+" fixed="+original+" release="+(v9?9:83)+" valid="+decision.executionPlan().get("interpretationPlanValid")+" tools="+(plan==null?"none":plan.steps().stream().filter(InterpretationPlan.Step::mcpToolAction).map(s->s.toolName().replace(base,"")).toList())+" bindings="+(plan==null?"none":plan.plan().bindings().stream().map(b->b.from()+"->"+b.to()).toList()));
    }
 }
}
EOF

javac -proc:none -cp "$cp" -d harness ReplayPlan.java
for v in historical current; do
 prefix=
 if [ "$v" = historical ]; then prefix=oldclasses:; fi
 java -cp "${prefix}harness:$cp" com.chatchat.agents.orchestration.ReplayPlan "$v"
done
if [ "$#" = 2 ]; then
 javac -proc:none -cp "$cp" -d harness "$here/docs/native-business-221/verify24/ReceiptProbe.java"
 java -cp "harness:$cp" com.chatchat.api.runtime.coding.nativecline.ReceiptProbe "$1" "$2"
fi
