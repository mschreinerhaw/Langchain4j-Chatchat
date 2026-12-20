// Loaded only for the signed compatibility profile. Leave the shared edit grant intact.
export default {
  id:'runtime-write-policy',
  async setup({tool}){
    await tool.hook('execute.before',event=>{
      if(event.tool==='write')throw Error('Whole-file write is disabled by this task policy.');
    });
  },
};
