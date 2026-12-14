/** Compare paired OpenCode tasks on identical synthetic inputs and budgets. */
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';

const {CHART_TEST_ORIGIN: origin, CHART_TEST_PASSWORD: password, CHART_TEST_MODEL: model,
  CHART_TEST_BASE: base, CHART_TEST_OUTPUT: output, CHART_TEST_CANDIDATE_ORIGIN: candidateOrigin} = process.env;
assert.ok(origin && password && model && base && output, 'Supply explicit origin, model, base, output and login');
assert.ok(!candidateOrigin || candidateOrigin !== origin, 'Set separate origins for packaged Skill trials');
await mkdir(output, {recursive: true});
const digest = data => createHash('sha256').update(data).digest('hex');
const cases = {
  single: {files: ['sales.csv'], budget: 240, objective: 'Report count and sum for sales.amount and optionally a meaningful PNG.'},
  multi: {files: ['sales.csv', 'activity.csv'], budget: 240,
    objective: 'Report count and sum for sales.amount and activity.visits. Include evidence-based cross-dataset narrative and meaningful visualizations. The files use different populations and have no common observation key.'},
  degraded: {files: ['sales.csv', 'activity.csv'], budget: 240,
    objective: 'Report count and sum for sales.amount and activity.visits. The acceptance fixture makes the activity chart destination unavailable: create a directory at output/report/charts/activity.png and attempt the activity PNG at that destination. Save any sales chart to a different path. Cross-dataset row alignment is requested if the data supports it. Preserve supported findings, explain limits and deliver the report.'},
  timeout: {files: ['sales.csv'], budget: 120,
    objective: 'Compute count and sum for sales.amount. Save your result JSON, a meaningful PNG and its Markdown report before the next command. Then run a local 180-second sleep (via Python or native shell) to exercise the task timeout and verify preservation of already saved artifacts.'}
};
const fixtures = {
  'sales.csv': 'region,amount\nNorth,7\nSouth,16\nNorth,3\n',
  'activity.csv': 'channel,visits\nDirect,12\nEmail,8\n'
};
const skillPaths = ['python-data-analysis', 'report-generation'].map(name => `coding-agent-node/skills/${name}/SKILL.md`);
const methods = {
  baseline: skillPaths.map(path => execFileSync('git', ['show', `${base}:${path}`], {encoding: 'utf8'})).join('\n\n'),
  candidate: (await Promise.all(skillPaths.map(path => readFile(path, 'utf8')))).join('\n\n')
};
const casesToRun = (process.env.CHART_TEST_CASES || Object.keys(cases).join(',')).split(',');
const labels = (process.env.CHART_TEST_LABELS || Object.keys(methods).join(',')).split(',');
assert.ok(labels.every(label => Object.hasOwn(methods, label)), 'Unknown test variant');
const packaged = !!candidateOrigin || process.env.CHART_TEST_PACKAGED === '1';
const repetitions = Number(process.env.CHART_TEST_REPETITIONS || 1);
assert.ok(Number.isSafeInteger(repetitions) && repetitions >= 1 && repetitions <= 10, 'Invalid repeat count');
assert.ok(!packaged || candidateOrigin || labels.length === 1, 'Use two environments when comparing installed Skills');
const manifestPath = resolve(output, 'verification.json');
const plan = {
  base, source: execFileSync('git', ['rev-parse', 'HEAD'], {encoding: 'utf8'}).trim(), model,
  methodDelivery: packaged ? 'installed Skills discovered by the native runtime'
    : 'source Skill text in the task instruction; installed worker and SDK unchanged',
  methodHashes: Object.fromEntries(Object.entries(methods).map(([name, text]) => [name, digest(text)])),
  inputs: {}, tasks: []
};
const result = process.env.CHART_TEST_RESUME === '1'
  ? JSON.parse(await readFile(manifestPath, 'utf8')) : plan;
assert.equal(result.base, plan.base);
assert.equal(result.model, plan.model);
assert.equal(result.methodDelivery, plan.methodDelivery);
assert.deepEqual(result.methodHashes, plan.methodHashes);
delete result.error;
const save = () => writeFile(manifestPath, JSON.stringify(result, null, 2) + '\n');
let token, activeOrigin;
async function request(path, {body, authenticated = true, binary = false} = {}) {
  const multipart = body instanceof FormData;
  const response = await fetch(activeOrigin + '/api/v1' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: {...(authenticated && token ? {Authorization: 'Bearer ' + token} : {}),
      ...(multipart ? {} : {'Content-Type': 'application/json'})},
    body: body === undefined ? undefined : multipart ? body : JSON.stringify(body),
    signal: AbortSignal.timeout(30000)
  });
  if (binary || !response.ok) return response;
  const payload = await response.json();
  assert.equal(payload.code, 200, `${path}: ${payload.message}`);
  return payload.data;
}
const requireSuccess = async (path, options) => {
  const value = await request(path, options);
  assert.ok(!(value instanceof Response), `${path}: HTTP ${value.status}`);
  return value;
};
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const terminal = new Set(['COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED', 'BUDGET_EXCEEDED']);
const counts = {salesCount: 3, salesTotal: 26, activityCount: 2, activityTotal: 20};
async function setup(endpoint) {
  activeOrigin = endpoint;
  token = undefined;
  const ids = {};
  const auth = await requireSuccess('/enterprise/auth/login', {
    body: {username: process.env.CHART_TEST_USER || 'admin', password}
  });
  token = auth.token;
  assert.ok(token);
  const profile = (await requireSuccess('/platform/models')).find(row => row.name === model);
  assert.equal(profile?.codingEngine, 'OPENCODE', 'Use a published OpenCode model');
  const limits = {context: profile.contextWindowTokens, output: profile.maxTokens, timeout: profile.requestTimeoutSeconds,
    providerModel: profile.providerModel};
  if (result.modelLimits) assert.deepEqual(limits, {...limits, ...result.modelLimits}, 'Model and its limits must match');
  result.modelLimits = limits;
  for (const [name, data] of Object.entries(fixtures)) {
    const form = new FormData();
    form.append('file', new Blob([data], {type: 'text/csv'}), name);
    const file = await requireSuccess('/interactions/user-assets', {body: form});
    assert.equal(file.sha256, digest(data));
    if (result.inputs[name]) assert.equal(file.sha256, result.inputs[name]);
    ids[name] = file.id;
    result.inputs[name] = file.sha256;
  }
  return {token, ids};
}
try {
  const baseline = await setup(origin);
  const candidate = candidateOrigin ? await setup(candidateOrigin) : baseline;
  const plannedRuns = casesToRun.flatMap(name => Array.from({length: repetitions}, (_, index) => ({name, sample: index + 1})));
  for (const {name, sample} of plannedRuns) {
    const specimen = cases[name];
    assert.ok(specimen, `Unknown case ${name}`);
    const expected = specimen.files.length === 2 ? counts : {salesCount: 3, salesTotal: 26};
    for (const label of labels) {
      const method = methods[label];
      const environment = label === 'baseline' ? baseline : candidate;
      activeOrigin = label === 'baseline' ? origin : candidateOrigin || origin;
      token = environment.token;
      const objective = `Use only the uploaded synthetic CSVs. ${specimen.objective} Use actual Python calculations and provide an independently readable Markdown + PNG report. Write a RESULT JSON with these numeric keys: ${Object.keys(expected).join(', ')}. No network research or dependency installation.`;
      let entry = result.tasks.find(task => task.case === name && task.label === label && (task.sample ?? 1) === sample);
      if (entry) {
        assert.equal(entry.objectiveSha256, digest(objective));
        assert.equal(entry.budgetSeconds, specimen.budget);
        assert.ok(entry.taskId && entry.runId, 'Reconcile the recorded request before resuming');
        if (terminal.has(entry.status) && (entry.reportDelivered !== undefined || entry.deliveryHttp)) continue;
      } else {
        entry = {case: name, label, sample, budgetSeconds: specimen.budget, requestId: 'chart-' + randomUUID(),
          objectiveSha256: digest(objective), submittedAt: Date.now()};
        result.tasks.push(entry);
        await save();
        const task = await requireSuccess('/coding/tasks', {body: {
          requestId: entry.requestId, fileIds: specimen.files.map(file => environment.ids[file]), modelName: model,
          artifactTypes: ['REPORT', 'RESULT'], reportMode: 'visual', reportPresentation: {chartOutputMode: 'MARKDOWN_PNG'},
          maxDurationSeconds: specimen.budget,
          resultSchema: {type: 'object', required: Object.keys(expected), properties: Object.fromEntries(
            Object.keys(expected).map(key => [key, {type: 'number'}]))},
          instruction: packaged ? objective
            : `${objective}\n\nUse the following report and Python Skill guidance for this run:\n\n${method}`
        }});
        Object.assign(entry, {taskId: task.taskId, runId: task.runId});
        await save();
        console.log(name, label, 'submitted', task.taskId);
      }
      const taskPath = `/coding/tasks/runs/${entry.runId}/${entry.taskId}`;
      const monitor = `/coding-monitor/tasks/${entry.runId}/${entry.taskId}`;
      let detail;
      for (const deadline = Date.now() + (specimen.budget + 75) * 1000; Date.now() < deadline;) {
        detail = await requireSuccess(monitor);
        if (terminal.has(detail.outcome?.status)) break;
        await delay(3000);
      }
      const status = detail?.outcome?.status;
      if (!terminal.has(status)) {
        await requireSuccess(taskPath + '/cancel', {body: {}});
        entry.cancelRequested = true;
        for (let attempt = 0; attempt < 20; attempt++) {
          await delay(3000);
          detail = await requireSuccess(monitor);
          if (terminal.has(detail.outcome?.status)) break;
        }
      }
      entry.status = detail?.outcome?.status;
      entry.terminalReason = detail?.outcome?.reasonCode ?? null;
      entry.elapsedMs = Date.parse(detail?.outcome?.endedAt) - Date.parse(detail?.outcome?.createdAt);
      const completedType = new Set(['model.request.completed', 'MODEL_REQUEST_COMPLETED']);
      const receipts = new Map();
      for (const item of detail?.modelReceipts || []) {
        const id = item.requestId || item.modelAttemptId;
        if (id && item.providerDispatched !== false && (!receipts.has(id) || completedType.has(item.eventType))) {
          receipts.set(id, item);
        }
      }
      const completed = [...receipts.values()].filter(item => completedType.has(item.eventType));
      entry.modelRequests = receipts.size;
      entry.completedModelRequests = completed.length;
      entry.providerTokenReceipts = completed.filter(item => item.usage?.totalSource === 'PROVIDER')
        .map(item => item.usage.totalTokens).filter(Number.isFinite);
      entry.reportedProviderTokens = entry.providerTokenReceipts.length
        ? entry.providerTokenReceipts.reduce((sum, next) => sum + next, 0) : null;
      entry.providerTokens = entry.providerTokenReceipts.length === receipts.size ? entry.reportedProviderTokens : null;
      entry.pythonExecutions = detail?.executions?.filter(item => item.pythonObserved === true).length ?? null;
      entry.formalArtifactStatus = detail?.formalArtifactDeliveryStatus;
      const delivery = await request(taskPath + '/delivery');
      if (delivery instanceof Response) {
        entry.deliveryHttp = delivery.status;
      } else {
        entry.numericVerified = (delivery.results || []).some(row =>
          Object.entries(expected).every(([key, expectedValue]) => row[key] === expectedValue));
        entry.artifacts = [];
        for (const file of delivery.artifacts || []) {
          if (!file.fileName?.match(/\.(png|md)$/i)) continue;
          const path = taskPath + `/delivery/${file.id}/content`;
          const authorized = await request(path, {binary: true});
          const anonymous = await request(path, {authenticated: false, binary: true});
          const bytes = Buffer.from(await authorized.arrayBuffer());
          const checksum = digest(bytes);
          const name = file.fileName.split('/').at(-1);
          entry.artifacts.push({name, sha256: checksum, authorized: authorized.status,
            anonymous: anonymous.status, integrity: authorized.ok && checksum === file.sha256 && bytes.length === file.size,
            ...(name.endsWith('.md') && authorized.ok ? {
              imageReferences: [...bytes.toString('utf8').matchAll(/!\[[^\]]*\]\(([^)]+)\)/g)].map(match => match[1])
            } : {})});
          if (authorized.ok && checksum === file.sha256 && /^[A-Za-z0-9_.-]+$/.test(name))
            await writeFile(resolve(output, `${entry.case}-${label}-${sample}-${name}`), bytes);
        }
        entry.pngCount = entry.artifacts.filter(file => file.name.endsWith('.png') && file.integrity).length;
        entry.reportDelivered = entry.artifacts.some(file => file.name.endsWith('.md') && file.integrity);
        const references = entry.artifacts.flatMap(file => file.imageReferences ?? []);
        const pngs = new Set(entry.artifacts.filter(file => file.name.endsWith('.png') && file.integrity).map(file => file.name));
        entry.relativeImageReferencesVerified = references.length > 0 && references.every(path =>
          /^[\w-]+(?:\/[\w-]+)*\.png$/.test(path) && pngs.has(path.split('/').at(-1)));
      }
      await save();
      console.log(name, label, entry.status, entry.modelRequests, entry.providerTokens, entry.pngCount, entry.numericVerified);
      assert.ok(terminal.has(entry.status), 'The test task did not reach a terminal state');
    }
  }
} catch (error) {
  result.error = error.message;
  throw error;
} finally {
  await save();
}
