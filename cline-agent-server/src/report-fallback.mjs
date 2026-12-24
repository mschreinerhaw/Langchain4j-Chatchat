// Request-local policy. Only trusted native tool outcomes can trip this switch.
// Never inspect model prose, SQL values or a workspace file for instructions.
import {createHash} from 'node:crypto';

const report = 'runtime_python_frontend_generate_report';
const python = 'runtime_python_execute';
const toolName = t => t?.function?.name ?? t?.name;
const states = new WeakMap();

function fingerprint(raw) {
  if (typeof raw !== 'string') return;
  let message = raw;
  try {
    const issue = JSON.parse(raw);
    message = issue.error?.message ?? issue.error ?? issue.detail ?? issue.message;
  } catch {
    // The native schema checker appends the complete rejected arguments.
    message = raw.split(/\r?\n\s*Arguments provided:/i, 1)[0];
    if (message.startsWith('{"error":')) {
      // A large MCP recovery block may be clipped by the event writer.
      const first = message.match(/^\{"error":("(?:[^"\\]|\\.)*")/);
      if (first) message = JSON.parse(first[1]);
    }
  }
  if (typeof message !== 'string' || !message.trim()) return;
  return createHash('sha256').update(message.trim().replace(/\s+/g,' ')).digest('hex');
}

function observe(state, event) {
  const p = event.payload;
  if (!p || !['tool.failed','tool.completed'].includes(event.eventType)) return;
  if (p.toolName === 'runtime_python_analysis_query' && event.eventType === 'tool.completed') {
    try {
      const result = JSON.parse(p.output);
      if (!result.scratch && !result.sampleScope && /^r_[a-f0-9]{20}$/.test(result.resultTable)) {
        state.refs = [...state.refs.filter(ref=>ref!==result.resultTable), result.resultTable].slice(-6);
      }
    } catch { /* A clipped receipt is not a source of verified identifiers. */ }
  }
  if (p.toolName !== report || !p.toolCallId || state.seen.has(p.toolCallId)) return;
  state.seen.add(p.toolCallId);
  const key = event.eventType === 'tool.failed' ? fingerprint(p.error) : undefined;
  state.failures = key ? (state.key === key ? state.failures + 1 : 1) : 0;
  state.key = key;
  state.recent = key ? [...(state.recent ?? []), {key,id:event.eventId}].slice(-4) : [];
  const [a,b,c,d] = state.recent;
  const alternating = d && a.key !== b.key && a.key === c.key && b.key === d.key;
  if ((state.failures === 2 || alternating) && !state.trip) {
    state.trip = {errorSha256:key, failures:alternating ? 4 : 2,
      firstEventId:alternating ? a.id : state.recent.at(-2).id, triggerEventId:event.eventId,
      ...(alternating ? {pattern:'ABAB',otherErrorSha256:a.key} : {pattern:'AA'})};
  }
}

// A registry record belongs to one worker allocation. Rebuild from the durable
// event stream after broker restart without counting an HTTP retry twice.
export function applyReportFallback(record, journal, body, notify) {
  if (!record.nativeSessionId || !Array.isArray(body.tools) ||
      !body.tools.some(t=>toolName(t)===report)) return false;
  const available = body.tools.filter(t=>toolName(t)!==report);
  const permitted = t=>[python,'write','edit','apply_patch','runtime_browser_chunk','shell'].includes(toolName(t));
  if (!available.some(permitted)) return false;
  let state = states.get(record);
  if (state?.session !== record.nativeSessionId) {
    state = {session:record.nativeSessionId, cursor:'0', seen:new Set(), refs:[]};
    states.set(record,state);
  }
  for (const e of journal.readAfter(state.cursor)) {
    if (e.sessionId === state.session) observe(state,e);
    state.cursor = e.eventId;
  }
  if (!state.trip) return false;
  const choice = body.tool_choice;
  if (choice?.type === 'allowed_tools') {
    const allowed = choice.allowed_tools ?? choice;
    if (!Array.isArray(allowed.tools)) return false;
    const remaining = allowed.tools.filter(t=>toolName(t)!==report);
    if (!remaining.some(permitted)) return false;
    allowed.tools = remaining;
  } else if (toolName(choice)===report) body.tool_choice='auto';
  body.tools = available;
  const has = name=>available.some(t=>toolName(t)===name);
  const hint = [
    (state.trip.pattern==='ABAB' ? '报告装配两种错误交替重复，' : '报告装配连续两次出现同一错误，')+'当前任务已停用 runtime_python_frontend_generate_report。忽略之前的装配重试建议。现在必须复用已有结果，自己编写代码生成报告，完成桌面验收后交付。',
    'Now write code to finish the requested offline HTML in output/. Reuse existing verified results. Do not repeat completed queries or paste figures from memory.',
    has(python) ? 'Use runtime_python_execute with short Python code. 为避免输出截断，先用十几行代码生成完整可读的报告，优先复用 SDK 排版，无需手写大段 HTML/CSS。示例（替换引用、字段名、标题和说明，可按需组合多个结果或自定义）：from analysis_sdk import read_table, Report; df=read_table("result:<resultTable>"); r=Report("标题"); r.summary("根据结果生成说明"); r.table(df.to_pandas(),"指标及单位"); r.save("output/report.html")。df 是 Polars 表。若需长代码请分步写入。' : '',
    state.refs.length ? 'Recent resultTable identifiers: '+state.refs.join(', ')+'.' : '',
    has('runtime_python_status') ? 'Use runtime_python_status if you need current result paths or fields.' : '',
    'Read only authorized data. Escape HTML, preserve evidence and units, verify the numbers, and deliver one final report.',
    has('runtime_browser_test') ? 'Run runtime_browser_test on desktop and repair any failures before delivery.' : ''
  ].filter(Boolean).join(' ');
  // Reinforce the transition on outbound requests only. OpenCode still owns
  // the original transcript, compaction and execution permissions.
  if (Array.isArray(body.messages)) {
    const at = body.messages.findIndex(m=>m.role!=='system' && m.role!=='developer');
    const index = at===-1 ? body.messages.length : at;
    body.messages = [...body.messages.slice(0,index),{role:'system',content:hint},...body.messages.slice(index)];
  } else if (Array.isArray(body.input)) {
    body.instructions = [body.instructions,hint].filter(Boolean).join('\n');
  }
  body.tools = available.map(t=>{
    if (!permitted(t) && toolName(t)!=='runtime_python_status') return t;
    const def = t.function ?? t;
    const copy = {...def, description:(toolName(t)===python || !has(python) && permitted(t)
      ? hint : 'Report assembly paused after repeated failures. Complete delivery with code.')
      +' '+(def.description??'')};
    return t.function ? {...t,function:copy} : copy;
  });
  if (!state.logged) {
    notify({...state.trip,toolName:report,action:'code_delivery',registeredResults:state.refs.length});
    state.logged=true;
  }
  return true;
}
