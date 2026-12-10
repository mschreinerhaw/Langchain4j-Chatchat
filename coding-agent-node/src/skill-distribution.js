import { readFileSync, realpathSync, lstatSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';

// Runtime owns this delivery manifest, not Cline's discovery or Markdown loader.
const root = new URL('../skills/', import.meta.url);
const definitions = JSON.parse(readFileSync(new URL('catalog.json', root), 'utf8'));
const alternateReportSkills = new Set(['builtin:report-generation','builtin:runtime-report-delivery']);
const interactiveReportSkills = new Set([...alternateReportSkills, 'builtin:html-image-assets',
  'builtin:echarts-resource-delivery', 'builtin:report-designer']);
export const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
export function safeResourcePath(path) {
  if (typeof path !== 'string' || path.length > 512
      || !path.split('/').every(part => /^[A-Za-z0-9_][A-Za-z0-9_.-]*$/.test(part)))
    throw new TypeError('Skill resource is outside the delivery manifest');
  return path;
}
export function taskSkillPackages(context = {}) {
  const policy = context.professionalReports ?? {};
  const enabled = policy.enabled ?? process.env.CLINE_PROFESSIONAL_REPORTS === 'true';
  const mode = context.chartOutputMode ?? context.reportPresentation?.chartOutputMode;
  const staticReport = mode === "MARKDOWN_PNG" || mode === "HTML_PNG";
  const reportSkill = c => context.engineType === 'OPENCODE' && mode && c.id === 'builtin:report-generation';
  const packages = definitions.filter(c => (reportSkill(c) || !staticReport || !interactiveReportSkills.has(c.id)) && c.enabled !== false && (!c.analysisFramework || context.analysisFramework === true)
    && (context.nativeTaskKind !== 'DATA_ANALYSIS' || context.composableReport === true || !alternateReportSkills.has(c.id) || reportSkill(c))
    && (!c.professionalReport || enabled
      || (context.composableReport === true && c.id === 'builtin:report-designer'))
    && (context.nativeTaskKind === 'INTERPRETATION_PLANNING'
      ? c.nativeTaskKind === context.nativeTaskKind : !c.nativeTaskKind)).map(card => ({ card: structuredClone(card), builtin: true,
    resources: structuredClone(card.resources ?? (card.references ?? []).map(path => ({ path }))),
    filePath: fileURLToPath(new URL(`${card.name}/SKILL.md`, root)) }));
  const ids = new Set(packages.map(p => p.card.id));
  for (const supplied of context.skills?.skills ?? []) {
    const card = { ...supplied, id: supplied.id ?? supplied.skillId };
    if (!card.id || ids.has(card.id)) throw new TypeError('Duplicate authorized Skill identity');
    ids.add(card.id); packages.push({ card, builtin: false });
  }
  return packages;
}
export function imageSkillBytes(pkg, path = 'SKILL.md') {
  safeResourcePath(path);
  const folder = new URL(`${pkg.card.name}/`, root);
  if (lstatSync(folder).isSymbolicLink()) throw new TypeError('Skill package symlinks are forbidden');
  const manifest = path === 'SKILL.md' ? pkg.card.nativeOriginal ? pkg.card.provenance : undefined
    : pkg.resources.find(r => r.path === path);
  if (path !== 'SKILL.md' && !manifest) throw new TypeError('Skill resource is outside the delivery manifest');
  let current = folder;
  for (const part of path.split('/')) {
    current = new URL(part + '/', current);
    // A URL's trailing slash is irrelevant to lstat on files on supported hosts.
    if (lstatSync(fileURLToPath(current).replace(/[\\/]$/, '')).isSymbolicLink())
      throw new TypeError('Skill delivery symlinks are forbidden');
  }
  const target = new URL(path, folder), base = realpathSync(folder);
  if (!realpathSync(target).startsWith(base + (process.platform === 'win32' ? '\\' : '/')))
    throw new TypeError('Skill resource escapes its package');
  const bytes = readFileSync(target);
  if (bytes.length > 2 * 1024 * 1024 || manifest?.sha256 && sha256(bytes) !== manifest.sha256
      || Number.isSafeInteger(manifest?.size) && bytes.length !== manifest.size)
    throw new TypeError('Skill resource integrity mismatch');
  return bytes;
}
export const bundledSkillFiles = () => taskSkillPackages().map(p => ({ ...p.card, filePath: p.filePath }));

/** Format legacy methodology bodies once for both native skill loaders. */
export async function resolveSkillPackage(pkg, fetchAuthorized) {
  let source, resources;
  const sourceHashes = new Map();
  let nativeOriginal = pkg.builtin;
  if (pkg.builtin) {
    source = imageSkillBytes(pkg);
    resources = pkg.resources;
  } else {
    const asset = await fetchAuthorized(pkg, '');
    if (sha256(asset.instructions) !== asset.contentSha256) throw new TypeError('Skill source hash mismatch');
    sourceHashes.set('SKILL.md', asset.contentSha256);
    nativeOriginal = asset.nativeOriginal === true;
    source = Buffer.from(asset.instructions);
    resources = asset.resources ?? [];
  }
  const name = nativeOriginal ? pkg.card.name : 'method-' + sha256(pkg.card.id).slice(0, 16);
  if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(name)) throw new TypeError('Invalid authorized Agent Skill name');
  const skill = nativeOriginal ? source : Buffer.concat([Buffer.from('---\nname: ' + name
    + '\ndescription: ' + JSON.stringify(pkg.card.description || pkg.card.name || name)
    + '\nmetadata:\n  version: ' + JSON.stringify(pkg.card.version) + '\n---\n'), source]);
  return { name, skill, resources, sourceHashes };
}

export async function readSkillResource(pkg, resource, fetchAuthorized) {
  if (pkg.builtin) return imageSkillBytes(pkg, resource.path);
  const result = await fetchAuthorized(pkg, safeResourcePath(resource.path));
  const bytes = Buffer.from(result.content, result.encoding === 'base64' ? 'base64' : 'utf8');
  if (sha256(bytes) !== resource.sha256 || bytes.length > 2 * 1024 * 1024)
    throw new TypeError('Skill resource integrity mismatch');
  return bytes;
}
