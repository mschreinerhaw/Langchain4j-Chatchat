// Native executors can return structured failure feedback without throwing.
export function toolFailed(event){
 const outputs=Array.isArray(event.output)?event.output:[event.output];
 return Boolean(event.error)||outputs.some(value=>value&&typeof value==='object'&&(value.success===false||value.isError===true||Boolean(value.error)));
}


export function openCodePythonResult(output) {
 if (typeof output !== 'string' || output.length > 768 * 1024) return;
 try {
  const value = JSON.parse(output);
  if (typeof value?.stdout === 'string' && typeof value.stderr === 'string'
      && (Number.isInteger(value.exitCode) || value.exitCode === null)) return value;
 } catch { /* Native tool errors can also arrive as plain text. */ }
}

export function openCodeToolFailure(event, { python, shell, output, fallback, process }) {
 const error = event.data.error;
 const message = typeof error === 'string' ? error : error?.message;
 const nativeMessage = typeof message === 'string' && message.trim() ? message : undefined;
 const exitCode = process?.exitCode ?? fallback?.exitCode ?? event.data.exitCode ?? event.data.metadata?.exitCode;
 const signal = process?.signal ?? event.data.signal ?? event.data.metadata?.signal;
 if (event.type !== 'session.tool.failed' && !fallback && process?.status !== 'FAILED'
     && !(Number.isInteger(exitCode) && exitCode !== 0) && !signal) return;
 const summary = process?.error || (shell && fallback?.reason === 'SHELL_TRANSPORT_UNAVAILABLE'
  ? 'OCI Shell execution channel is unavailable' : nativeMessage)
  || (Number.isInteger(exitCode) && exitCode !== 0 ? 'Process exited with code ' + exitCode
   : (python ? 'Python' : shell ? 'Shell' : 'Tool') + ' execution failed');
 return {
  error: summary,
  ...(Number.isInteger(exitCode) ? { exitCode } : {}),
  ...(typeof signal === 'string' && /^SIG[A-Z0-9]+$/.test(signal) ? { signal } : {}),
  stderr: process?.stderr || fallback?.stderr || (!process ? output : undefined),
 };
}
