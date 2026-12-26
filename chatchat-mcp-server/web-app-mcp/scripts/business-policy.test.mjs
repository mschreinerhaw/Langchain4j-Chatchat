import test from 'node:test';
import assert from 'node:assert/strict';
import { businessPolicy } from '../src/utils/business-policy.js';

const { validateText, textPresets } = businessPolicy;

test('GET examples are ready to edit and the GraphQL example requires review', () => {
  const [publicGet, loginGet, graphql] = textPresets;
  assert.equal(validateText(publicGet.value), '');
  assert.equal(validateText(loginGet.value), '');
  assert.match(validateText(graphql.value), /loginHash/);
  const p = JSON.parse(graphql.value);
  assert.equal(p.query, false);
  p.loginHash = 'a'.repeat(64);
  assert.equal(validateText(JSON.stringify(p)), '');
  p.loginPost = p.graphql;
  assert.match(validateText(JSON.stringify(p)), /loginPost/);
});

test('explain common mistakes without echoing submitted values', () => {
  assert.equal(validateText('{}'), '');
  assert.match(validateText('{'), /JSON/);
  assert.match(validateText('[]'), /对象/);
  assert.match(validateText('{"read":"/reports"}'), /read/);
  assert.match(validateText('{"static":["/"]}'), /static/);
  assert.match(validateText('{"query":"true"}'), /query/);
  assert.match(validateText('{"token":"private"}'), /字段/);
  assert.doesNotMatch(validateText('{"token":"private"}'), /private/);
});
