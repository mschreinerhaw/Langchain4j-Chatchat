import {createHash} from 'node:crypto';
import {extname} from 'node:path';
import {crc32} from 'node:zlib';
import {codingDeliveryInventory} from './coding-delivery.mjs';
import {snapshotArtifact} from './node-validation.mjs';
import {deliveryRulesFor} from './delivery-manifest.mjs';

export function partialDeliveryPolicy(contract) {
 const rules=deliveryRulesFor(contract)??(contract.openCodeReportRecovery===true||contract.nativeAnalysisText===true
  ?[{directory:'output',type:'REPORT',formats:['md','html'],htmlCompanions:{CHART:['png'],RESULT:contract.nativeAnalysisText===true?['json','txt']:['json']}}]
  :null);
 const signedOutput=rules?.some(rule=>rule.directory==='output'&&Number.isInteger(rule.maxCount));
 return {rules,types:(!signedOutput?contract.codingDeliveryTypes:undefined)??(rules
  ?[...new Set(rules.flatMap(rule=>[rule.type,...Object.keys(rule.htmlCompanions)]))]
  :undefined)};
}

const maxFile = 4 * 1024 * 1024;
const maxTotal = 16 * 1024 * 1024;
const utf8 = new TextDecoder('utf-8', {fatal: true});
const digest = value => createHash('sha256').update(value).digest('hex');

function completePng(data) {
 if (!data.subarray(0, 8).equals(Buffer.from([137,80,78,71,13,10,26,10]))) return false;
 let imageData = false;
 for (let offset = 8; offset + 12 <= data.length;) {
  const length = data.readUInt32BE(offset);
  const end = offset + 8 + length;
  if (end + 4 > data.length) return false;
  const type = data.toString('ascii', offset + 4, offset + 8);
  if (!/^[A-Za-z]{4}$/.test(type) || crc32(data.subarray(offset + 4, end)) !== data.readUInt32BE(end)) return false;
  if (offset === 8 && (type !== 'IHDR' || length !== 13 ||
      !data.readUInt32BE(offset + 8) || !data.readUInt32BE(offset + 12))) return false;
  if (type === 'IDAT' && length) imageData = true;
  if (type === 'IEND') return imageData && length === 0 && end + 4 === data.length;
  offset = end + 4;
 }
 return false;
}

export async function partialDelivery(workspace, types, baseline, inputs, events, executions, rules, {preview=false,staging=false}={}) {
 const written = new Map();
 const sourceHashes = new Map();
 const verifySource = ({path,sha256}) => {
  if (!sourceHashes.has(path)) sourceHashes.set(path, new Set());
  sourceHashes.get(path).add(sha256);
 };
 for (const record of executions) for (const item of record.sourceSnapshots ?? []) verifySource(item);
 for (const event of events) {
  const {toolName,toolCallId,input} = event.payload ?? {};
  if (event.eventType === 'tool.started' && toolName === 'write' && typeof input?.path === 'string' && typeof input.content === 'string') {
   // OpenCode reports absolute paths under the Worker mount. Keep only the mount-relative name.
   const path = input.path.startsWith('/workspace/') ? input.path.slice('/workspace/'.length) : input.path;
   written.set(toolCallId, {path, sha256:digest(input.content)});
  }
  if (event.eventType === 'tool.completed' && toolName === 'write') {
   const file = written.get(toolCallId);
   if (!file) continue;
   verifySource(file);
   written.delete(toolCallId);
  }
 }
 const original = new Map(baseline.map(file => [file.path,file.sha256]));
 const inputHashes = new Set(inputs);
 let total = 0;
 const files = [];
 const fileLimit = preview ? 256 * 1024 : maxFile;
 const totalLimit = preview ? 1024 * 1024 : maxTotal;
 const options = {skipInvalid:true, maxFileBytes:preview ? fileLimit : undefined};
 options.outputByExtension = rules?.some(rule=>rule.directory==='output') ?? false;
 options.outputRule = rules?.find(rule=>rule.directory==='output'&&Number.isInteger(rule.maxCount));
 if (preview) options.previewPath = (path, directoryAllowed) => path === 'output' && directoryAllowed
  || options.outputByExtension && path.startsWith('output/')
    && (directoryAllowed || /\.(?:md|html|png|json)$/i.test(path))
  || /^(?:output\/(?:report|chart))(?:\/|$)/.test(path)
    && (directoryAllowed || /\.(?:md|html|png)$/i.test(path))
  || staging && types.includes('RESULT') && /^output\/result(?:\/|$)/.test(path)
    && (directoryAllowed || /\.json$/i.test(path))
  || staging && types.includes('SOURCE') && /^src(?:\/|$)/.test(path)
    && (directoryAllowed || /\.py$/i.test(path));
 for (const file of await codingDeliveryInventory(workspace, types, options)) {
  if (!file.size || file.size > fileLimit || total + file.size > totalLimit || files.length >= (preview ? 12 : 32) ||
      original.get(file.path) === file.sha256 || inputHashes.has(file.sha256)) continue;
  const ext = extname(file.path).toLowerCase();
  if (ext === '.txt') {
   if (preview || !rules || !file.path.startsWith('output/') || file.type !== 'RESULT') continue;
  } else if (!['.py','.json','.png','.md','.html'].includes(ext)) continue;
  if (rules && !rules.some(rule=>file.path.startsWith(rule.directory+'/') &&
      (rule.type===file.type && rule.formats.includes(ext.slice(1)) ||
       rule.htmlCompanions[file.type]?.includes(ext.slice(1))))) continue;
  if (['.md','.html'].includes(ext) && (file.type!=='REPORT'||!file.path.startsWith('output/'))) continue;
  let artifact,bytes;
  try { ({artifact,bytes} = await snapshotArtifact(workspace,file.path,fileLimit,true,preview)); }
  catch (error) {
   if (preview && ['ENOENT','ENOTDIR','ELOOP','INVALID_ARTIFACT_FILE'].includes(error.code)) continue;
   throw error;
  }
  if (artifact.sha256 !== file.sha256 || artifact.size !== file.size) {
   if (preview) continue;
   throw Error('Stopped artifact changed');
  }
  if (ext === '.py' && !sourceHashes.get(file.path)?.has(file.sha256)) continue;
  if (ext === '.json') {
   try {
    const parsed = JSON.parse(utf8.decode(bytes));
    if (!parsed || typeof parsed !== 'object') continue;
   } catch { continue; }
  }
  if (ext === '.png' && (!completePng(bytes) || preview && bytes.readUInt32BE(16) * bytes.readUInt32BE(20) > 16_000_000)) continue;
  if (file.type==='REPORT' || ext === '.txt') {
   try { if (!utf8.decode(bytes).trim() || ext === '.txt' && bytes.includes(0)) continue; }
   catch { continue; }
  }
  total += file.size;
  files.push(preview ? {...file, content:bytes.toString('base64')} : file);
 }
 return files;
}
