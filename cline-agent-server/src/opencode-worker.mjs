import {analyzeCommand,submitAnalysis,useAnalyzeCommand} from './analysis-command.mjs';
import {installAnalysisGuide} from './workspace-guide.mjs';
import {bindParameters} from './parameter-gateway.mjs';
import {resourceChannel} from './opencode-analysis/resource-receipts.mjs';
import {analysisTools} from './analysis-tools.mjs';
import {runtimeProvider, skillServer, skillServerConfig, waitForSkillCatalog} from './opencode-discovery.mjs';
import {turnCompaction} from './opencode-compaction/index.mjs';
import {waitForShellResults, waitForTurn} from './opencode-long-task.mjs';
import { createHash } from 'node:crypto';
import { lstatSync } from 'node:fs';
import {collaborationGrant, waitForCollaboration} from './opencode-collaboration/index.mjs';
import { chmod, chown, unlink, lstat, mkdir, readFile, realpath, writeFile } from 'node:fs/promises';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { startOpenCodeNative } from '../../coding-agent-node/src/opencode-native-process.js';
import { OpenCodeSessionApi, OPENCODE_VERSION } from '../../coding-agent-node/src/opencode-session-api.js';
import { openCodeSessionScope, restoreOpenCodeSessionScope } from './opencode-events.mjs';
import { allowsOpenCodeRuntimeTool, templateWorkflowTools, workflowPath, calendarTools, calendarPath } from './task-contract.mjs';
import { openCodeQuestions } from './opencode-questions.mjs';
import { openCodeLocalCredential } from './opencode-local-auth.mjs';
import { restoredAliases } from './opencode-workspace/index.mjs';

const python = fileURLToPath(new URL('./opencode-python.mjs', import.meta.url));
const modelProvider = 'runtime';
const exploreAgent = 'runtime-explore';
const agents = {
  'runtime-coding': 'Implement and verify changes in the authorized task workspace',
  'runtime-attachments': 'Work with the authorized files supplied for this task',
  'runtime-analysis': 'Analyze the frozen datasets supplied by Runtime OS',
  'runtime-planning': 'Prepare the requested plan or structured proposal',
};

export async function acceptsReportSections(config, workspace) {
  if (config.openCodeAgent !== 'runtime-analysis' || config.openCodeStudio || config.nativeAnalysisText ||
      !config.toolPermissions.includes('editor') || !/^input\/data\/\d+\/data-supply-manifest\.json$/.test(config.analysisMetadataPath) ||
      !config.deliveryRules?.some(rule => rule.type === 'RESULT' && rule.directory === 'output/result' &&
        rule.maxCount >= 1 && rule.formats?.includes('json'))) return false;
  const path = join(workspace, config.analysisMetadataPath);
  try {
    const stat = await lstat(path);
    if (!stat.isFile() || stat.size > 16 * 1024 * 1024 || await realpath(path) !== path) return false;
    const {resultSchema:schema} = JSON.parse(await readFile(path, 'utf8'));
    return schema?.type === 'object' && schema.required?.length === 1 &&
      schema.required[0] === 'reportMarkdown' && schema.properties?.reportMarkdown?.type === 'string';
  } catch { return false; }
}

export async function nativeImageAttachments(workspace) {
  const root = await realpath(workspace);
  const manifestPath = join(root, 'input', 'manifest.json');
  let manifest;
  try {
    const info = await lstat(manifestPath);
    if (!info.isFile() || info.nlink !== 1 || info.size > 256 * 1024 || await realpath(manifestPath) !== manifestPath)
      throw Error('Invalid Native input manifest');
    manifest = JSON.parse(await readFile(manifestPath, 'utf8'));
  } catch (error) {
    if (error.code === 'ENOENT') return [];
    throw error;
  }
  if (manifest.schemaVersion !== 'coding_node_input.v1' || !Array.isArray(manifest.files))
    throw Error('Invalid Native input inventory');

  let total = 0;
  const attachments = [];
  const seen = new Set();
  for (const file of manifest.files) {
    if (typeof file?.path !== 'string' || !/^input\/data\/\d+\/[^/\\\u0000-\u001f]+\.(png|jpe?g|gif|webp)$/i.test(file.path)
        || !Number.isSafeInteger(file.size) || file.size < 1 || file.size > 5 * 1024 * 1024
        || seen.has(file.path)) continue;
    if (attachments.length >= 8 || total + file.size > 12 * 1024 * 1024) continue;
    const path = resolve(root, file.path);
    const info = await lstat(path);
    if (!info.isFile() || info.nlink !== 1 || info.size !== file.size || await realpath(path) !== path)
      throw Error('Authorized image differs from the Native input inventory');
    seen.add(file.path);
    total += file.size;
    attachments.push({ uri: pathToFileURL(path).href, name: basename(path) });
  }
  return attachments;
}

export async function readOpenCodeTurnText(api, sessionId, promptId, signal, observedText = []) {
  const segments = [];
  let finalText;
  for await (const message of api.history(sessionId, signal)) {
    if (message.type === 'user') {
      if (message.id !== promptId) throw Error('OpenCode transcript contains a newer user message');
      return finalText ?? (segments.reverse().join('\n') || observedText.join('\n'));
    }
    if (message.type !== 'assistant' || finalText !== undefined) continue;
    if (message.content.some(part => part.type === 'tool') || message.finish === 'tool-calls'
        || message.finish === 'length') {
      // Never cross a tool or truncation boundary to pick an earlier reply.
      // An empty answer still allows the normal file delivery checks.
      finalText = segments.reverse().join('\n');
      continue;
    }
    const segment = message.content.filter(part => part.type === 'text').map(part => part.text).join('\n');
    // History is newest first. Only a terminal answer supersedes progress.
    // Older transcripts without finish metadata retain their original ordering.
    if (message.finish === 'stop') finalText = segment.trim() ? segment : observedText.join('\n');
    if (segment) segments.push(segment);
  }
  throw Error('OpenCode turn is absent from native history');
}

export async function runOpenCodeTurn(api, id, promptId, promptInput, inScope, emit, signal, onQueued) {
  const observer = new AbortController();
  const observationSignal = AbortSignal.any([signal, observer.signal]);
  const observedText = [];
  let terminalEvent;
  // Live activity is optional. The native wait and transcript own completion.
  const events = (async () => {
    const stream = await api.subscribe(observationSignal);
    for await (const event of stream) {
      if (!inScope(event)) continue;
      // The native history can store completed text separately from the
      // message record. Capture only native text from this serialized turn.
      if (event.data.sessionID === id && event.type === 'session.text.ended'
          && typeof event.data.text === 'string' && event.data.text) {
        observedText.push(event.data.text);
      }
      if (event.data.sessionID === id) {
        if (event.type === 'session.tool.called') observedText.length = 0;
        if (event.type === 'session.execution.started') {
          terminalEvent = undefined;
          observedText.length = 0;
        }
        if (['session.execution.failed', 'session.execution.interrupted'].includes(event.type)) terminalEvent = event;
      }
      const metadata = event.data.metadata?.metadata ?? event.data.metadata;
      if (promptInput.waitForShell && event.data.sessionID === id && event.type === 'session.tool.success'
          && metadata?.status === 'running' && metadata.shellID) continue;
      emit(event);
    }
  })().catch(() => {});
  try {
    const { text, imageAttachments, imageInput } = promptInput;
    const hasImages = imageAttachments.length > 0;
    const unavailable = '\nImage content is unavailable in this turn. State that limitation and analyze the remaining authorized data.';
    const prompt = { id: promptId, text: hasImages && imageInput !== true ? text + unavailable : text,
      ...(hasImages && imageInput === true ? { files: imageAttachments } : {}) };
    if(useAnalyzeCommand(promptInput)){
      promptId=await submitAnalysis(api,id,text,signal);
    }else{
      let queued;
      try {
        queued = await api.prompt(id, prompt, signal);
      } catch (error) {
        if (!prompt.files || !error.imageAdmissionRejected) throw error;
        queued = await api.prompt(id, { id: promptId, text: text + unavailable }, signal);
      }
      if (queued.data?.id !== promptId || queued.data?.sessionID !== id) throw Error('Unbound OpenCode message');
    }
    onQueued();
    await waitForTurn(api, id, promptId, signal);
    if (promptInput.waitForShell && await waitForShellResults(api,id,promptId,signal,emit)) {
      // Only the durable post-resumption reply can supersede a provisional answer.
      observedText.length = 0;
    }
    if (promptInput.collaboration) {
      await waitForCollaboration(api,id,signal);
    } else if (promptInput.waitForSubagents) {
      // A parent can go idle while its children are still working. Only OpenCode
      // resumes the parent when they finish, so keep the native session available.
      for (;;) {
        const children = await api.children(id, 255, signal);
        if (children.length === 255) throw Error('OpenCode child Session inventory exceeds the Worker limit');
        const active = children.filter(({ time }) => (time?.busy ?? time?.created ?? 0) > (time?.idle ?? 0));
        if (active.length === 0) break;
        await Promise.all(active.map(child => api.wait(child.id, signal)));
        await api.wait(id, signal);
      }
    }
    const delivered = await api.message(id, promptId, signal);
    const info = (await api.status(id, signal)).data;
    if (delivered.data?.id !== promptId || delivered.data?.type !== 'user')
      throw Error('OpenCode did not complete the bound turn');
    if (info?.outcome !== 'succeeded') {
      const interrupted = info?.outcome === 'interrupted';
      const failed = info?.outcome === 'failed';
      const event = terminalEvent?.type === 'session.execution.' + info?.outcome ? terminalEvent.data : undefined;
      let nativeError = failed ? event?.error : undefined;
      if (failed && !nativeError) {
        // The durable idle record contains the native error even if SSE disconnected.
        try {
          const diagnosticSignal = AbortSignal.any([signal, AbortSignal.timeout(2000)]);
          let idle;
          for await (const entry of api.history(id, diagnosticSignal, {limit: 100})) {
            if (entry.type === 'idle' && !idle) idle = entry;
            if (entry.type !== 'user') continue;
            if (entry.id === promptId && idle?.outcome === 'failed') nativeError = idle.error;
            break;
          }
        } catch { /* Native outcome remains authoritative when history is unavailable. */ }
      }
      const message = typeof nativeError?.message === 'string' && nativeError.message.trim();
      const summaryLimit = nativeError?.type === 'compaction.failed'
        && message === 'Compaction summary reached the output token limit';
      const emptySummary = nativeError?.type === 'compaction.failed' && message === 'Compaction produced no summary';
      const error = Error(emptySummary
        ? '上下文压缩未生成摘要，本轮分析未完成。'
        : summaryLimit
        ? 'OpenCode 上下文压缩摘要达到模型输出上限，未能完成本轮任务。'
        : message || (interrupted ? 'Native execution was interrupted' : 'OpenCode did not complete the bound turn'));
      if (failed || interrupted) error.openCodeFailure = {
        outcome: info.outcome, type: nativeError?.type, status: nativeError?.status, reason: event?.reason,
      };
      throw error;
    }
    return await readOpenCodeTurnText(api, id, promptId, signal, observedText);
  } finally {
    observer.abort();
    await events;
  }
}

// Resolve through the task-local broker. A missing directory must not expand permissions.
async function businessAgents(config) {
  if (!config.runtimeTools?.includes('business_agents')) return [];
  try {
    const response = await fetch('http://127.0.0.1:18329/mcp', {
      method:'POST', signal:AbortSignal.timeout(8000),
      headers: { Authorization:'Bearer '+openCodeLocalCredential, 'Content-Type':'application/json', Accept:'application/json, text/event-stream' },
      body:JSON.stringify({jsonrpc:'2.0', id:'agent-directory', method:'tools/call',
        params:{name:'business_agents', arguments:{}}}),
    });
    if (!response.ok) return [];
    const {result} = await response.json();
    if (result.isError) return [];
    const list = JSON.parse(result.content[0].text).agents;
    return Array.isArray(list) ? list : [];
  } catch { return []; }
}

// Both native interfaces share the same task-scoped broker and its Java grants.
// Direct schemas remain discoverable even when Code Mode search has no matches.
// Set by the trusted worker image only. Task input cannot change exposure.
const resourceExposure='dual';
export function resourceServers(codeMode,credential,channel,directAlias=true) {
  const server={type:'remote',url:'http://127.0.0.1:18329/mcp',protocol:'legacy',pool:false,
    headers:{Authorization:'Bearer '+credential,...(channel?{'x-runtime-resource-channel':channel}:{})}};
  // Code Mode can call either alias. Observe both on the same isolated transport.
  return {runtime_resources:{...server,codemode:codeMode},
    ...(codeMode&&directAlias?{runtime_direct:{...server,codemode:false}}:{})};
}

// Only bundled methodology is ambient. User-maintained Skills keep their signed discovery path.
function analysisReview(config, agent, level) {
  if (agent !== 'runtime-analysis' || config.openCodeStudio ||
      !['skills','read_files','python_execute'].every(p => config.toolPermissions.includes(p))) return {};
  if (level !== 'core') return {};
  // Load once via native instructions. Specialty Skills remain discoverable on demand.
  const core = new URL('../../coding-agent-node/skills/analysis-core/SKILL.md', import.meta.url);
  return { instructions: [fileURLToPath(core)], experimental: { todo: true } };
}

export function openCodeWorkerPermissions(config, agent, directory = [], exposure=resourceExposure,
    reviewLevel=process.env.RUNTIME_ANALYSIS_REVIEW ?? 'core') {
  const review = analysisReview(config, agent, reviewLevel);
  const allow = (action, resource = '*') => ({ action, resource, effect: 'allow' });
  const deny = (action, resource = '*') => ({ action, resource, effect: 'deny' });
  const resources = (config.runtimeTools ?? []).filter(tool => allowsOpenCodeRuntimeTool(config,tool) && !templateWorkflowTools.includes(tool));
  const workflows = agent !== 'runtime-planning' && !config.openCodeStudio && templateWorkflowTools.every(t=>config.runtimeTools?.includes(t));
  const delegates = resources.includes('business_agents') && agent !== 'runtime-planning'
    ? directory.filter(a => typeof a?.id === 'string' && /^[a-z0-9_-]{1,100}$/.test(a.id)
      && typeof a.description === 'string' && typeof a.prompt === 'string').slice(0,12) : [];
  const scoped = agent === 'runtime-analysis' && !config.openCodeStudio && resources.length > 0;
  const codeMode = scoped && exposure!=='direct';
  const directAlias = codeMode && exposure==='dual';
  const browser = config.openCodeOciShell===true && agent!=='runtime-planning' && !config.openCodeStudio
    && ['editor','read_files','python_execute'].every(p=>config.toolPermissions.includes(p));
  // Only the trusted task launcher can mount the scoped Java relay outside /workspace.
  const business = browser && agent==='runtime-analysis' && process.env.RUNTIME_BUSINESS_BROWSER==='1'
    && lstatSync('/io/business.sock',{throwIfNoEntry:false})?.isSocket()===true;
  const progress = ['runtime-analysis','runtime-attachments'].includes(agent) && !config.openCodeStudio &&
    ['editor','read_files','python_execute'].every(p=>config.toolPermissions.includes(p));
  const fileInspection = progress || (['runtime-coding','runtime-attachments'].includes(agent)
    && !config.openCodeStudio && ['read_files','python_execute'].every(p=>config.toolPermissions.includes(p)));
  const dashboard = progress && config.chartOutputMode==='HTML_JS' && !config.composableReport &&
    config.deliveryRules?.some(r=>r.directory==='output' && r.type==='REPORT' && r.formats.includes('html'));
  const canExplore = agent !== 'runtime-planning' && !config.openCodeStudio &&
    config.toolPermissions.includes('read_files') && config.toolPermissions.includes('python_execute');
  const sameScope = canExplore && config.openCodeOciShell===true && config.toolPermissions.includes('editor');
  const nativeReadTools = [['read_files','read'], ['search_codebase','glob'], ['search_codebase','grep'], ['skills','skill']]
    .filter(([capability]) => config.toolPermissions.includes(capability)).map(([,action]) => allow(action));
  const calendar = calendarTools.map(t=>allow('system_calendar_'+t));
  const permissions = [deny('*'), ...calendar,
    ...(progress && resources.length ? [allow('runtime_analysis_diagnose')] : []),
    ...resources.map(tool => allow('runtime_resources_' + tool)),
    ...(workflows ? templateWorkflowTools.map(t=>allow('template_workflow_'+t)) : []),
    ...nativeReadTools,
    ...(review.experimental?.todo ? [allow('todowrite')] : []),
    ...(config.openCodeOciShell===true&&agent!=='runtime-planning'?[allow('shell')]:[]),
    ...(config.openCodeQuestions === true ? [allow('question')] : []),
    ...(scoped ? [deny('webfetch')] : []),
    // Native fetch authorizes METHOD + pathname separately from execute.
    // Only expose this worker's skill catalog under the existing Java grant.
    ...(codeMode ? [allow('execute'), deny('external_directory'),
      ...(config.toolPermissions.includes('skills') ? [allow('opencode_api', 'GET /api/skill')] : []),
    ] : []),
    ...(directAlias ? resources.map(name=>allow('runtime_direct_'+name)) : []),
    ...(canExplore ? [allow('subagent', exploreAgent)] : []),
    ...(sameScope ? [allow('subagent', 'runtime-shell')] : []),
    ...delegates.map(a => allow('subagent', 'business-' + a.id)),
    ...(config.toolPermissions.includes('python_execute') ? [allow('runtime_python_execute')] : []),
    ...(progress ? [allow('runtime_python_status'),...analysisTools.map(t=>allow('runtime_python_'+t.name)),
      // MCP advertises this companion only for verified executable guides.
      ...(analysisTools.some(t=>t.name==='analysis_query')?[allow('runtime_python_analysis_run_guide')]:[])] : []),
    ...(fileInspection ? [allow('runtime_python_files'),allow('runtime_python_excel_inspect'),allow('runtime_python_excel_read'),allow('runtime_python_excel_profile'),allow('runtime_python_excel_search')] : []),
    ...(dashboard ? [allow('runtime_python_dashboard'),allow('runtime_python_frontend_generate_chart'),
      allow('runtime_python_frontend_generate_report')] : []),
    ...(browser ? [allow('runtime_browser_test')] : []),
    ...(business ? [allow('business_*')] : []),
    ...(config.toolPermissions.includes('editor') ? [allow('edit', config.openCodeStudio ? 'work/studio/*' : '*')] : []),
    deny('edit', 'input/*'), deny('edit', '.agents/*'), deny('edit', '.opencode/*'), deny('edit', 'opencode.json*'),
  ];
  const profiles = Object.fromEntries(Object.entries(agents).map(([id, description]) =>
    [id, { mode: 'primary', description, permissions }]));
  // This child uses the task socket. Read-only and business profiles retain their narrower grants.
  if (sameScope) profiles['runtime-shell'] = {
    mode: 'subagent',
    description: 'Execute commands in the current task workspace under the same Shell grant.',
    permissions: [deny('*'), ...nativeReadTools, allow('shell')],
  };
  // Delegates reason over the supplied question. They never inherit workspace or data tools.
  for (const child of delegates) profiles['business-' + child.id] = {
    mode:'subagent', description:child.description.slice(0,360), prompt:child.prompt.slice(0,8000),
    permissions:[deny('*'), ...calendar],
  };
  if (canExplore) profiles[exploreAgent] = {
    mode: 'subagent',
    description: 'Review the authorized task workspace and summarize relevant evidence.',
    permissions: [deny('*'), ...calendar, ...nativeReadTools],
  };
  const collaboration = canExplore && agent === 'runtime-analysis' && config.openCodeCollaboration === true;
  if (collaboration) {
    profiles[exploreAgent].permissions.push(allow('subagent','runtime-review'));
    profiles['runtime-review'] = {
      mode:'subagent', description:'Independently verify evidence in the authorized workspace.',
      permissions:[deny('*'), ...nativeReadTools],
    };
  }
  return { permissions, profiles, review, resources, codeMode, directAlias, browser, business, workflows, collaboration, progress, dashboard, fileInspection };
}

export async function openCodeWorker(config, session, observeGuide) {
  if (process.platform !== 'linux' || process.getuid?.() !== 0 || config.coreUid !== 10001 ||
      config.workspaces.project !== '/workspace' || !config.deliveryBinding)
    throw Error('OpenCode requires the restricted Native Silo Worker');
  const { coreUid, model, modelOptions = {} } = config;
  const agent = config.openCodeAgent ?? 'runtime-analysis';
  if (!Object.hasOwn(agents, agent)) throw Error('Unknown OpenCode Agent profile');
  const { contextWindow, maxOutputTokens, imageInput } = modelOptions;
  if (![contextWindow, maxOutputTokens].every(Number.isSafeInteger) ||
      maxOutputTokens < 1 || contextWindow <= maxOutputTokens)
    throw Error('OpenCode requires valid published context and output limits');
  const imageAttachments = (!session.resumeNativeTaskId || session.userContinuation) && ['runtime-analysis', 'runtime-attachments'].includes(agent)
    ? await nativeImageAttachments(session.workspace) : [];
  const profile = join(session.dir, 'opencode');
  await chmod(session.dir, 0o711);
  await mkdir(profile, { mode: 0o700, recursive: !!session.resumeNativeTaskId });
  await chown(profile, coreUid, coreUid);
  const configFile = join(dirname(profile), 'opencode-worker.json');
  const { permissions, profiles, review, resources, codeMode, directAlias, browser, business, workflows, collaboration, progress, dashboard, fileInspection } = openCodeWorkerPermissions(config, agent, await businessAgents(config));
  const guide=agent==='runtime-analysis' && await installAnalysisGuide(session.workspace,config,
    {review,resources,browser,business,workflows,codeMode,directAlias,progress,dashboard},observeGuide);
  // Project the signed minimum only. File discovery never authorizes or seals delivery.
  const reportRule=dashboard && config.deliveryRules.length===1 ? config.deliveryRules[0] : null;
  const reportArgs=reportRule?['--report-rule',JSON.stringify({
    minCount:reportRule.minCount,formats:reportRule.formats
  })]:[];
  const progressDir = progress ? join(session.dir,'analysis-progress') : undefined;
  if(progressDir){
    await mkdir(progressDir,{mode:0o700,recursive:true});
    if(!(await lstat(progressDir)).isDirectory()||await realpath(progressDir)!==progressDir)
      throw Error('Invalid progress store');
    await chown(progressDir,coreUid,coreUid);
  }
  const sdkProfile=agent==='runtime-analysis'||progress;
  const reportSections = await acceptsReportSections(config, session.workspace);
  if (reportSections) permissions.push({action:'runtime_report_section',resource:'*',effect:'allow'});
  const channel=codeMode?resourceChannel(configFile,coreUid,resources):undefined;
  await writeFile(configFile, JSON.stringify({
    providers: { [modelProvider]: runtimeProvider(model, modelOptions) },
    plugins: [
      new URL('./opencode-compaction/', import.meta.url).href,
      ...(collaboration ? [new URL('./opencode-collaboration/',import.meta.url).href] : []),
      ...(agent === 'runtime-analysis' && (config.analysisMetadataPath || codeMode) && !config.openCodeStudio
        ? [new URL('./opencode-analysis/', import.meta.url).href] : []),
      ...(config.toolPermissions.includes('editor') && !config.openCodeStudio && agent !== 'runtime-planning'
        ? [new URL('./opencode-workspace/', import.meta.url).href] : []),
    ],
    default_agent: agent,
    ...turnCompaction(agent),
    ...review,
    ...(guide?.command?{commands:{analyze:analyzeCommand}}:{}),
    ...(config.openCodeOciShell===true?{shell:'/opt/runtime-os/coding-node/service/src/oci-shell-client.mjs'}:{}),
    permissions,
    // Keep the profile used by persisted sessions available on continuation.
    agents: profiles,
    mcp: { servers: {
      ...(config.openCodeMcpSkills === true && config.toolPermissions.includes('skills')
        ? {[skillServer]: skillServerConfig(openCodeLocalCredential)} : {}),
      ...(reportSections ? {runtime_report:{
        type:'local', command:['/usr/local/bin/python3','-I','-B',
          fileURLToPath(new URL('./opencode-report.py',import.meta.url))],
        cwd:'/workspace',codemode:false,protocol:'legacy',
      }} : {}),
      ...(progress && resources.length ? {runtime:{
        type:'remote',url:'http://127.0.0.1:18329/mcp',protocol:'legacy',codemode:false,pool:false,
        headers:{Authorization:'Bearer '+openCodeLocalCredential,'x-runtime-analysis-only':'guard'}
      }} : {}),
      system_calendar: {
        type: 'remote', url: 'http://127.0.0.1:18329'+calendarPath, protocol: 'legacy', codemode: false, pool: false,
        headers: { Authorization: 'Bearer ' + openCodeLocalCredential },
      },
      ...(business ? {business:{
        type:'local',command:[process.execPath,fileURLToPath(new URL('./business-worker.cjs',import.meta.url)),
          ...(process.env.RUNTIME_BROWSER_CODEGEN==='1'?['--tests']:[])],
        cwd:'/workspace',codemode:false,protocol:'legacy',timeout:{execution:55000},
      }} : {}),
      ...(browser ? {runtime_browser:{
        type:'local',command:[process.execPath,fileURLToPath(new URL('./opencode-browser.mjs',import.meta.url)),
          ...(browser && !sdkProfile && process.env.RUNTIME_BROWSER_DESKTOP_ONLY==='1'?['--desktop-only']:[]),
          ...(browser && process.env.RUNTIME_BROWSER_DIAGNOSTICS==='1'?['--diagnostics']:[]),
          ...(browser && process.env.RUNTIME_BROWSER_CODEGEN==='1'?['--codegen']:[]),
          ...(sdkProfile ? ['--desktop-only',
            ...(dashboard ? ['--progress-dir',progressDir,...reportArgs] : [])] : [])],
        cwd:'/workspace',codemode:false,protocol:'legacy',timeout:{execution:48000},
      }} : {}),
      ...(config.toolPermissions.includes('python_execute') ? { runtime_python: {
        type: 'local', command: [process.execPath, python,
          ...(process.env.ANALYSIS_DUCK_THREADS ? ['--engine-limits', [process.env.POLARS_MAX_THREADS,
            process.env.ANALYSIS_DUCK_THREADS,process.env.ANALYSIS_DUCK_MEMORY_MIB,
            process.env.ANALYSIS_DUCK_TEMP_MIB].join(',')] : []),
          ...(fileInspection ? ['--mounted-files'] : []),
          ...(progressDir ? ['--progress-dir',progressDir] : []),
          ...(progressDir && config.openCodeQuestions === true ? ['--native-questions'] : []),
          ...(progressDir && config.nativeAnalysisText === true ? ['--text-analysis'] : []),
          ...(progressDir && reportSections && !dashboard ? ['--section-report'] : []),
          ...(dashboard ? ['--dashboard',...reportArgs] : []),
          ...(sdkProfile && !config.openCodeStudio && config.toolPermissions.includes('editor')
            ? ['--create-source','--output-tokens',String(maxOutputTokens)] : []),
          ...(sdkProfile && !config.openCodeStudio && config.toolPermissions.includes('read_files')
            ? ['--dataset-profile'] : [])], cwd: '/workspace', codemode: false,
        protocol: 'legacy', timeout: { execution: 130000 },
      } } : {}),
      ...(workflows ? { template_workflow: {
        type: 'remote', url: 'http://127.0.0.1:18329'+workflowPath, protocol: 'legacy', codemode: false, pool: false,
        timeout: { execution: 1020000 },
        headers: { Authorization: 'Bearer ' + openCodeLocalCredential },
      } } : {}),
      ...(resources.length ? resourceServers(codeMode,openCodeLocalCredential,channel?.key,directAlias) : {}),
    } },
  }), { flag: 'wx', mode: 0o440 });
  await chown(configFile, 0, coreUid);
  const lifecycle = new AbortController();
  const native = await startOpenCodeNative({ executable: '/opt/runtime-os/opencode/opencode',
    workspace: session.workspace, profile, configFile, localCredential: openCodeLocalCredential,
    uid: coreUid, signal: lifecycle.signal });
  const api = new OpenCodeSessionApi(native.request);
  let parameters;
  const close = async () => {
    parameters?.close();
    channel?.close();
    lifecycle.abort();
    await native.close();
  };
  try {
    const id = session.resumeNativeTaskId ?? 'ses_' + createHash('sha256').update(session.id).digest('hex').slice(0, 32);
    if (progressDir || channel) {
      if(progress && agent==='runtime-analysis' && (config.analysisMetadataPath||codeMode))
        parameters=bindParameters(configFile,id,maxOutputTokens,process.env.RUNTIME_PARAMETER_MODE);
      const marker=configFile+'.progress';
      const deniedNative=permissions.filter(p=>p.effect==='deny'&&p.action!=='*'&&p.resource==='*').map(p=>p.action);
      await writeFile(marker,JSON.stringify({id,progressDir,resources,directAlias,deniedNative,parameterChannel:parameters?.key}),{flag:'wx',mode:0o440});
      await chown(marker,0,coreUid);
    }
    const signal = AbortSignal.timeout(15000);
    // A native Session with a title does not start an auxiliary title-generation request.
    const title = config.toolPermissions.length === 0 ? 'Runtime OS conversation'
      : ['runtime-analysis', 'runtime-attachments'].includes(agent) ? 'Runtime OS analysis' : undefined;
    const bound = session.resumeNativeTaskId ? await api.status(id, signal)
      : await api.create({ id, agent, model: { id: model, providerID: modelProvider },
        ...(title ? {title} : {}) }, signal);
    if (bound?.data?.id !== id || bound.data.model?.id !== model || bound.data.model?.providerID !== modelProvider)
      throw Error('OpenCode Session binding differs');
    if (config.openCodeMcpSkills === true) await waitForSkillCatalog(api, signal);
    // The model broker credential lives in the native service environment.
    // Native shell children receive their own runtime environment instead.
    await api.setShellEnvironment(id, {
      PATH:'/usr/local/bin:/usr/bin:/bin', HOME:'/workspace/work', LANG:'C.UTF-8',
      PYTHONDONTWRITEBYTECODE:'1', MPLBACKEND:'Agg', MPLCONFIGDIR:'/tmp/matplotlib',
      MATPLOTLIBRC:'/opt/chatchat/matplotlib',
    }, signal);
    if (session.resumeNativeTaskId && !session.userContinuation) {
      const history = api.history(id, signal, { type: 'user', limit: 1 });
      const latest = await history.next();
      await history.return();
      if (latest.done || latest.value?.type !== 'user')
        throw Error('OpenCode interrupted Session has no persistently bound prompt');
      await api.cancel(id, signal);
      await api.wait(id, signal);
    }
    const inScope = session.resumeNativeTaskId
      ? await restoreOpenCodeSessionScope(api, id, signal)
      : openCodeSessionScope(id);
    if (session.resumeNativeTaskId && config.toolPermissions.includes('editor') &&
        !config.openCodeStudio && agent !== 'runtime-planning') {
      const snapshot = await restoredAliases(api,id,signal);
      if (snapshot.paths.length) {
        await writeFile(configFile+'.paths', JSON.stringify(snapshot), {flag:'wx',mode:0o440});
        await chown(configFile+'.paths',0,coreUid);
      }
    }
    let attached = false;
    return { id, version: OPENCODE_VERSION, close, reportSections,
      ...(config.openCodeQuestions === true ? { questions: openCodeQuestions(api, id) } : {}),
      async turn(messageId, text, emit) {
        const promptId = 'msg_' + createHash('sha256').update(id + '\0' + messageId).digest('hex').slice(0, 32);
        const grantPath = configFile+'.collaboration';
        let published = false;
        try {
          if (collaboration) {
            const grant = await collaborationGrant(api,id,promptId,permissions,lifecycle.signal);
            await writeFile(grantPath,JSON.stringify(grant),{flag:'wx',mode:0o440});
            published = true;
            await chown(grantPath,0,coreUid);
          }
          return await runOpenCodeTurn(api, id, promptId, {
            analyze:guide?.command===true && !attached && !session.resumeNativeTaskId,
            text, imageAttachments: attached ? [] : imageAttachments, imageInput, collaboration,
            waitForShell: config.openCodeOciShell === true,
            waitForSubagents: Object.values(profiles).some(p => p.mode === 'subagent'),
          }, inScope, emit, lifecycle.signal, () => { attached = true; });
        } finally {
          if (published) await unlink(grantPath);
        }
      },
    };
  } catch (error) {
    await close();
    throw error;
  }
}
