import {createHash} from 'node:crypto';

const digest = /^[a-f0-9]{64}$/;
const purposes = new Set(['schema', 'sample', 'statistics', 'diagnostics']);
const modes = new Set(['FULL', 'PROJECTED', 'COMPUTE_ONLY']);
const inputPath = /^input\/data\/[0-9]{1,2}\/[A-Za-z0-9][A-Za-z0-9_.-]{0,255}$/;
const scope = ['tenantId', 'userId', 'taskId', 'sessionId', 'modelProfile', 'inputSnapshotVersion',
 'inputManifestSha256', 'modelRouteSha256'];
const boundedText = (value, limit) => typeof value === 'string' && !!value.trim()
 && value.length <= limit && !/[\x00-\x1f]/.test(value);

export function validateObservationGrants(grants = []) {
 if (!Array.isArray(grants) || grants.length > 1000) throw Error('Invalid analysis observation configuration');
 const identities = new Set();
 for (const grant of grants) {
  if (!grant || !scope.every(key => boundedText(grant[key], 512))
      || !digest.test(grant.inputManifestSha256) || !digest.test(grant.modelRouteSha256) || !modes.has(grant.mode)
      || !boundedText(grant.expiresAt, 64) || !Number.isFinite(Date.parse(grant.expiresAt))
      || !Array.isArray(grant.assets) || grant.assets.length > 64
      || (grant.mode === 'COMPUTE_ONLY') !== (grant.assets.length === 0))
   throw Error('Invalid analysis observation grant');
  const identity = JSON.stringify(scope.map(key => grant[key]));
  if (identities.has(identity)) throw Error('Duplicate analysis observation grant');
  identities.add(identity);
  const paths = new Set();
  for (const asset of grant.assets) {
   if (!asset || typeof asset.path !== 'string' || !inputPath.test(asset.path) || paths.has(asset.path)
       || typeof asset.sha256 !== 'string' || !digest.test(asset.sha256)
       || !boundedText(asset.objectVersion, 512) || asset.objectVersion === 'null'
       || !Array.isArray(asset.fields) || !asset.fields.length || asset.fields.length > 256
       || !asset.fields.every(field => boundedText(field, 256))
       || new Set(asset.fields).size !== asset.fields.length
       || !Array.isArray(asset.purposes) || !asset.purposes.length
       || !asset.purposes.every(purpose => purposes.has(purpose))
       || new Set(asset.purposes).size !== asset.purposes.length
       || (grant.mode === 'FULL'
        ? JSON.stringify(asset.fields) !== '["*"]' || asset.purposes.length !== purposes.size
        : !asset.path.endsWith('.json') || asset.fields.includes('*')))
    throw Error('Invalid analysis observation asset');
   paths.add(asset.path);
  }
 }
 return grants;
}

/** Only the independently administered Executor configuration can grant observation. */
export function observationModelRoute(profile) {
 if (!profile?.baseUrl || !profile.model) return undefined;
 return createHash('sha256').update(JSON.stringify([
  profile.baseUrl.replace(/\/$/, ''), profile.model,
 ])).digest('hex');
}

export function resolveAnalysisObservation(contract, grants, modelRouteSha256, now = Date.now()) {
 if (!contract.analysisMetadataPath) return undefined;
 const binding = {
  ...contract,
  inputSnapshotVersion: contract.deliveryBinding?.inputSnapshotVersion,
  inputManifestSha256: contract.s3?.inputManifestSha256,
  modelRouteSha256,
 };
 const grant = grants.find(entry => scope.every(key => entry[key] === binding[key]));
 if (!grant) return undefined;
 if (Date.parse(grant.expiresAt) <= now) return {mode: 'COMPUTE_ONLY', assets: []};
 // Only immutable, explicitly approved inputs enter the Core. Command output is still filtered.
 return {
  mode: grant.mode, expiresAt: grant.expiresAt, inputSnapshotVersion: grant.inputSnapshotVersion,
  assets: grant.assets.map(({path, sha256, objectVersion, fields, purposes}) => ({
   path, sha256, objectVersion, fields, purposes,
  })),
 };
}
