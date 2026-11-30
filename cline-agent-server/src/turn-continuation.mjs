/** Admit a continuation only for the completed turn that produced its input. */
export function matchesCompletedTurn(session, continuation) {
 if (!continuation || Object.keys(continuation).length !== 2) return false;
 const { epoch, taskId } = continuation;
 return session.status === 'turn_completed'
  && typeof epoch === 'string' && epoch.length > 0 && epoch === session.epoch
  && typeof taskId === 'string' && taskId.length > 0 && taskId === session.taskId;
}
