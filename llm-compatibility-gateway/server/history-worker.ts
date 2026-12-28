import {parentPort,workerData} from 'node:worker_threads';
import {replayPackage} from './replay-package.js';
try{
  parentPort!.postMessage(replayPackage(Buffer.from(workerData.bytes),workerData.parser));
}catch{parentPort!.postMessage(null);}
