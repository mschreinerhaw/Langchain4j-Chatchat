import {resumeSummary} from './summary.mjs';
import {progressStore} from '../analysis-progress.mjs';

if (process.getuid()!==10001 || process.cwd()!=='/workspace') process.exit(1);
const progress=await progressStore(process.argv[2],process.argv[3]);
const summary=resumeSummary(await progress.status());
if(summary) process.stdout.write(summary);
