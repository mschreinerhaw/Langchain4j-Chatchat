import {constants} from 'node:fs';
import {createHash} from 'node:crypto';
import {open, opendir, realpath} from 'node:fs/promises';
import {DatabaseSync} from 'node:sqlite';

const text = {type:'string'};
const names = {type:'array',items:text};
export const dashboardTool = {
  name:'dashboard',
  description:'Build a deliverable offline HTML in output/ with bundled ECharts, CSS, linked hover, dropdowns, range, reset and tabs. No installation or copy needed. All row fields displayed. Use dashboardInputs arguments from Python receipts for exact file rows (work/ or output/result/ JSON), or supply inline rows. Returns path, bindings and optional browserSteps for one browser test.',
  inputSchema:{type:'object',additionalProperties:false,required:['title','x','charts'],properties:{
    title:text,subtitle:text,summary:text,theme:{type:'string',enum:['professional','financial','dashboard','minimal','presentation','print']},
    fileName:{type:'string',maxLength:96,description:'Final .html filename without directories. Existing files never overwritten.'},
    rows:{type:'array',items:{type:'object',additionalProperties:true},maxItems:5000},
    rowsFile:text,rowsKey:{type:'string',description:'Top-level array key when rowsFile contains an object'},
    rowsSha256:{type:'string',description:'Optional exact file revision from status'},
    x:{type:'string',description:'Ordered axis field. Its range controls are automatic.'},
    filters:{...names,maxItems:8,description:'Dropdown grouping columns, independent of the x range. Include each grouping field in every row.'},
    charts:{type:'array',minItems:1,maxItems:12,items:{type:'object',additionalProperties:false,required:['type','y'],properties:{
      type:{type:'string',enum:['line','bar','area','stacked_bar','combo']},
      y:{oneOf:[text,names],description:'For dual axis combo use [bar field, line field]'},title:text}}},
    aggregates:{type:'array',maxItems:24,description:'Numeric cards ignoring nulls. Same field/op can appear in both scopes.',
      items:{type:'object',additionalProperties:false,required:['label','field','op','scope'],properties:{
        scope:{type:'string',enum:['all','visible'],description:'all = entire dataset unchanged. visible = responds to selection.'},
        label:text,field:text,op:{type:'string',enum:['sum','mean','min','max','count']},
        digits:{type:'integer',minimum:0,maximum:6},unit:text}}},
    metrics:{type:'array',maxItems:24,description:'Fixed literals supplied by caller. For calculated cards use aggregates.',
      items:{type:'object',additionalProperties:false,required:['label','value'],properties:{
      label:text,value:{oneOf:[text,{type:'number'}]},unit:text,format:{type:'string',enum:['percent'],description:'Numeric ratio'}}}},
    tabs:{type:'boolean'},columns:{type:'integer',minimum:1,maximum:4}
  }}
};

export const statusTool = {
  name:'status',
  description:'Read task-local progress after compaction or interruption. Mounted snapshot paths and sizes, directory availability, existing work scripts, source revisions, Python execution receipts, report components and output files. No execution or file contents.',
  inputSchema:{type:'object',additionalProperties:false,properties:{}}
};

// Only column names and counts, never sample values. This is a discovery
// hint; the Python renderer validates the complete input before delivery.
function rowSets(data) {
  try {
    const value = JSON.parse(data.toString());
    const candidates = Array.isArray(value) ? [[undefined,value]] : Object.entries(value ?? {}).slice(0,32);
    const found = [];
    for (const [rowsKey,rows] of candidates) {
      if (rowsKey?.length>64 || !Array.isArray(rows) || !rows.length || rows.length>5000 ||
          !rows[0] || typeof rows[0]!=='object' || Array.isArray(rows[0])) continue;
      const keys=Object.keys(rows[0]);
      if (!keys.length || keys.length>64 || keys.some(k=>typeof rows[0][k]==='object' && rows[0][k]!==null)) continue;
      const columns=keys.filter(k=>k.length<=48).slice(0,12);
      found.push({rowsKey,count:rows.length,columns,...(columns.length<keys.length?{partial:true}:{})});
      if(found.length===2)break;
    }
    return found;
  } catch { return []; }
}

async function inspect(path, describe=false) {
  const file = '/workspace/' + path;
  if (await realpath(file) !== file) return;
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const info = await handle.stat();
    if (!info.isFile() || info.nlink !== 1 || await realpath('/proc/self/fd/'+handle.fd) !== file) return;
    const item = {path, bytes:info.size};
    if (info.size > 2097152) return item;
    const data = Buffer.alloc(info.size);
    if ((await handle.read(data)).bytesRead !== info.size) return item;
    item.sha256 = createHash('sha256').update(data).digest('hex');
    if (describe && path.endsWith('.json') && data.length<=1048576 && /^(work|output\/result)\//.test(path)) {
      const arrays=rowSets(data);
      if (arrays.length) item.arrays=arrays;
    }
    if (path.endsWith('.py')) {
      // Source references are hints, never proof of execution.
      item.references = [...new Set(data.toString().match(/\b(?:analysis_sdk|dashboard|echarts_js|echarts_script|Report|metrics|tabs)\b/g))];
    } else if (path.endsWith('.html') && data.includes('id="echarts-license"')) {
      item.sdkMarkup = data.includes('class="board"') ? 'dashboard' : 'report';
    }
    return item;
  } finally { await handle.close(); }
}

// Bounded metadata only. Never walk links or read snapshot contents.
async function mountedInputs() {
  const base='/workspace/input/data';
  const snapshots=[];
  try {
    if (await realpath(base)!==base) return {state:'unavailable'};
    let scanned=0;
    for await (const dir of await opendir(base)) {
      if (++scanned>64) return {state:'partial',snapshots};
      if (!dir.isDirectory() || !/^\d{1,9}$/.test(dir.name)) continue;
      const parent=base+'/'+dir.name;
      if (await realpath(parent)!==parent) continue;
      for await (const entry of await opendir(parent)) {
        if (++scanned>64 || snapshots.length>=8) return {state:'partial',snapshots};
        if (!entry.isFile() || !/^source-\d+\.jsonl?$/.test(entry.name)) continue;
        const path=parent+'/'+entry.name;
        const fd=await open(path, constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
        try {
          const info=await fd.stat();
          if (info.isFile() && info.nlink===1 && await realpath('/proc/self/fd/'+fd.fd)===path)
            snapshots.push({path:path.slice('/workspace/'.length),bytes:info.size});
        } finally { await fd.close(); }
      }
    }
    return {state:'scanned',snapshots};
  } catch (e) { return {state:e.code==='ENOENT'?'missing':'unavailable',snapshots}; }
}

export async function progressStore(directory) {
  if (!directory.startsWith('/') || directory.startsWith('/workspace/') || directory === '/workspace'
      || await realpath(directory) !== directory) throw Error('Invalid task progress directory');
  const db = new DatabaseSync(directory+'/progress.sqlite');
  db.exec('PRAGMA busy_timeout=3000; CREATE TABLE IF NOT EXISTS receipts(seq INTEGER PRIMARY KEY, value TEXT)');
  const insert = db.prepare('INSERT INTO receipts(value) VALUES(?)');
  const last = db.prepare('SELECT value FROM receipts ORDER BY seq DESC LIMIT 32');
  return {
    async source(path) {
      return (await inspect(path).catch(()=>null))?.sha256;
    },
    save(receipt) {
      insert.run(JSON.stringify(receipt));
      db.exec('DELETE FROM receipts WHERE seq <= (SELECT MAX(seq) FROM receipts)-32');
    },
    checks(sha) {
      if (!/^[a-f0-9]{64}$/.test(sha)) throw Error('Invalid dashboard digest');
      const match = last.all().map(row=>JSON.parse(row.value)).find(r=>r.report?.sha256===sha);
      if (!match?.report?.browserSteps?.length) throw Error('No matching dashboard revision. Supply explicit steps.');
      return match.report.browserSteps;
    },
    browser(entrySha256, receipt) {
      if (!/^[a-f0-9]{64}$/.test(entrySha256)) return;
      const history = last.all().map(row=>JSON.parse(row.value));
      const report = history.find(r=>r.report?.sha256===entrySha256)?.report;
      if (!report) return;
      const passed = receipt.status==='PASSED';
      const previousPass = history.find(r=>r.browserSha256===entrySha256 && r.status==='succeeded');
      this.save({component:'browser',browserSha256:entrySha256,at:new Date().toISOString(),
        viewport:receipt.viewport,status:passed?'succeeded':'failed',steps:receipt.results?.length});
      if (!passed) return {selectors:report.selectors,options:report.optionExamples,
        rangeValues:report.rangeValues,steps:report.browserSteps,previousPass};
    },
    async datasets() {
      const results=[];
      for (const dir of ['output/result','work']) {
        const base='/workspace/'+dir;
        try {
          if (await realpath(base)!==base) continue;
          let scanned=0, inspected=0;
          for await (const entry of await opendir(base)) {
            if (++scanned>128 || inspected>=6) break;
            if (!entry.isFile() || !/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]{0,126}\.json$/u.test(entry.name)) continue;
            inspected++;
            const item=await inspect(dir+'/'+entry.name,true);
            for (const {rowsKey,...schema} of item?.arrays ?? []) {
              results.push({arguments:{rowsFile:item.path,rowsKey,rowsSha256:item.sha256},...schema});
              if (results.length===2) return results;
            }
          }
        } catch { /* Optional discovery must not invalidate execution. */ }
      }
      return results;
    },
    async status() {
      const receipts = last.all().map(row=>JSON.parse(row.value));
      const files = [];
      let partial = false;
      const directories={};
      for (const dir of ['work','output','output/result','output/chart','output/report']) {
        const base = '/workspace/'+dir;
        try {
          directories[dir]='unavailable';
          if (await realpath(base) !== base) { partial=true; continue; }
          directories[dir]='empty';
          let scanned=0, included=0;
          for await (const entry of await opendir(base)) {
            directories[dir]='nonempty';
            if (++scanned > 256 || included >= 12) { partial=true; break; }
            if (!entry.isFile() || !/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]{0,126}\.(?:py|json|html|md|png|xlsx)$/u.test(entry.name)) continue;
            const item = await inspect(dir+'/'+entry.name,files.filter(f=>f.arrays).length<2);
            if (!item) continue;
            if (item.path.endsWith('.py')) {
              const prior = receipts.find(r=>r.script === item.path);
              item.execution = !prior || !item.sha256 || !prior.sourceSha256 ? 'unknown'
                : prior.sourceSha256 === item.sha256 ? prior.status : 'changed';
            }
            files.push(item);
            included++;
          }
        } catch (err) { if (err.code === 'ENOENT') directories[dir]='missing'; else { directories[dir]='unavailable'; partial=true; } }
      }
      // Match by content even after a rename. Never report stale selectors for a changed file.
      const seen = new Set();
      const dashboards = [];
      for (const receipt of receipts) {
        const report = receipt.report;
        if (!report || seen.has(report.sha256)) continue;
        const paths = files.filter(f=>f.sha256===report.sha256).map(f=>f.path);
        if (!paths.length) continue;
        seen.add(report.sha256);
        const source=report.source;
        const current=source?.rowsFile && files.find(f=>f.path===source.rowsFile);
        const sourceState=!source?.rowsFile ? undefined : !current?.sha256 ? 'unknown'
          : source.rowsSha256===current.sha256 ? 'matched' : 'changed';
        dashboards.push({paths,sha256:report.sha256,chartTypes:report.chartTypes,source,sourceState,
          liveMetrics:report.liveMetrics,bindings:report.bindings,selectors:report.selectors,browserSteps:report.browserSteps,
          optionExamples:report.optionExamples,rangeValues:report.rangeValues});
        if (dashboards.length===3) break;
      }
      const recent = receipts.slice(0,8).map(r=>r.report
        ? {...r,report:{path:r.report.path,sha256:r.report.sha256}} : r);
      return {inputs:await mountedInputs(),directories,files,receipts:recent,dashboards,partial};
    }
  };
}
