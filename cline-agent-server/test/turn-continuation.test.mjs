import test from 'node:test';
import assert from 'node:assert/strict';
import {matchesCompletedTurn} from '../src/turn-continuation.mjs';

test('a continuation admits only the exact completed turn of the current worker epoch', () => {
 const session = {status: 'turn_completed', taskId: 'turn-2', epoch: 'worker-2'};
 assert.equal(matchesCompletedTurn(session, {taskId: 'turn-2', epoch: 'worker-2'}), true);
 assert.equal(matchesCompletedTurn(session, {taskId: 'turn-1', epoch: 'worker-2'}), false);
 assert.equal(matchesCompletedTurn(session, {taskId: 'turn-2', epoch: 'worker-1'}), false);
 assert.equal(matchesCompletedTurn({...session, status: 'running'}, {taskId: 'turn-2', epoch: 'worker-2'}), false);
 assert.equal(matchesCompletedTurn(session, {taskId: 'turn-2'}), false);
});
