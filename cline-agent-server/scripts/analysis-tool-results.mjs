import {createHash} from 'node:crypto';
import {lstat, mkdir, open, readdir, realpath} from 'node:fs/promises';
import {constants, readFileSync} from 'node:fs';
import {basename, extname, isAbsolute, join, relative, resolve, sep} from 'node:path';

const EVIDENCE = '.runtime-tool-results';
const INLINE_RESULT_BYTES = 4096;
const MAX_ARCHIVE_BYTES = 32 * 1024 * 1024;
const MAX_ARCHIVE_FILES = 512;
const METADATA_PATH = /^input\/data\/[0-9]+\/data-supply-manifest\.json$/;
const READ_TOOLS = new Set(['read_file','read_files']);
const NATIVE_CODE_TOOLS = new Set(['editor','apply_patch','skills']);
const COMMAND_TOOLS = new Set(['run_commands','execute_command','python_execute','execute_python']);
const SAFE_SHELL_METADATA = new Set(['pwd','true','false',':']);
const MAX_AUTHORED_BYTES = 128_000;
const MAX_OBSERVATION_BYTES = 4 * 1024 * 1024;
const PYTHON_ERRORS = new Set([
 'AssertionError','AttributeError','FileNotFoundError','ImportError','IndexError','IsADirectoryError','KeyError',
 'ModuleNotFoundError','NameError','OSError','OverflowError','PermissionError','RuntimeError',
 'SyntaxError','TypeError','UnboundLocalError','ValueError','ZeroDivisionError','KeyboardInterrupt',
]);
// The pinned native read_files renderer shows this exact prefix for long lines.
const NATIVE_READ_LINE_CHARS = 2000;
const VERSION_OUTPUTS = new Map([
 ['python --version', /^Python \d{1,3}\.\d{1,3}\.\d{1,3}$/],
 ['python3 --version', /^Python \d{1,3}\.\d{1,3}\.\d{1,3}$/],
 ['node --version', /^v\d{1,3}\.\d{1,3}\.\d{1,3}$/],
 ['quarto --version', /^\d{1,3}\.\d{1,3}\.\d{1,3}$/],
 ['git --version', /^git version \d{1,3}\.\d{1,3}\.\d{1,3}$/],
]);
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const isWithin = (root, path) => {
 const rel = relative(root,path);
 return rel === '' || (rel !== '..' && !rel.startsWith('..'+sep) && !isAbsolute(rel));
};

function readPaths(input) {
 if (typeof input === 'string') return [input];
 if (Array.isArray(input)) return input.flatMap(readPaths);
 if (input && typeof input === 'object') {
  for (const key of ['files','file_paths','paths','path','file_path','filePath']) {
   if (Object.hasOwn(input,key)) return readPaths(input[key]);
  }
 }
 return [];
}

async function diagnostics(output, root, permits) {
 const results = Array.isArray(output) ? output : [output];
 return Promise.all(results.slice(0,8).map(async result => {
  const text = [result?.stderr,result?.error,result?.result].filter(value=>typeof value==='string').join('\n');
  const locations = [...text.matchAll(/File "([^"\r\n]{1,256})", line (\d{1,9})/g)];
  const location = locations.at(-1);
  const category = [...text.matchAll(/^([A-Za-z][A-Za-z0-9_]{0,63}(?:Error|Exception)|KeyboardInterrupt):/gm)].at(-1);
  const exit = [result?.stderr,result?.error,result?.result].filter(value=>typeof value==='string')
   .map(value=>value.match(/^Command exited with code (-?\d{1,4})$/m)).find(Boolean);
  const exitCode=Number.isInteger(result?.exitCode)&&Math.abs(result.exitCode)<=9999?result.exitCode
   :exit?Number(exit[1]):undefined;
  const missingModule = text.match(/^ModuleNotFoundError: No module named ['"]([A-Za-z_][A-Za-z0-9_.]{0,127})['"]/m);
  const sourceFrames=[];
  for (const frame of locations.slice(-12).reverse()) {
   const path=resolve(root,frame[1]), line=Number(frame[2]);
   if (!isWithin(root,path) || extname(path)!=='.py') continue;
   const source=await permits(path).catch(()=>null);
   if (!source?.lines || line<1 || line>source.lines.length) continue;
   sourceFrames.unshift({path:relative(root,path).split(sep).join('/'),line,
    excerpt:source.lines[line-1].slice(0,240)});
   if (sourceFrames.length===3) break;
  }
  const identifier=text.match(/^(?:NameError: name|UnboundLocalError: cannot access local variable) ['"]([A-Za-z_][A-Za-z0-9_]{0,63})['"]/m)?.[1];
  const unittest=text.match(/^Ran (\d{1,4}) tests? in \d{1,6}(?:\.\d{1,6})?s\s*\n\s*(OK|FAILED)\b/m);
  return {
   ...(typeof result?.success === 'boolean'?{success:result.success}:{}),
   ...(exitCode===undefined?{}:{exitCode}),
   ...(category&&PYTHON_ERRORS.has(category[1])?{errorType:category[1]}:{}),
   ...(missingModule&&sourceFrames.some(frame=>frame.excerpt.includes(missingModule[1]))?{module:missingModule[1]}:{}),
   ...(location&&sourceFrames.some(frame=>resolve(root,frame.path)===resolve(root,location[1])&&frame.line===Number(location[2]))
    ?{file:basename(location[1]).slice(0,128),line:Number(location[2])}:{}),
   ...(sourceFrames.length?{sourceFrames}:{}),
   ...(identifier&&sourceFrames.some(frame=>frame.excerpt.split(/\W+/).includes(identifier))?{identifier}:{}),
   ...(unittest?{tests:{framework:'unittest',count:Number(unittest[1]),status:unittest[2]}}:{}),
  };
 }));
}

const STARTER_COMMANDS = [
 'python -I -B -m analysis_sdk --explore',
 'python -I -B work/analysis/analysis.py analyze',
];
const ANALYSIS_READ_GUIDANCE = 'ANALYSIS_MODEL_OBSERVATION_RESTRICTED: This read has no model disclosure grant. '
 + 'Use the signed catalog, approved projection, or permitted execution diagnostics. Keep raw rows inside task programs. '
 + 'Changing tools or copying data does not change the disclosure policy. If the observation is essential, report the permission block.';

const DELIVERY_CHECK_CODES = new Set([
 'REPORT_COUNT_INVALID','RESULT_COUNT_INVALID','UNSAFE_ARTIFACT_PATH','ARTIFACT_SIZE_INVALID',
 'DELIVERY_RULES_UNAVAILABLE','ARTIFACT_REQUIRED','SELECTED_ARTIFACT_MISSING','INVALID_ARTIFACT_FILE',
 'DELIVERY_VALIDATOR_UNAVAILABLE','DELIVERY_MANIFEST_WRITE_FAILED','DELIVERY_SELECTION_INVALID','EXTRA_REPORT_FILES','EXTRA_RESULT_FILES','REPORT_CONTENT_INVALID','REPORT_REFERENCE_INVALID',
 'REPORT_DEPENDENCY_EXTERNAL','REPORT_ATTACHMENT_MISSING','JAVASCRIPT_CHECK_UNAVAILABLE',
 'JAVASCRIPT_SYNTAX_INVALID','RESULT_SCHEMA_UNAVAILABLE','RESULT_SCHEMA_INVALID','INVALID_JSON',
 'RESULT_REFERENCE_MARKUP_INVALID','RESULT_REFERENCE_UNAVAILABLE','RESULT_REFERENCE_UNKNOWN',
 'RESULT_REFERENCE_MISSING_AS_VALUE','RESULT_REFERENCE_MISMATCH','RESULT_REFERENCE_STATUS_CONFLICT',
 'BROWSER_RECEIPT_MISMATCH','BROWSER_CHECK_UNAVAILABLE','BROWSER_RUNTIME_ERROR','REPORT_HORIZONTAL_OVERFLOW',
]);

function deliveryCheckPath(input) {
 const commands=input?.commands;
 if (!Array.isArray(commands)||commands.length!==1) return undefined;
 const [command]=commands;
 const invocation=typeof command==='string'?command
  :typeof command?.command==='string'&&Array.isArray(command.args)?[command.command,...command.args].join(' ')
  :command?.command;
 const entry=(invocation??'').replace(/^cd \/workspace && /,'');
 const checker=/^python3? -I -B ((?:\/workspace\/)?\.agents\/skills\/(?:[a-zA-Z0-9_-]+|\*)\/scripts\/check-delivery\.py)$/.exec(entry);
 if(checker)return checker[1];
 return /^python3? -I -B ((?:\/workspace\/)?\.agents\/skills\/(?:[a-zA-Z0-9_-]+|\*)\/scripts\/prepare-delivery\.py)(?: +output\/[a-zA-Z0-9_/.-]+){1,1000}$/.exec(entry)?.[1];
}

function deliveryCheckReceipt(output,preparation) {
 const process=Array.isArray(output)&&output.length===1?output[0]:null;
 const text=process?.stdout??process?.result;
 if (typeof text!=='string'||text.length>4096) return undefined;
 try {
  const line=text.trimEnd().split('\n').at(-1);
  const receipt=JSON.parse(line);
  const {status,codes,browser,artifactCount}=receipt;
  if (!['PASSED','FAILED'].includes(status)||!Array.isArray(codes)||codes.length>DELIVERY_CHECK_CODES.size
      ||codes.some(code=>!DELIVERY_CHECK_CODES.has(code))||(status==='PASSED')!==(codes.length===0)) return undefined;
  if(preparation){
   if(!Number.isSafeInteger(artifactCount)||artifactCount<0||artifactCount>1000
      ||(status==='PASSED')!==(artifactCount>0))return undefined;
   const issues=(Array.isArray(receipt.issues)?receipt.issues:[]).slice(0,8).filter(issue=>
    ['RESULT_SCHEMA_INVALID','INVALID_JSON'].includes(issue?.code)&&codes.includes(issue.code)
    &&typeof issue.path==='string'&&issue.path.length<=200&&/^output\/[a-zA-Z0-9_/.-]+\.json$/.test(issue.path)
    &&!issue.path.split('/').includes('..')&&typeof issue.message==='string'
    &&/^(?:Invalid evidence-bound result at (?:document|metrics\[[0-9]{1,5}\](?:\.[a-zA-Z]{1,32})?)|Result differs from the declared structure|Result is not strict JSON)$/.test(issue.message)
   ).map(({code,path,message})=>({code,path,message}));
   return {status,codes,artifactCount,...(issues.length?{issues}: {})};
  }
  return ['NOT_RUN','CHECKED'].includes(browser)?{status,codes,browser}:undefined;
 } catch { return undefined; }
}

function safeVersionOutput(input, result) {
 const [command] = Array.isArray(input?.commands) ? input.commands : [];
 if (input?.commands?.length!==1 || result.isError || !Array.isArray(result.output) || result.output.length!==1) return undefined;
 const invocation = typeof command==='string' ? command
  : Array.isArray(command?.args) && command.args.length===1 && command.args[0]==='--version'
   ? command.command+' --version' : command?.args===undefined?command?.command:undefined;
 const [process] = result.output;
 const pattern = VERSION_OUTPUTS.get(invocation);
 if (!pattern || process?.success!==true) return undefined;
 for (const [key,channel] of [['stdout','stdout'],['stderr','stderr'],['result','combined']]) {
  const value=process[key];
  if (typeof value==='string' && value.length<=80 && pattern.test(value.trim()))
   return {[channel]:value.trim()};
 }
}

function starterCommand(input) {
 const commands = input?.commands;
 if (!Array.isArray(commands) || commands.length !== 1) return undefined;
 const [command] = commands;
 const shellCommand = typeof command === 'string' ? command
  : typeof command?.command === 'string' && command.args === undefined ? command.command : undefined;
 if (shellCommand !== undefined) {
  const shell = shellCommand.trim().replace(/^cd \/workspace\s*&&\s*/, '')
   .replace(/\s+\|\s+tail\s+-\d{1,3}$/, '').replace(/\s+2>&1$/, '')
   .replace(/^python3? -I -B (?:\/workspace\/)?/, 'python -I -B ');
  return STARTER_COMMANDS.find(entry=>entry===shell);
 }
 if (!['python','python3'].includes(command?.command) || !Array.isArray(command.args)) return undefined;
 return STARTER_COMMANDS.find(entry=>{
  const args=entry.split(' ').slice(1);
  return command.args.length===args.length && args.every((arg,index)=>arg===command.args[index]);
 });
}

function analysisPreview(input, result) {
 const command=starterCommand(input);
 if (!command) return undefined;
 const exploration=command===STARTER_COMMANDS[0];
 const [child] = Array.isArray(result.output) ? result.output : [];
 if (typeof child?.result !== 'string') return undefined;
 const lines = child.result.trimEnd().split('\n');
 const failed = result.isError || child.success !== true;
 const receipt = failed ? lines.slice(-5).findLast(line=>line.startsWith('{"status": "INVALID_METRICS",')) : lines.at(-1);
 if (!receipt) return undefined;
 if (receipt.length > 1024) return undefined;
 try {
  const data = JSON.parse(receipt);
  if (failed) {
   if (exploration || data?.status!=='INVALID_METRICS' ||
       !/^(?:METRICS_LIST|METRIC_(?:OBJECT|SOURCE|LABELS|NUMBER|ZERO_STATUS|FAILED_SOURCE|STATUS|NULL))$/.test(data.code) ||
       !(data.metricIndex===null||Number.isSafeInteger(data.metricIndex)&&data.metricIndex>=0)) return undefined;
   return {status:data.status,code:data.code,metricIndex:data.metricIndex,
    repair:'Check the zero-based metrics entry. Values for MEASURED must be finite numbers. Use null for unavailable states. Put version strings in reportMarkdown.'};
  }
  if (exploration && (data?.tool!=='analysis.explore'||data.schemaVersion!=='analysis-tool-receipt.v1'))
   return undefined;
  const keys = exploration?['rows','fieldsCount','durationMs']:['loadedDatasets','analysisMs','metricsCount','chartsCount'];
  if (data?.status !== 'SUCCEEDED' || !keys.every(key=>Number.isSafeInteger(data[key])&&data[key]>=0)) return undefined;
  const preview=Object.fromEntries(keys.map(key=>[key,data[key]]));
  if (!exploration && typeof data.reportReady==='boolean') preview.reportReady=data.reportReady;
  return preview;
 } catch {
  return undefined;
 }
}

function approvedProjection(bytes, grant) {
 try {
  const document=JSON.parse(bytes.toString('utf8'));
  return document?.schemaVersion==='analysis.observation-projection.v1'
   && Object.keys(document).sort().join(',')==='fields,schemaVersion'
   && document.fields && typeof document.fields==='object' && !Array.isArray(document.fields)
   && Object.entries(document.fields).every(([field, uses])=>grant.fields.includes(field)
    && uses && typeof uses==='object' && !Array.isArray(uses)
    && Object.keys(uses).every(purpose=>grant.purposes.includes(purpose)));
 } catch {return false;}
}

export function createAnalysisToolHooks(workspace, metadataPath, prior = {}, disclosedSkillsPath, computePatchChanges, observationConfig) {
 if (!METADATA_PATH.test(metadataPath)) throw new Error('Invalid analysis metadata path');
 const root = resolve(workspace), metadata = join(root,metadataPath);
 const scratch = join(root,'work');
 const evidence = join(root,EVIDENCE);
 const observation=observationConfig?JSON.parse(observationConfig):null;
 const assets=new Map((observation?.assets??[]).map(asset=>[join(root,asset.path),asset]));
 const authoredFiles = new Map();
 const pendingEdits = new Map();
 const pendingPatches = new Map();
 const skillsRoot = join(root,'.agents','skills');
 const disclosedSkills = new Map();
 if (disclosedSkillsPath) {
  for (const entry of JSON.parse(readFileSync(disclosedSkillsPath,'utf8'))) {
   const file = resolve(root,entry.path);
   if (file!==skillsRoot && isWithin(skillsRoot,file) && /^[a-f0-9]{64}$/.test(entry.sha256)
       && Number.isSafeInteger(entry.size) && entry.size>=0 && entry.size<=4*1024*1024) {
    disclosedSkills.set(file,entry);
   }
  }
 }
 const protectedDirectories = ['input','downloads','.git','.agents','.runtime','logs','evidence',EVIDENCE].map(name=>join(root,name));
 const protectedFile = path=>path===join(root,'delivery_manifest.json')
  || protectedDirectories.some(dir=>isWithin(dir,path));
 let archiveQueue = Promise.resolve();

 async function permits(path) {
  const requested = resolve(root,path);
  if (!isWithin(root,requested)) return false;
  let actual;
  try { actual = await realpath(requested); }
  catch (error) { if (error.code==='ENOENT') return false; throw error; }
  if (!isWithin(root,actual) || requested!==actual) return false;
  if (requested === metadata && actual === metadata && !observation) return true;
  if (requested === join(root,'input','manifest.json') && requested === actual) return true;
  const grant=assets.get(actual);
  if (grant && Date.parse(observation.expiresAt)>Date.now()) {
   const manifest=JSON.parse(readFileSync(join(root,'input','manifest.json'),'utf8'));
   const input=manifest.inputSnapshotVersion===observation.inputSnapshotVersion
    && manifest.files?.find(entry=>entry.path===grant.path&&entry.sha256===grant.sha256
     && entry.objectVersion===grant.objectVersion);
   if (!input || !Number.isSafeInteger(input.size) || input.size<0 || input.size>MAX_OBSERVATION_BYTES) return false;
   // Verify content and policy independently of the file name and Core's response.
   const file=await open(actual,constants.O_RDONLY|(constants.O_NOFOLLOW??0));
   try {
    const stat=await file.stat();
    if(!stat.isFile()||stat.size!==input.size)return false;
    const body=await file.readFile();
    if(digest(body)!==grant.sha256||observation.mode==='PROJECTED'&&!approvedProjection(body,grant))return false;
    const text=new TextDecoder('utf-8',{fatal:true}).decode(body);
    return {text,lines:text.split(/\r?\n/)};
   } finally {await file.close();}
  }
  const known = disclosedSkills.get(actual) ?? (protectedFile(actual) ? undefined : authoredFiles.get(actual));
  if (!known) return false;
  const stat = await lstat(actual);
  if (!stat.isFile() || stat.size!==known.size) return false;
  const file = await open(actual,constants.O_RDONLY|(constants.O_NOFOLLOW??0));
  try {
   const content = await file.readFile();
   if (digest(content) !== known.sha256) return false;
   const text=content.toString('utf8');
   return {text,lines:text.split(/\r?\n/)};
  }
  finally { await file.close(); }
 }

 async function matchesEdit(path, edit) {
  try {
   const stat=await lstat(path);
   if (!stat.isFile() || stat.size!==edit.body.length || await realpath(path)!==path) return false;
   const file=await open(path,constants.O_RDONLY|(constants.O_NOFOLLOW??0));
   try { return edit.body.equals(await file.readFile()); }
   finally { await file.close(); }
  } catch (error) {
   if (error.code==='ENOENT' || error.code==='ELOOP') return false;
   throw error;
  }
 }

 function rememberEdit(path, body) {
  authoredFiles.set(path,{size:body.length,sha256:digest(body)});
 }

 async function previewAuthoredPatch(callId, input) {
  if (!computePatchChanges || typeof callId!=='string' || typeof input?.input!=='string'
      || Buffer.byteLength(input.input)>MAX_AUTHORED_BYTES) return;
  const preview=await computePatchChanges(input.input,root).catch(()=>null);
  const edits=[];
  for (const [file,change] of Object.entries(preview?.changes??{})) {
   if (!['add','update'].includes(change.type) || typeof change.newContent!=='string') continue;
   const source=resolve(root,file), target=resolve(root,change.movePath??file);
   const body=Buffer.from(change.newContent);
   if (!isWithin(root,source)||!isWithin(root,target)||protectedFile(source)||protectedFile(target)
       ||body.length>MAX_AUTHORED_BYTES) continue;
   if (change.type==='update') {
    if (!authoredFiles.has(source)) continue;
    const before=await permits(source);
    if (!before || before.text!==change.oldContent) continue;
   }
   edits.push({target,body});
  }
  if (edits.length) pendingPatches.set(callId,edits);
 }

 async function rememberLiteralShellWrites(input) {
  for (const entry of (Array.isArray(input?.commands)?input.commands:[]).slice(0,8)) {
   const command=typeof entry==='string'?entry:entry?.command;
   if (typeof command!=='string'||command.length>MAX_AUTHORED_BYTES) continue;
   // A quoted heredoc has literal bytes. Computed output and copies cannot establish authorship.
   const match=/^(?:cd \/workspace\s*&&\s*)?cat\s*>\s*((?:\/workspace\/)?work\/[\w./-]+)\s*<<(['"])([A-Za-z_][A-Za-z0-9_]*)\2 *\n([\s\S]*?)^\3(?=\n|$)/m.exec(command);
   if (!match||match.index!==0) continue;
   const path=resolve(root,match[1]);
   if (!isWithin(scratch,path)||protectedFile(path)||!['.py','.md','.json'].includes(extname(path))) continue;
   const body=Buffer.from(match[4]);
   if (await matchesEdit(path,{body})) rememberEdit(path,body);
  }
 }

 async function approvedPaths(paths) {
  const verdicts=await Promise.all(paths.map(permits));
  return paths.filter((_,index)=>verdicts[index]);
 }

 async function verifiedDeliveryChecker(invocation) {
  if (!invocation) return false;
  if (!invocation.includes('*')) return disclosedSkills.has(resolve(root,invocation))&&Boolean(await permits(invocation));
  const paths=[];
  for (const folder of await readdir(skillsRoot)) {
   if (folder.startsWith('.')) continue;
   const candidate=join(skillsRoot,folder,'scripts',basename(invocation));
   const stat=await lstat(candidate).catch(error=>{
    if (['ENOENT','ENOTDIR'].includes(error.code)) return undefined;
    throw error;
   });
   if (stat) paths.push(candidate);
  }
  return paths.length===1&&disclosedSkills.has(paths[0])&&Boolean(await permits(paths[0]));
 }

 function archive(bytes, sha256) {
  if(bytes.length>MAX_ARCHIVE_BYTES) return Promise.resolve(null);
  const run = archiveQueue.then(async()=>{
   try { await mkdir(evidence,{mode:0o700}); }
   catch(error) { if(error.code!=='EEXIST') throw error; }
   const stat = await lstat(evidence);
   if (!stat.isDirectory() || stat.isSymbolicLink() || await realpath(evidence)!==evidence)
    throw new Error('Invalid tool evidence directory');
   const path = join(evidence,sha256+'.json');
   const entries=await readdir(evidence,{withFileTypes:true});
   if(entries.length>MAX_ARCHIVE_FILES) return null;
   if(!entries.some(entry=>entry.name===basename(path))){
    if(entries.length>=MAX_ARCHIVE_FILES) return null;
    let total=bytes.length;
    for(const entry of entries){
     if(!entry.isFile()||!/^([a-f0-9]{64})\.json$/.test(entry.name))throw new Error('Invalid tool evidence entry');
     total+=(await lstat(join(evidence,entry.name))).size;
     if(total>MAX_ARCHIVE_BYTES)return null;
    }
   }
   try {
    const file = await open(path,constants.O_WRONLY|constants.O_CREAT|constants.O_EXCL|(constants.O_NOFOLLOW??0),0o600);
    try { await file.writeFile(bytes); } finally { await file.close(); }
   } catch (error) {
    if(error.code!=='EEXIST') throw error;
    const file = await open(path,constants.O_RDONLY|(constants.O_NOFOLLOW??0));
    try {
     const info=await file.stat();
     if(!info.isFile()||info.size!==bytes.length||!bytes.equals(await file.readFile())) throw new Error('Tool evidence differs');
    } finally { await file.close(); }
   }
   return relative(root,path).split(sep).join('/');
  });
  archiveQueue=run.then(()=>{},()=>{});
  return run;
 }

 return {
  ...prior,
  async beforeTool(context) {
   try {
    const previous = await prior.beforeTool?.(context);
    if (previous?.skip || previous?.stop) return previous;
    let input=previous?.input??context.input;
    if (context.toolCall.toolName==='apply_patch') {
     await previewAuthoredPatch(context.toolCall.toolCallId,input).catch(()=>{});
     return previous;
    }
    if (context.toolCall.toolName==='editor' && typeof input?.path==='string' && typeof input.new_text==='string') {
     const path=resolve(root,input.path);
     if (!isWithin(root,path)||protectedFile(path)) return previous;
     const pending=pendingEdits.get(path);
     if (pending && await matchesEdit(path,pending)) {
      pendingEdits.delete(path);
      rememberEdit(path,pending.body);
     }
     const known=authoredFiles.get(path);
     const before=known?await permits(path):null;
     if (input.insert_line!=null) {
      if (!before || !Number.isInteger(input.insert_line)) return previous;
      const lines=before.text.split(/\r\n|\n/);
      if (input.insert_line<1 || input.insert_line>lines.length+1) return previous;
      // Match the pinned Core's one-based boundaries and line ending normalization.
      const offset=input.insert_line-1;
      const inserted=lines.slice(0,offset).concat(input.new_text.split(/\r\n|\n/),lines.slice(offset));
      const body=Buffer.from(inserted.join(before.text.includes('\r\n')?'\r\n':'\n'));
      if (body.length<=MAX_AUTHORED_BYTES) pendingEdits.set(path,{input,body});
      return previous;
     }
     const request=input;
     if (typeof input.old_text==='string' && input.old_text) {
      // Only reconstruct changes to previously authored and digest-verified files.
      if (!before) {
       if (isWithin(scratch,path) && ['.txt','.log'].includes(extname(path).toLowerCase()))
        return {...previous,skip:true,reason:'ANALYSIS_EDIT_SCRATCH_EVIDENCE: Use SDK profiles or inspect this diagnostic file locally. Write a separate task-owned source file for new analysis.'};
       return previous;
      }
      let offset=before.text.indexOf(input.old_text);
      if (offset<0 && before.text.includes('\r\n') && !before.text.replaceAll('\r\n','').includes('\n')) {
       const oldText=input.old_text.replace(/\r?\n/g,'\r\n');
       offset=before.text.indexOf(oldText);
       if (offset>=0) input={...input,old_text:oldText,new_text:input.new_text.replace(/\r?\n/g,'\r\n')};
      }
      if(offset<0||before.text.indexOf(input.old_text,offset+1)>=0) return previous;
      const expected=before.text.slice(0,offset)+input.new_text+before.text.slice(offset+input.old_text.length);
      const body=Buffer.from(expected);
      if(body.length<=MAX_AUTHORED_BYTES)pendingEdits.set(path,{input,body});
      if (input!==request) return {...previous,input};
     }
     return previous;
    }
    if (!READ_TOOLS.has(context.toolCall.toolName)) return previous;
    const paths=readPaths(input);
    const approved=await approvedPaths(paths);
    if (approved.length && approved.length===paths.length) return previous;
    if (approved.length && context.toolCall.toolName==='read_files' && Array.isArray(input?.files)) {
     const allowed=new Set(approved);
     const files=input.files.filter(file=>{
      const requested=readPaths(file);
      return requested.length===1 && allowed.has(requested[0]);
     });
     if (files.length) return {...previous,input:{...input,files}};
    }
    return {...previous,skip:true,reason:ANALYSIS_READ_GUIDANCE};
   } catch {
    return {skip:true,reason:'ANALYSIS_TOOL_POLICY_CHECK_FAILED: inspect the workspace or retry with a verified source path.'};
   }
  },
  async afterTool(context) {
   const name=context.toolCall.toolName;
   const command=COMMAND_TOOLS.has(name), search=name==='search_codebase';
   let previous, result=context.result, bytes, policyError=null;
   try {
    previous=await prior.afterTool?.(context);
    result=previous?.result??context.result;
    if (name==='apply_patch') {
     const callId=context.toolCall.toolCallId, edits=pendingPatches.get(callId);
     pendingPatches.delete(callId);
     if (!result.isError) {
      for (const edit of edits??[]) {
       if (await matchesEdit(edit.target,edit)) rememberEdit(edit.target,edit.body);
      }
     }
     return previous;
    }
    if (name==='run_commands') await rememberLiteralShellWrites(context.input);
    if (name === 'editor' && typeof context.input?.path === 'string' && typeof context.input.new_text === 'string') {
     const path = resolve(root,context.input.path);
     const edit=pendingEdits.get(path);
     pendingEdits.delete(path);
     if (isWithin(root,path) && !protectedFile(path)) {
      const {insert_line,old_text,new_text}=context.input;
      const matchesInput=edit?.input.insert_line===insert_line&&edit?.input.old_text===old_text
       &&edit?.input.new_text===new_text;
      const body=insert_line!=null||old_text?matchesInput?edit.body:null:Buffer.from(new_text);
      if(body&&body.length<=MAX_AUTHORED_BYTES&&(!result.isError||edit)&&await matchesEdit(path,{body})) {
       rememberEdit(path,body);
       if(result.isError && edit) pendingEdits.set(path,edit);
      }
     }
    }
    if (NATIVE_CODE_TOOLS.has(name)) return previous;
    if (READ_TOOLS.has(name)) {
     const paths=readPaths(context.input);
     const verdicts = await Promise.all(paths.map(permits));
     const approved = new Map(paths.map((path,index)=>[resolve(root,path),verdicts[index]]));
     const output = result.output;
     const safe = approved.size && Array.isArray(output) && output.length && output.every(item=>{
      if (typeof item?.query !== 'string') return false;
      const range = /^(.*):\d*-\d*$/.exec(item.query);
      const verdict = approved.get(resolve(root,item.query))
        || (range && approved.get(resolve(root,range[1])));
      if (!verdict) return false;
      const known = verdict.lines;
      if (!known) return true;
      if (typeof item.result!=='string' || item.error) return false;
      return item.result.split('\n').every(line=>{
       const numbered = /^\s*(\d+) \| (.*)$/.exec(line);
       if(!numbered)return false;
       const source=known[Number(numbered[1])-1];
       return source===numbered[2] || typeof source==='string' && source.length>NATIVE_READ_LINE_CHARS
        && numbered[2]===source.slice(0,NATIVE_READ_LINE_CHARS)+' [line truncated]';
      });
     });
     if (safe) return previous;
     policyError='ANALYSIS_TOOL_READ_NOT_ADMITTED';
    }
    const visible=Buffer.from(JSON.stringify(result.output??null));
    bytes=result===context.result?visible:Buffer.from(JSON.stringify(context.result.output??null));
    const commands=context.input?.commands;
    if (name === 'run_commands' && Array.isArray(commands) && commands.length
        && commands.every(value=>SAFE_SHELL_METADATA.has(value))) return previous;
    if (!policyError && !command && !search && Math.max(bytes.length,visible.length)<=INLINE_RESULT_BYTES) return previous;
   } catch {
    policyError='ANALYSIS_TOOL_POLICY_FAILED';
    try { bytes=Buffer.from(JSON.stringify(context.result.output??null)); }
    catch { return {result:{isError:true,output:{schemaVersion:'runtime.analysis.tool-receipt.v1',
     outcome:'ERROR',modelView:'REFERENCE_ONLY',omitted:true,code:'ANALYSIS_TOOL_RESULT_NOT_SERIALIZABLE',
     evidence:{status:'UNAVAILABLE'},guidance:'Use the original input and Runtime execution evidence to recover.'}}}; }
   }
   const sha256=createHash('sha256').update(bytes).digest('hex');
   let status;
   try { status=await archive(bytes,sha256)?'AVAILABLE':'RESOURCE_LIMIT'; }
   catch { status='WRITE_FAILED'; }
   const code=policyError??(status!=='AVAILABLE'?'ANALYSIS_TOOL_EVIDENCE_'+status:null);
   let preview=!code&&name==='run_commands'&&!observation?analysisPreview(context.input,context.result):undefined;
   if (!code&&name==='run_commands'&&!preview) {
    const invocation=deliveryCheckPath(context.input);
    if (await verifiedDeliveryChecker(invocation).catch(()=>false))
     preview=deliveryCheckReceipt(context.result.output,invocation.endsWith('/prepare-delivery.py'));
   }
   const streams=!policyError&&name==='run_commands'?safeVersionOutput(context.input,context.result):undefined;
   const commandDiagnostics=command?await diagnostics(context.result.output,root,permits):undefined;
   const shellStatus=name==='run_commands'&&Array.isArray(context.input?.commands)&&
    context.input.commands.some(value=>typeof value==='string'&&/[;&|\n`]|\$\(/.test(value))
    ? {scope:'OUTER_SHELL',internalCommandStatus:'UNOBSERVED'} : undefined;
   const commandFailed=commandDiagnostics?.some(entry=>entry.success===false||(entry.exitCode??0)!==0);
   return {...previous,result:{...result,...(code?{isError:true}:{}),output:{
    schemaVersion:'runtime.analysis.tool-receipt.v1', tool:name,
    outcome:code||result.isError||commandFailed?'ERROR':'RETURNED', modelView:command?'BOUNDED_DIAGNOSTICS':'REDACTED', omitted:true,
    ...(code?{code}:{}),
    evidence:{status,sha256,bytes:bytes.length,scope:'NATIVE_TOOL_RESULT',
     originalSourceCompleteness:'NOT_ASSERTED'},
    ...(commandDiagnostics?{diagnostics:commandDiagnostics}:{}),
    ...(shellStatus?{shellStatus}:{}),
    ...(streams?{streams}:{}),
    ...(preview?{preview}:{}),
    guidance:preview?.reportReady
     ?'The analysis ran and report content exists.'
     :policyError==='ANALYSIS_TOOL_READ_NOT_ADMITTED'
      ?ANALYSIS_READ_GUIDANCE
      :shellStatus
       ?'The status applies to the outer shell. Run the target command directly to observe its exit code.'
      :'Only permitted diagnostics and output are shown. The full result is retained separately for audit.',
   }}};
  },
 };
}
