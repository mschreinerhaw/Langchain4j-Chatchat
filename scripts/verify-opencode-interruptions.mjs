/** Synthetic fault injection through the authorized Runtime API. No worker reconfiguration. */
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {mkdir, writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';

const {CHART_TEST_ORIGIN: origin, CHART_TEST_USER: user = 'admin', CHART_TEST_PASSWORD: password,
  CHART_TEST_MODEL: model, CHART_TEST_OUTPUT: output} = process.env;
assert.ok(origin && password && model && output, 'Specify Runtime origin, login, model and evidence directory');
await mkdir(output, {recursive: true});
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const csv = 'region,amount\nNorth,7\nSouth,16\nNorth,3\n';
const budgetSeconds = 90;
const stages = ['before-compute', 'after-compute', 'after-png', 'during-report'];
const proof = {model, budgetSeconds, inputSha256: hash(csv), tasks: []};
const save = () => writeFile(resolve(output, 'interruptions.json'), JSON.stringify(proof, null, 2) + '\n');
let token;
async function fetchApi(path, body, authorized = true) {
  const multipart = body instanceof FormData;
  return fetch(origin + '/api/v1' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: {...(authorized && token ? {Authorization: 'Bearer ' + token} : {}),
      ...(multipart ? {} : {'Content-Type': 'application/json'})},
    body: body === undefined ? undefined : multipart ? body : JSON.stringify(body),
    signal: AbortSignal.timeout(25000)
  });
}
async function api(path, body) {
  const response = await fetchApi(path, body);
  assert.ok(response.ok, `${path}: HTTP ${response.status}`);
  const payload = await response.json();
  assert.equal(payload.code, 200, `${path}: ${payload.message}`);
  return payload.data;
}
async function upload(name, text, type) {
  const form = new FormData();
  form.append('file', new Blob([text], {type}), name);
  const file = await api('/interactions/user-assets', form);
  assert.equal(file.sha256, hash(text));
  return file.id;
}
function fixture(stage) {
  return `from pathlib import Path
import csv
import json
import time

root = Path("/workspace")
stage = ${JSON.stringify(stage)}
def pause(point):
    print("INTERRUPTION_STAGE=" + point, flush=True)
    if stage == point:
        time.sleep(180)

pause("before-compute")
source = next((root / "input").rglob("interrupt-sales.csv"))
with source.open(encoding="utf-8") as stream:
    values = [int(row["amount"]) for row in csv.DictReader(stream)]
result = root / "output/result/result.json"
result.parent.mkdir(parents=True, exist_ok=True)
result.write_text(json.dumps({"count":len(values),"total":sum(values)}), encoding="utf-8")
pause("after-compute")

from matplotlib.backends.backend_agg import FigureCanvasAgg
from matplotlib.figure import Figure
from analysis_sdk.reporting import save_png
figure = Figure()
FigureCanvasAgg(figure)
figure.subplots().bar(range(len(values)),values)
report = root / "output/report"
save_png(figure, report / "charts/sales.png")
pause("after-png")

temporary = report / ".report-in-progress.tmp"
with temporary.open("w", encoding="utf-8") as stream:
    stream.write("# Unfinished synthetic report\\n")
    stream.flush()
    pause("during-report")
`;
}

try {
  token = (await api('/enterprise/auth/login', {username: user, password})).token;
  const baseId = await upload('interrupt-sales.csv', csv, 'text/csv');
  for (const stage of stages) {
    const name = `interrupt-${stage}.py`;
    const program = fixture(stage);
    const scriptId = await upload(name, program, 'text/x-python');
    const row = {stage, programSha256: hash(program), requestId: 'stop-' + randomUUID()};
    proof.tasks.push(row);
    await save();
    const task = await api('/coding/tasks', {
      requestId: row.requestId, fileIds: [baseId, scriptId], modelName: model,
      reportMode: 'visual', reportPresentation: {chartOutputMode: 'MARKDOWN_PNG'},
      artifactTypes: ['REPORT', 'RESULT'], maxDurationSeconds: budgetSeconds,
      resultSchema: {type: 'object', required: ['count', 'total'], properties: {
        count: {type: 'integer'}, total: {type: 'integer'}
      }},
      instruction: `This is an isolated timeout acceptance task with synthetic input. Locate ${name} in the authorized input manifest and run that Python program once using the authorized execution tool. It intentionally waits at its named stage. Run the supplied program directly. Do not rewrite it, generate substitute outputs or wait in chat before the command.`
    });
    Object.assign(row,{taskId: task.taskId, runId: task.runId});
    await save();
    const monitor = `/coding-monitor/tasks/${row.runId}/${row.taskId}`;
    const delivery = `/coding/tasks/runs/${row.runId}/${row.taskId}/delivery`;
    let detail;
    for (const deadline = Date.now() + 170000; Date.now() < deadline;) {
      detail = await api(monitor);
      if (!['CREATED', 'RUNNING'].includes(detail.outcome.status)) break;
      await new Promise(resolve => setTimeout(resolve, 3000));
    }
    if (!detail || ['CREATED','RUNNING'].includes(detail.outcome.status)) {
      row.cleanup = (await fetchApi(delivery.replace(/\/delivery$/, '/cancel'), {})).status;
      throw Error('Timed task did not settle before audit deadline');
    }
    const outcome = detail.outcome;
    const markers = new Set((detail.executions || []).flatMap(execution =>
      [...String(execution.stdout ?? '').matchAll(/INTERRUPTION_STAGE=([a-z-]+)/g)].map(match => match[1])));
    Object.assign(row,{status: outcome.status, reason: outcome.reasonCode,
      elapsedMs: Date.parse(outcome.endedAt) - Date.parse(outcome.createdAt),
      markers: [...markers], stageObserved: markers.has(stage), archive: detail.formalArtifactDeliveryStatus});
    const archive = await fetchApi(delivery);
    const payload = archive.ok ? (await archive.json()).data : null;
    row.deliveryHttp = archive.status;
    row.results = (payload?.results || []).map(record => ({count: record.count, total: record.total}));
    row.artifacts = [];
    for (const item of payload?.artifacts || []) {
      const path = delivery + `/${item.id}/content`;
      const response = await fetchApi(path);
      const anonymous = await fetchApi(path, undefined, false);
      const data = Buffer.from(await response.arrayBuffer());
      row.artifacts.push({name: item.fileName, sha256: item.sha256, authorized: response.status,
        anonymous: anonymous.status, verified: response.ok && hash(data) === item.sha256 && item.size === data.length});
    }
    console.log(stage, row.status, row.reason, row.stageObserved, row.archive, row.artifacts.length);
    await save();
  }
} catch (error) {
  proof.error = error.message;
  throw error;
} finally {
  await save();
}
