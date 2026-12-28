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

test('image login examples distinguish combined, separate and multi-step verification', () => {
  const presets = textPresets.filter(item => item.fillMissing);
  assert.equal(presets.length, 3);
  for (const preset of presets) {
    const { value } = businessPolicy.preparePreset('', preset);
    assert.equal(validateText(value), '');
    assert.deepEqual(preset.defaults, {loginMode:'PASSWORD', captchaType:'IMAGE'});
    const policy = JSON.parse(value);
    assert.ok(policy.code && policy.image && policy.timedRead.length && policy.loginPost);
    assert.deepEqual(policy.read, []);
    assert.equal(policy.readPost, undefined);
  }
  const [basic, separate, multi] = presets.map(p => JSON.parse(p.value));
  assert.equal(basic.captchaCheck, undefined);
  assert.ok(separate.captchaCheck && !separate.loginSteps);
  assert.ok(multi.captchaCheck && multi.loginSteps.length === 1);
});

test('image presets retain existing selectors, routes and formatting on reapply', () => {
  const preset = textPresets.at(-1);
  const existing = { username:'#id', loginPost:'/account/session', read:['/records'], timedRead:['/verify'], loginSteps:['/clear'] };
  const result = businessPolicy.preparePreset(JSON.stringify(existing), preset);
  const updated = JSON.parse(result.value);
  for (const [key, value] of Object.entries(existing)) assert.deepEqual(updated[key], value);
  assert.ok(result.added.includes('captchaCheck'));
  const compact = JSON.stringify(updated);
  assert.deepEqual(businessPolicy.preparePreset(compact, preset), { value: compact, added: [] });
  for (const input of ['{','[]','null','{"graphql":"/g"}']) {
    assert.ok(businessPolicy.preparePreset(input, preset).error);
  }
});
