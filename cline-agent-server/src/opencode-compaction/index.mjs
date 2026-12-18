// The native request kind is independent of user text and is scoped to this
// request, including when a background summary overlaps the primary turn.
// Short-lived analysis Workers are stopped at delivery. A speculative
// summary can outlive the answer and lose its usage receipt on shutdown.
// Keep native automatic compaction and its published window intact.
export function turnCompaction(agent) {
  return ['runtime-analysis','runtime-attachments'].includes(agent)
    ? {compaction:{background:false}} : {};
}

export default {
  id: 'runtime-compaction',
  async setup({session}) {
    await session.hook('model.request', request => {
      if (request.kind === 'compaction') request.headers['x-runtime-opencode-compaction'] = '1';
    });
  },
};
