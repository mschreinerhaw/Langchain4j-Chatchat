#!/usr/bin/env python3
"""Normalize historical duplicate authentication fields after gateway consolidation."""
import argparse
import json
import os
import pathlib
import subprocess

parser=argparse.ArgumentParser()
parser.add_argument("--database",required=True)
parser.add_argument("--postgres-container",required=True)
parser.add_argument("--backup",required=True,type=pathlib.Path)
parser.add_argument("--apply",action="store_true")
args=parser.parse_args()

def query(sql):
    return subprocess.check_output(["docker","exec","-i",args.postgres_container,"psql","-X","-U","postgres",
        "-d",args.database,"-At","-v","ON_ERROR_STOP=1"],input=sql.encode(),stderr=subprocess.DEVNULL).decode().strip()

def rows(sql):
    return json.loads(query("select coalesce(json_agg(r),'[]') from ("+sql+") r;"))

def q(s): return "'"+s.replace("'","''")+"'"

parents=rows("select id,session_config_json,headers_json from mcp_ops_http_endpoint where shared_gateway and session_config_json is not null")
services=rows("select a.id,a.gateway_id,a.headers_json from mcp_api_service_config a join mcp_ops_http_endpoint h on a.gateway_id=h.id where h.shared_gateway")
commands=[]
changed=0
for parent in parents:
    policy=json.loads(parent["session_config_json"])
    flow=policy.get("flow")
    if not flow: continue
    bindings=flow["bindings"]
    body_bindings={b["name"].lower():b for b in bindings if b["target"]=="body"}
    header_bindings={b["name"].lower() for b in bindings if b["target"]=="header"}
    changed_policy=False
    for service in services:
        if service["gateway_id"]!=parent["id"]: continue
        headers=json.loads(service["headers_json"] or "{}")
        removed=False
        for key in list(headers):
            binding=body_bindings.get(key.lower())
            if binding is None: continue
            if key.lower() not in header_bindings:
                bindings.append({"target":"header","name":key,"value":binding["value"]})
                header_bindings.add(key.lower())
                changed_policy=True
            del headers[key]
            removed=True
        if removed:
            changed+=1
            commands.append("update mcp_api_service_config set headers_json="+q(json.dumps(headers,ensure_ascii=False))+
                            ",updated_at=current_timestamp where id="+q(service["id"])+";")
    if changed_policy:
        commands.append("update mcp_ops_http_endpoint set session_config_json="+q(json.dumps(policy,ensure_ascii=False))+
                        ",updated_at=current_timestamp where id="+q(parent["id"])+";")
print("Service authentication header configurations normalized:",changed)
if args.apply and commands:
    with os.fdopen(os.open(args.backup,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),"w") as f:
        json.dump({"gateways":parents,"services":services},f,ensure_ascii=False)
    query("begin;\n"+"\n".join(commands)+"\ncommit;")
