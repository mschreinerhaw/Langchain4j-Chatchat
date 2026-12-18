import {readFileSync} from 'node:fs';

const session = /^ses_[A-Za-z0-9_-]{1,128}$/;
const nested = 'runtime-review';
const reader = 'runtime-explore';

function requireBinding(condition) {
  if (!condition) throw Error('OpenCode delegation outside active task binding');
}

function permits(parent, agent, roles) {
  return parent === 'runtime-analysis' ? roles.includes(agent) :
    parent === reader && agent === nested;
}

// Only the supervisor can publish the active turn. Native tool receipts, never
// prompts or SSE ancestry, establish the role and owner of newly created peers.
export function collaborationHooks(load) {
  let current;
  const seen = new Set();
  const pending = new Map();
  const bindings = new Map();
  return {
    before(event) {
      if (event.tool !== 'subagent') return;
      const grant = load();
      requireBinding(grant?.turn && session.test(grant.root));
      if (grant.turn !== current) {
        current = undefined;
        bindings.clear();
        pending.clear();
        bindings.set(grant.root,{agent:'runtime-analysis'});
        for (const child of grant.children) {
          const parent = bindings.get(child.parentID);
          requireBinding(parent && permits(parent.agent,child.agent,grant.roles) &&
            session.test(child.id) && !bindings.has(child.id));
          bindings.set(child.id, child);
        }
        for (const key of grant.delivered ?? []) seen.add(key);
        current = grant.turn;
      }
      const {sessionID, agent, input, id} = event;
      const sender = bindings.get(sessionID);
      requireBinding(sender && sender.agent === agent && input && !input.model &&
        permits(agent,input.agent,grant.roles));
      if (input.sessionID !== undefined && input.sessionID !== '') {
        const target = bindings.get(input.sessionID);
        requireBinding(target?.parentID === sessionID && target.agent === input.agent);
      } else {
        const creating = [...pending.values()].filter(call=>!call.target).length;
        if (Math.max(grant.childCount ?? 0, bindings.size - 1) + creating >= 2)
          throw Error('OpenCode child session limit reached');
      }
      const key = JSON.stringify([sessionID,event.messageID,id]);
      requireBinding(id && event.messageID && !seen.has(key) && seen.size < 4096);
      if (seen.size >= 5) throw Error('OpenCode delegation limit reached');
      seen.add(key);
      pending.set(key,{parentID:sessionID,agent:input.agent,target:input.sessionID});
    },
    after(event) {
      if (event.tool !== 'subagent') return;
      const key = JSON.stringify([event.sessionID,event.messageID,event.id]);
      const call = pending.get(key);
      pending.delete(key);
      if (!call || event.status !== 'completed') return;
      const id = event.result?.metadata?.sessionID;
      requireBinding(session.test(id) && (call.target ? id === call.target : !bindings.has(id)));
      bindings.set(id,call);
    },
  };
}

export default {
  id:'runtime-collaboration',
  async setup({tool,session}) {
    await session.hook('model.request', request => {
      const grant = JSON.parse(readFileSync(process.env.OPENCODE_CONFIG+'.collaboration','utf8'));
      if (request.sessionID !== grant.root) request.headers['x-runtime-opencode-child'] = '1';
    });
    const hooks = collaborationHooks(() => JSON.parse(readFileSync(process.env.OPENCODE_CONFIG+'.collaboration','utf8')));
    await tool.hook('execute.before',hooks.before);
    await tool.hook('execute.after',hooks.after);
  },
};

// Read authoritative relationships from the isolated native service, including
// restored sessions. Never treat a fork as a delegated session.
export async function sessionTree(api, root, signal) {
  const children = [];
  const seen = new Set([root]);
  for (const parentID of seen) {
    const remaining = 256 - seen.size;
    const page = await api.children(parentID, Math.min(255,remaining + 1), signal);
    requireBinding(page.length <= remaining && page.length < 255);
    for (const {id,parentID:owner,agent,time,forkedFrom,forkID} of page) {
      requireBinding(owner === parentID && session.test(id) && !seen.has(id) && !forkedFrom && !forkID);
      seen.add(id);
      children.push({id,parentID,agent,time});
    }
  }
  return children;
}

// A restored parentID proves ancestry, not authorization. Pin the original
// role using successful native creation receipts and carry call IDs across restarts.
export async function collaborationGrant(api, root, turn, permissions, signal) {
  const roles = permissions.filter(p=>p.action==='subagent' && p.effect==='allow').map(p=>p.resource);
  const tree = await sessionTree(api,root,signal);
  const delivered = [];
  const bindings = new Map([[root,'runtime-analysis']]);
  const children = [];
  for (const parentID of new Set([root,...tree.map(child=>child.id)])) {
    const receipts = new Map();
    for await (const message of api.history(parentID,signal,{type:'assistant'})) {
      if (message.type !== 'assistant') continue;
      for (const part of message.content ?? []) {
        if (part.type !== 'tool' || part.name !== 'subagent') continue;
        requireBinding(delivered.length < 4096);
        delivered.push(JSON.stringify([parentID,message.id,part.id]));
        const {status,input,metadata} = part.state ?? {};
        if (status !== 'completed' || !input || input.sessionID || input.model || !metadata?.sessionID) continue;
        receipts.set(metadata.sessionID,input.agent);
      }
    }
    for (const {id,parentID:owner,agent} of tree) {
      if (owner !== parentID || !bindings.has(owner) || receipts.get(id) !== agent ||
          !permits(bindings.get(owner),agent,roles)) continue;
      bindings.set(id,agent);
      children.push({id,parentID,agent});
    }
  }
  return {root,turn,roles,children,delivered,childCount:tree.length};
}

export async function waitForCollaboration(api, root, signal) {
  for (;;) {
    signal.throwIfAborted();
    const tree = await sessionTree(api,root,signal);
    const active = tree.filter(({time}) => (time?.busy ?? time?.created ?? 0) > (time?.idle ?? 0));
    if (!active.length) return;
    const parents = new Set(active.map(child=>child.id));
    for (const child of tree.reverse()) {
      if (!parents.has(child.id)) continue;
      await api.wait(child.id,signal);
      parents.add(child.parentID);
    }
    await api.wait(root,signal);
  }
}
