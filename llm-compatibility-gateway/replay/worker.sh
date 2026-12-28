#!/bin/sh
set -eu
mkdir -p /tmp/home
node -e 'require("net").createServer(s=>{const t=require("net").connect("/io/model");s.on("error",()=>t.destroy());t.on("error",()=>s.destroy());s.pipe(t).pipe(s)}).listen(8999,"127.0.0.1")' &
exec /opt/runtime-os/opencode/opencode run --standalone --format json --auto --title Excel -m runtime/Qwen3.8-27B "$1"
