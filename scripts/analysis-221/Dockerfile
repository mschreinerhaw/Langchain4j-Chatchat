ARG BASE
FROM ${BASE}
USER root
ARG ANALYSIS_TOOLS=0
ARG OPTIMIZED_SKILLS=0
ARG LAZY_SCAN=0
ARG EXCEL_REUSE=0
RUN --mount=type=bind,target=/src set -eu; cd /src; \
    install -m 0555 cline-agent-server/src/oci-shell-client.mjs /opt/runtime-os/coding-node/service/src/oci-shell-client.mjs; \
    cp cline-agent-server/src/opencode-analysis/resource-receipts.mjs cline-agent-server/src/opencode-analysis/index.mjs cline-agent-server/src/opencode-analysis/empty-results.mjs cline-agent-server/src/opencode-analysis/snapshot-meaning.mjs /opt/runtime-os/coding-node/service/src/opencode-analysis/; \
    cp cline-agent-server/src/tool-outcome.mjs cline-agent-server/src/isolated-worker.mjs cline-agent-server/src/browser-preview.mjs cline-agent-server/src/server.mjs cline-agent-server/src/analysis-reuse.mjs cline-agent-server/src/parameter-gateway.mjs cline-agent-server/src/parameter-recovery.mjs cline-agent-server/src/parameter-prefix.mjs cline-agent-server/src/file-assist.mjs cline-agent-server/src/opencode-browser.mjs cline-agent-server/src/runtime-model.mjs cline-agent-server/src/analysis-progress.mjs cline-agent-server/src/analysis-guide.mjs cline-agent-server/src/opencode-report.py cline-agent-server/src/analysis-tools.mjs cline-agent-server/src/opencode-worker.mjs cline-agent-server/src/opencode-python.mjs /opt/runtime-os/coding-node/service/src/; \
    cd deploy/docker/python-runtime/analysis-sdk/src/analysis_sdk; cp __init__.py __main__.py dashboard.py engine.py files.py catalog_discovery.py context.py excel.py sheet_cache.py tables.py /usr/local/lib/python3.11/site-packages/analysis_sdk/; \
    cp -r docs.py doc_index.py doc_examples.py doc_search.py analysis-docs /usr/local/lib/python3.11/site-packages/analysis_sdk/; \
    cp frontend_chart.py frontend_report.py /usr/local/lib/python3.11/site-packages/analysis_sdk/; \
    cp visual/generate.js visual/multi-report.css /usr/local/lib/python3.11/site-packages/analysis_sdk/visual/; \
    MPLBACKEND=Agg POLARS_MAX_THREADS=2 python3 -I -B -m analysis_sdk.doc_index; \
    cp /src/coding-agent-node/skills/excel-analysis/scripts/profile_excel.py /opt/runtime-os/coding-node/coding-agent-node/skills/excel-analysis/scripts/; \
    node -e 'const fs=require("node:fs"),root="/opt/runtime-os/coding-node/coding-agent-node/skills/",file=root+"catalog.json",catalog=require(file); const resource=list=>list.find(s=>s.name==="excel-analysis").resources.find(r=>r.path==="scripts/profile_excel.py"); const expected=resource(require("/src/coding-agent-node/skills/catalog.json")),data=fs.readFileSync(root+"excel-analysis/"+expected.path); if(data.length!==expected.size||require("node:crypto").createHash("sha256").update(data).digest("hex")!==expected.sha256)throw Error("Excel skill resource mismatch"); Object.assign(resource(catalog),expected); fs.writeFileSync(file,JSON.stringify(catalog))'; \
    root=/opt/runtime-os/experiments; mkdir "$root"; \
    if [ "$ANALYSIS_TOOLS" = 1 ]; then touch "$root/analysis-tools"; fi; \
    if [ "$LAZY_SCAN" = 1 ]; then touch "$root/lazy"; fi; \
    if [ "$EXCEL_REUSE" = 1 ]; then touch "$root/excel"; fi; \
    if [ "$OPTIMIZED_SKILLS" = 1 ]; then \
      skill=/opt/runtime-os/coding-node/coding-agent-node/skills/python-data-analysis; \
      cp /src/coding-agent-node/skills/data-acquisition/SKILL.md "$skill/../data-acquisition/"; \
      cp /src/coding-agent-node/skills/python-data-analysis/SKILL.md "$skill/"; \
      cp /src/coding-agent-node/skills/python-data-analysis/references/analysis-sdk.md "$skill/references/"; \
      for f in /src/scripts/analysis-221/skills/*.md; do file=/opt/runtime-os/coding-node/coding-agent-node/skills/$(basename "$f" .md)/SKILL.md; test -s "$file"; cat "$f" >> "$file"; done; \
    fi
USER 10001:10001
