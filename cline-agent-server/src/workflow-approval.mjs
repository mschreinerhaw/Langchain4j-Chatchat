import {setTimeout as sleep} from 'node:timers/promises';

// Keep the same OpenCode call open. Only Java may issue a continuation, and only
// that execution may be polled. A failed initial dispatch is never retried here.
export async function executeWorkflow(send, signal, live, pause=sleep) {
  let execution, unavailableSince;
  const deadline=Date.now()+16*60_000;
  for (;;) {
    signal.throwIfAborted();
    if (!live() || Date.now()>=deadline) throw Error('Workflow no longer active');
    let response;
    try {
      response=await send(execution);
    } catch (error) {
      if (!execution || signal.aborted || !(error instanceof TypeError)) throw error;
    }
    if (execution && (!response || [502,503,504].includes(response.status))) {
      unavailableSince??=Date.now();
      if (Date.now()-unavailableSince>120_000) {
        if (response) return response;
        throw Error('Workflow service unavailable');
      }
    } else {
      if (response.status!==202) return response;
      const id=response.headers.get('X-Workflow-Wait');
      if (!/^[a-f0-9]{64}$/.test(id) || execution && execution!==id)
        throw Error('Invalid workflow continuation');
      execution=id;
      unavailableSince=undefined;
    }
    await response?.body?.cancel();
    await pause(2000,undefined,{signal});
  }
}
