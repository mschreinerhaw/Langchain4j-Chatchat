#!/usr/bin/env python3
"""Consolidate compatible historical endpoint bindings into reusable gateway assets."""
import argparse
import collections
import json
import os
import pathlib
import subprocess
import urllib.parse
import uuid

p = argparse.ArgumentParser()
p.add_argument("--database", required=True)
p.add_argument("--postgres-container", required=True)
p.add_argument("--backup", type=pathlib.Path, required=True)
p.add_argument("--apply", action="store_true")
args = p.parse_args()

def psql(statement):
    return subprocess.check_output(["docker","exec","-i",args.postgres_container,"psql","-X","-U","postgres",
        "-d",args.database,"-At","-v","ON_ERROR_STOP=1"],input=statement.encode(),stderr=subprocess.DEVNULL).decode().strip()

def rows(query):
    return json.loads(psql("select coalesce(json_agg(r),'[]') from ("+query+") r;"))

def q(value):
    return "NULL" if value is None else "'" + value.replace("'","''") + "'"

assets = rows("select * from mcp_ops_http_endpoint where technical_type='MICROSERVICE' and not shared_gateway")
services = rows("select id,gateway_id,method,url_template,headers_json,body_template from mcp_api_service_config "
                "where gateway_id in (select id from mcp_ops_http_endpoint where technical_type='MICROSERVICE' and not shared_gateway)")
sources = rows("select id,gateway_id from mcp_livedata_config")
reviewed = rows("select service_id from mcp_external_read_review")
if {s["id"] for s in services} & {r["service_id"] for r in reviewed}:
    raise SystemExit("Reviewed external contracts require explicit re-review before consolidation.")
by_id = {a["id"]:a for a in assets}
groups = collections.defaultdict(list)
for s in services:
    a = by_id[s["gateway_id"]]
    u = urllib.parse.urlsplit(a["url_template"])
    if u.scheme not in ("http","https") or not u.netloc or u.fragment:
        raise SystemExit("Unsupported endpoint URL")
    base = u.scheme + "://" + u.netloc
    # Preserve enabled state and authentication and timeout policy per group.
    key = (base,a["environment"],a["method"],a["session_config_json"],a["timeout_ms"],a["enabled"])
    groups[key].append((s,a))
if not groups:
    print("No legacy service bindings require consolidation.")
    raise SystemExit(0)
sql = []
parent_by_asset = {}
new_ids = []
for key, entries in groups.items():
    base, environment, method, policy, timeout, enabled = key
    parent = str(uuid.uuid4())
    new_ids.append(parent)
    template = entries[0][1]
    original_headers = [json.loads(a["headers_json"] or "{}") for _,a in entries]
    common = {k:v for k,v in original_headers[0].items() if all(h.get(k)==v for h in original_headers)}
    name = "微服务网关 · " + urllib.parse.urlsplit(base).netloc + " · " + environment
    # Retain the common protocol and category settings without mutating historical endpoint assets.
    overrides = {
        "id":q(parent),"name":q(name),"title":q(name),"tool_name":q("http_gateway_"+parent.replace("-","")),
        "description":q("共享网关基础地址、公共请求头与认证配置"),
        "url_template":q(base),"headers_json":q(json.dumps(common,ensure_ascii=False)),
        "body_template":"NULL","input_schema_json":"NULL","output_schema_json":"NULL","shared_gateway":"TRUE",
        "created_at":"current_timestamp","updated_at":"current_timestamp"
    }
    cols = list(template)
    values = [overrides.get(col,col) for col in cols]
    sql.append("insert into mcp_ops_http_endpoint("+",".join(cols)+") select "+",".join(values)+
               " from mcp_ops_http_endpoint where id="+q(template["id"])+";")
    for service,a in entries:
        parent_by_asset[a["id"]] = parent
        path = a["url_template"][len(base):] or "/"
        if not path.startswith("/") or path.startswith("//"):
            raise SystemExit("Unsupported service path")
        service_headers = {k:v for k,v in json.loads(a["headers_json"] or "{}").items() if k not in common}
        sql.append("update mcp_api_service_config set gateway_id="+q(parent)+",method="+q(a["method"])+
                   ",url_template="+q(path)+",headers_json="+q(json.dumps(service_headers, ensure_ascii=False))+",body_template="+q(a["body_template"])+
                   ",updated_at=current_timestamp where id="+q(service["id"])+";")
for source in sources:
    if source["gateway_id"] in parent_by_asset:
        sql.append("update mcp_livedata_config set gateway_id="+q(parent_by_asset[source["gateway_id"]])+
                   ",updated_at=current_timestamp where id="+q(source["id"])+";")
print("Shared gateways:",len(new_ids),"service bindings:",len(services))
if args.apply:
    with os.fdopen(os.open(args.backup,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),"w") as backup:
        json.dump({"services":services,"sources":sources,"newGatewayIds":new_ids},backup,ensure_ascii=False)
    psql("begin;\n"+"\n".join(sql)+"\ncommit;")
    print("Consolidation complete.")
