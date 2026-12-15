// The native request kind is independent of user text and is scoped to this
// request, including when a background summary overlaps the primary turn.
export default {
  id: 'runtime-compaction',
  async setup({session}) {
    await session.hook('model.request', request => {
      if (request.kind === 'compaction') request.headers['x-runtime-opencode-compaction'] = '1';
    });
  },
};
