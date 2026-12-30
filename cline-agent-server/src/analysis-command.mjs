import {setTimeout as delay} from 'node:timers/promises';

// Only trusted configuration can register this command. Let the current session
// supply both model and agent. The native command endpoint returns no message ID.
export const analyzeCommand={
  description:'Analyze authorized data and deliver verified results.',
  subagent:false,
  template:[
    'Analyze the request using the authorized workspace and analysis-core.',
    'Plan complex work, adjust to new evidence, and deliver verified results.',
    'Disclose material limitations and separate completed work from unresolved questions.',
    '',
    '## User Request',
    '$ARGUMENTS'
  ].join('\n')
};

export function useAnalyzeCommand(input){
  // v2.7.0 expands shell substitutions AFTER inserting arguments. Treat such
  // requests as ordinary user text. Do not escape, rewrite or resubmit them.
  return input.analyze===true && !input.imageAttachments.length &&
    typeof input.text==='string' && !input.text.includes('!`');
}

export async function submitAnalysis(api,id,text,signal){
  await api.command(id,{name:'analyze',text},signal);
  const expected=analyzeCommand.template.replace('$ARGUMENTS',()=>text).trim();
  // Only eligible on a fresh, serialized session. Recover the server-owned ID
  // from its own transcript, never from a model response or another session.
  // Command acceptance can precede transcript persistence by seconds.
  // Only an empty history is pending. Never submit a second command or prompt.
  const expiry=AbortSignal.timeout(30000);
  const pending=signal ? AbortSignal.any([signal,expiry]) : expiry;
  let interval=100;
  try {
    for (;;) {
      pending.throwIfAborted();
      for await(const message of api.history(id,pending,{type:'user',limit:1})){
        // v2.7.0 scopes messages by URL and omits sessionID on the user record.
        if((message.sessionID===undefined || message.sessionID===id) && message.type==='user' &&
           /^msg_[A-Za-z0-9_-]{1,128}$/.test(message.id) && message.text===expected)
          return message.id;
        throw Error('Native analyze command was submitted but its user message could not be verified: transcript mismatch');
      }
      await delay(interval,undefined,{signal:pending});
      interval=Math.min(interval*2,1000);
    }
  } catch(error) {
    if(expiry.aborted && !signal?.aborted)
      throw Error('Native analyze command accepted but no user message was observed within 30s; command not replayed');
    throw error;
  }
}
