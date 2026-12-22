import {runtimeMcpReply} from './native-capability-files.mjs';

const discovery = new Set(['initialize','ping','tools/list']);
const disconnect = new Set(['ECONNRESET','EPIPE','UND_ERR_SOCKET']);

// Reopen a broken stateless discovery connection once. A tool call, including
// a nominally read-only query, may already have a receipt or be billable.
export async function exchangeMcp(rpc, send, signal, live, reconnect) {
  for (let attempt=0; ; attempt++) {
    signal.throwIfAborted();
    if (!live()) throw Object.assign(Error('Task lease inactive'),{status:403});
    let response;
    try {
      response=await send();
      const {status}=response;
      if (!response.ok) {
        await response.body?.cancel().catch(()=>{});
        throw Object.assign(Error('Runtime MCP rejected'),{status:status>=400?status:502});
      }
      const chunks=[];
      let size=0;
      for await (const chunk of response.body??[]) {
        size+=chunk.length;
        if (size>2*1024*1024) throw Error('Runtime MCP response byte budget exceeded');
        chunks.push(chunk);
      }
      signal.throwIfAborted();
      if (!live()) throw Object.assign(Error('Task lease inactive'),{status:403});
      if (!size && rpc.method==='notifications/initialized') return {status};
      const value=runtimeMcpReply(Buffer.concat(chunks),status,rpc.id);
      const {result}=value;
      if (rpc.method==='tools/list' && !Array.isArray(result.tools))
        throw Error('Invalid MCP catalog');
      if (rpc.method==='tools/call' && (!Array.isArray(result.content)
          || (Object.hasOwn(result,'isError') && typeof result.isError!=='boolean')))
        throw Error('Invalid MCP tool result');
      return {status,value};
    } catch (error) {
      if (attempt || !discovery.has(rpc.method) || signal.aborted || !live()
          || (response && !response.ok) || !disconnect.has(error.cause?.code??error.code)) throw error;
      reconnect(rpc.method);
    }
  }
}

// A Studio task has one durable execution intent. Hold its slot until the
// entire RPC settles, including receipt reconciliation. Never retry a call.
export function studioQueue() {
  let tail=Promise.resolve();
  return async function acquire() {
    const previous=tail;
    let release;
    tail=new Promise(resolve=>{ release=resolve; });
    await previous;
    return release;
  };
}

export function selectCatalog(tools, granted) {
  const names=new Set();
  return tools.filter(tool=>{
    if (!granted(tool?.name)) return false;
    if (names.has(tool.name) || tool.inputSchema?.type!=='object')
      throw Error('Ambiguous or invalid MCP tool');
    names.add(tool.name);
    return true;
  });
}
