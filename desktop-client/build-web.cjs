const { spawnSync } = require('node:child_process');
const { join, resolve } = require('node:path');
const web = resolve(__dirname, '../chatchat-api/web-app');
const run = (script, args) => spawnSync(process.execPath, [script, ...args], { cwd: web, stdio: 'inherit' });
const check = run(resolve(web, '../../scripts/check-vue-structure.mjs'), ['.']);
if (check.status !== 0) process.exit(check.status ?? 1);
const build = run(join(web, 'node_modules/vite/bin/vite.js'), ['build', '--outDir', join(__dirname, 'workspace'), '--emptyOutDir']);
process.exit(build.status ?? 1);
