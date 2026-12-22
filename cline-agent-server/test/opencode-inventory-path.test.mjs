import assert from 'node:assert/strict';
import {mkdirSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import analysis from '../src/opencode-analysis/index.mjs';

test('inventory shorthand requires a unique mounted input and preserves native options', async () => {
  const cwd = process.cwd();
  const root = mkdtempSync(join(tmpdir(),'inventory-'));
  try {
    process.chdir(root);
    let before;
    await analysis.setup({tool:{hook(name, handler) {
      if (name === 'execute.before') before = handler;
    }}});
    const alias = 'input/data-supply-manifest.json';
    const path = 'input/data/16/data-supply-manifest.json';
    const index = files => writeFileSync('input/manifest.json',
      JSON.stringify({schemaVersion:'coding_node_input.v1', files}));
    function request(path, tool='read') {
      const event = {tool,input:{path,offset:4,limit:2}};
      before(event);
      return event.input;
    }
    mkdirSync('input/data/16',{recursive:true});
    writeFileSync(path,'{}');
    assert.equal(request(alias).path,alias);
    index([{path,size:3}]);
    assert.equal(request(alias).path,alias);
    index([{path,size:2},{path:'input/data/2/data-supply-manifest.json',size:2}]);
    assert.equal(request(alias).path,alias);
    index([{path,size:2}]);
    for (const name of [alias,'./'+alias,join(process.cwd(),alias)]) {
      assert.deepEqual(request(name),{path,offset:4,limit:2});
    }
    for (const tool of ['edit','write','shell']) assert.equal(request(alias,tool).path,alias);
    for (const name of [path,'../'+alias,'input/data/4/data-supply-manifest.json']) {
      assert.equal(request(name).path,name);
    }
    writeFileSync(alias,'{}');
    assert.equal(request(alias).path,alias);
  } finally {
    process.chdir(cwd);
    rmSync(root,{recursive:true,force:true});
  }
});
