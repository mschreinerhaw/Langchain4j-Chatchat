import { lstatSync } from 'node:fs';
import { join } from 'node:path';

// Only map conventional scratch paths and missing workspace prefixes. The
// native tool still performs all permission checks and the actual write.
const aliases = [
  ['/tmp/', 'work/tmp/'], ['/var/tmp/', 'work/var-tmp/'], ['/mnt/data/', 'work/mnt-data/'],
  ['/work/', 'work/'], ['/output/', 'output/'],
];

function workspacePath(path) {
  if (typeof path !== 'string' || /[\\:\x00-\x1f\x7f]/.test(path)) return;
  const alias = aliases.find(([prefix]) => path.startsWith(prefix));
  if (!alias) return;
  const parts = path.slice(alias[0].length).split('/');
  if (parts.some(part => !part || part.startsWith('.') || part.trim() !== part)) return;
  return alias[1] + parts.join('/');
}

function safeTarget(root, target, owned) {
  const destination = join(root, target);
  let current = root;
  try {
    for (const part of target.split('/')) {
      current = join(current, part);
      const entry = lstatSync(current, {throwIfNoEntry: false});
      if (!entry) return true;
      if (entry.isSymbolicLink()) return false;
      if (current === destination) return owned && entry.isFile() && entry.nlink === 1;
      if (!entry.isDirectory()) return false;
    }
  } catch {
    // Leave the original path to the native permission check on any uncertainty.
  }
  return false;
}

export default {
  id: 'runtime-workspace',
  async setup({tool}) {
    await registerWorkspacePaths(tool, process.cwd());
  },
};

export async function registerWorkspacePaths(tool, root) {
  const written = new Set();
  const pending = new Map();
  await tool.hook('execute.before', event => {
    if (!['write', 'read', 'edit'].includes(event.tool)) return;
    const path = event.input?.path;
    const target = workspacePath(path);
    if (!target) return;
    const key = JSON.stringify([event.sessionID, path]);
    const owned = written.has(key);
    if ((!owned && event.tool !== 'write') || !safeTarget(root, target, owned)) return;
    event.input = {...event.input, path: target};
    if (event.tool === 'write') pending.set(JSON.stringify([event.sessionID, event.id]), key);
  });
  await tool.hook('execute.after', event => {
    const call = JSON.stringify([event.sessionID, event.id]);
    const key = pending.get(call);
    pending.delete(call);
    if (key && event.status === 'completed') written.add(key);
  });
}
