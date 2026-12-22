#!/usr/bin/env python3
"""One-time conversion of historical gateway data into configurable authentication flows."""
import argparse
import json
import os
import pathlib
import subprocess
import urllib.parse

parser = argparse.ArgumentParser()
parser.add_argument("--database", required=True)
parser.add_argument("--postgres-container", required=True)
parser.add_argument("--env-file", required=True, type=pathlib.Path)
parser.add_argument("--backup-dir", required=True, type=pathlib.Path)
parser.add_argument("--apply", action="store_true")
args = parser.parse_args()

def psql(sql):
    command = ["docker", "exec", "-i", args.postgres_container, "psql", "-X", "-U", "postgres",
               "-d", args.database, "-At", "-v", "ON_ERROR_STOP=1"]
    return subprocess.check_output(command, input=sql.encode(), stderr=subprocess.DEVNULL).decode().strip()

def rows(sql):
    return json.loads(psql("select coalesce(json_agg(r),'[]') from (" + sql + ") r;"))

def quote(value):
    return "'" + value.replace("'", "''") + "'"

def origin(url):
    parsed = urllib.parse.urlsplit(url)
    return parsed.scheme + "://" + parsed.netloc

def secure_write(path, content):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as stream:
        stream.write(content)

legacy = "__livedata_session_id"
assets = rows("select id,url_template,body_template,headers_json,session_config_json,enabled,input_schema_json from mcp_ops_http_endpoint "
              "where body_template like '%" + legacy + "%' or headers_json like '%" + legacy + "%' order by id")
if not assets:
    print("No legacy gateway assets remain.")
    raise SystemExit(0)
settings, = rows("select id,gateway_id,service_base_url,login_path,session_ttl_seconds,login_id,login_pwd "
                 "from mcp_livedata_config where enabled")
source, = rows("select id,url_template,body_template from mcp_ops_http_endpoint where id=" + quote(settings["gateway_id"]))
login_url = urllib.parse.urljoin(settings["service_base_url"].rstrip("/") + "/", settings["login_path"])
login_body = json.loads(source["body_template"])
credentials = {name: settings.get(db) or login_body.get(name)
               for name, db in (("loginId", "login_id"), ("loginPwd", "login_pwd"))}
if not all(isinstance(value, str) and value and "{{" not in value for value in credentials.values()):
    raise SystemExit("Legacy credentials are incomplete; no changes applied.")
if origin(login_url) != origin(settings["service_base_url"]):
    raise SystemExit("Login host differs from configured gateway; no changes applied.")
# The deployed login API was verified to return the session at /sessionId.
# These field names belong solely to this historical data migration.
env = args.env_file.read_text(encoding="utf-8")
env_lines = env.splitlines()
prior = [line for line in env_lines if line.startswith("GATEWAY_SESSION_SECRETS=")]
if len(prior) > 1:
    raise SystemExit("Duplicate secret configuration; no changes applied.")
secrets = json.loads(prior[0].split("=", 1)[1]) if prior else {}
secret_entry = secrets.setdefault(login_url, {})
for name, value in credentials.items():
    secret_entry[name] = value
env_lines = [line for line in env_lines if not line.startswith("GATEWAY_SESSION_SECRETS=")]
env_lines.append("GATEWAY_SESSION_SECRETS=" + json.dumps(secrets, ensure_ascii=False, separators=(",", ":")))
new_env = "\n".join(env_lines) + "\n"
updates = []
eligible = []
for asset in assets:
    if asset["session_config_json"] or origin(asset["url_template"]) != origin(login_url):
        raise SystemExit("Unexpected gateway origin or existing policy; no changes applied.")
    body = json.loads(asset["body_template"] or "{}")
    headers = json.loads(asset["headers_json"] or "{}")
    marker = "{{" + legacy + "}}"
    bindings = []
    for target, obj in (("body", body), ("header", headers)):
        for key, value in list(obj.items()):
            if value == marker:
                del obj[key]
                bindings.append({"target": target, "name": key, "value": "{{sessionId}}"})
    if not bindings or legacy in json.dumps([body, headers]):
        raise SystemExit("Unsupported legacy placeholder placement; no changes applied.")
    schema = json.loads(asset["input_schema_json"] or "{}")
    if isinstance(schema.get("properties"), dict):
        schema["properties"].pop(legacy, None)
    if isinstance(schema.get("required"), list):
        schema["required"] = [name for name in schema["required"] if name != legacy]
    flow = {"steps": [{"path": login_url, "method": "POST",
                       "headers": '{"Content-Type":"application/json;charset=UTF-8"}',
                       "body": json.dumps({name: "{{secret." + name + "}}" for name in credentials}),
                       "encoding": "json", "outputs": [{"name": "sessionId", "source": "json", "field": "/sessionId"}]}],
            "refreshSteps": [], "bindings": bindings,
            "cacheScope": "migrated-gateway-" + settings["gateway_id"],
            "invalidResponses": [{"field": "code", "values": ["401", "403", "-10002", "-10014"]},
                                 {"field": "retu_code", "values": ["-10002", "-10014", "-1"]}]}
    policy = {"ttlSeconds": settings["session_ttl_seconds"], "retry": True, "flow": flow}
    updates.append("update mcp_ops_http_endpoint set body_template=" + quote(json.dumps(body, ensure_ascii=False))
                   + ",headers_json=" + quote(json.dumps(headers, ensure_ascii=False))
                   + ",input_schema_json=" + quote(json.dumps(schema, ensure_ascii=False))
                   + ",session_config_json=" + quote(json.dumps(policy, ensure_ascii=False))
                   + ",updated_at=current_timestamp where id=" + quote(asset["id"]) + ";")
    if asset["enabled"]:
        eligible.append(asset["id"])
if not eligible:
    raise SystemExit("No enabled gateway can serve as the import template.")
# Reuse a migrated gateway as the import template. Keep the legacy login asset intact.
updates.append("update mcp_livedata_config set gateway_id=" + quote(eligible[0])
               + ",updated_at=current_timestamp where id=" + quote(settings["id"]) + ";")
print("Gateway assets to migrate:", len(assets))
if not args.apply:
    print("Dry run successful.")
    raise SystemExit(0)
args.backup_dir.mkdir(mode=0o700, parents=True, exist_ok=False)
secure_write(args.backup_dir / "assets.json", json.dumps({"assets": assets, "settings": settings}, ensure_ascii=False))
secure_write(args.backup_dir / "mcp.env", env)
tmp = args.env_file.with_name(args.env_file.name + ".gateway-migration")
secure_write(tmp, new_env)
try:
    psql("begin;\n" + "\n".join(updates) + "\ncommit;")
    os.replace(tmp, args.env_file)
except Exception:
    print("Migration interrupted. Restore from the restricted backup before deploying.")
    raise
print("Migrated", len(assets), "gateway assets.")
