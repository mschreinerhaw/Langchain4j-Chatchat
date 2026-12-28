import {createHash, randomUUID} from 'node:crypto';
import {constants} from 'node:fs';
import {chown, mkdir, open, opendir, rename, rm, writeFile} from 'node:fs/promises';
import {dirname, join} from 'node:path';
import {snapshotArtifact} from './node-validation.mjs';

const sourceRoot = 'work/studio';
const sourceBudget = 480 * 1024;
const originalBudget = 2 * 1024 * 1024;
const utf8 = new TextDecoder('utf-8', {fatal:true, ignoreBOM:true});
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');

function sourcePath(path, extension) {
  if (typeof path !== 'string' || path.length > 240 || !path.endsWith(extension)) return false;
  return path.split('/').every(part => /^[\p{L}\p{N}_][\p{L}\p{N}_. -]{0,179}$/u.test(part)
    && !/[. ]$/.test(part) && !/^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?$/i.test(part));
}

export async function initializePythonStudio(workspace, uid) {
  const {bytes} = await snapshotArtifact(workspace, 'input/data/1/studio-files.json', originalBudget, true, true);
  const originals = JSON.parse(utf8.decode(bytes));
  if (!Array.isArray(originals) || originals.length < 1 || originals.length > 32)
    throw Error('Invalid Python Studio inventory');
  const baseline = new Map(), directories = new Set();
  let size = 0;
  for (const {path, content} of originals) {
    if (!sourcePath(path,'.py') || typeof content !== 'string' || baseline.has(path.toLowerCase()))
      throw Error('Invalid Python Studio source file');
    const contentBytes = Buffer.from(content);
    size += contentBytes.length;
    if (size > originalBudget) throw Error('Python Studio source budget exceeded');
    baseline.set(path.toLowerCase(), sha256(contentBytes));
    const target = join(workspace, sourceRoot, path);
    const parts = dirname(path).split('/').filter(part => part !== '.');
    let parent = join(workspace, sourceRoot);
    for (const part of ['', ...parts]) {
      parent = join(parent, part);
      if (directories.has(parent)) continue;
      await mkdir(parent, {mode:0o750});
      await chown(parent, uid, uid);
      directories.add(parent);
    }
    await writeFile(target, contentBytes, {flag:'wx', mode:0o640});
    await chown(target, uid, uid);
  }
  return baseline;
}

export async function studioSourceDraft(workspace, baseline, extension) {
  const files = [], names = new Set();
  let size = 0, entries = 0;
  async function visit(path, depth) {
    if (depth > 16) throw Error('Python Studio draft exceeds directory depth');
    const directory = await open(join(workspace, sourceRoot, path), constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
    try {
      for await (const entry of await opendir('/proc/self/fd/' + directory.fd)) {
        if (++entries > 256) throw Error('Python Studio draft exceeds inventory limit');
        const candidate = path ? path + '/' + entry.name : entry.name;
        if (entry.isDirectory()) {
          await visit(candidate, depth + 1);
          continue;
        }
        if (!entry.name.endsWith(extension)) continue;
        const key = candidate.toLowerCase();
        if (!entry.isFile() || !sourcePath(candidate,extension) || names.has(key) || names.size >= 32)
          throw Error('Invalid Python Studio draft path');
        names.add(key);
        const {bytes, artifact} = await snapshotArtifact(workspace, sourceRoot + '/' + candidate, originalBudget, true, true);
        if (baseline.get(key) === artifact.sha256) continue;
        size += bytes.length;
        if (size > sourceBudget) throw Error('Python Studio draft exceeds source budget');
        files.push({path:candidate, content:utf8.decode(bytes)});
      }
    } finally {
      await directory.close();
    }
  }
  await visit('', 0);
  if (Buffer.byteLength(JSON.stringify(files)) > sourceBudget) throw Error('Python Studio draft exceeds transport budget');
  return files.sort((a,b)=>a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
}

export async function writeStudioProposal(workspace, files, text, language) {
  const output = await open(join(workspace,'output'), constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
  const directory = '/proc/self/fd/' + output.fd;
  const temporary = join(directory, '.studio-' + randomUUID());
  try {
    // The delivery contract checks the serialized artifact size. Keep the complete
    // answer so evidence and caveats at the end of a review survive delivery.
    const proposal = {schemaVersion:language+'-studio.output.v1', files, notes:text};
    await writeFile(temporary, JSON.stringify(proposal), {flag:'wx', mode:0o640});
    await rename(temporary, join(directory,'studio-proposal.json'));
  } finally {
    try { await rm(temporary, {force:true}); }
    finally { await output.close(); }
  }
}

