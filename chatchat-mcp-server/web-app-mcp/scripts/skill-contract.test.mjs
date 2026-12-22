import test from 'node:test';
import assert from 'node:assert/strict';
import { skillFields, skillBatch, queryContent } from '../src/utils/skill-contract.js';

test('HTTP gateway exposes the session editor between body and input schema', () => {
  const session = {key: 'sessionConfigJson', type: 'gateway-session'};
  const fields = skillFields('http', [{key: 'inputSchemaJson'}, session, {key: 'bodyTemplate'}]);
  assert.deepEqual(fields.map(f => f.key), ['bodyTemplate', 'sessionConfigJson', 'inputSchemaJson']);
  assert.equal(fields[1].type, session.type);
});

test('each authoring form excludes publication and policy controls', () => {
  for (const [kind, required] of Object.entries({
    ssh: 'hostname', sql: 'jdbcUrl', http: 'urlTemplate', api: 'gatewayId', query: 'datasourceId',
  })) {
    const keys = ['ssh', 'sql', 'http'].includes(kind) ? ['name', 'title'] : ['title'];
    const fields = [...keys, 'categoryId', 'enabled', 'governance', 'toolName', 'description', required];
    const projected = skillFields(kind, fields.map(key => ({key})));
    assert.deepEqual(projected.map(f => f.key), [keys[0], 'toolName', 'description', required]);
    assert.deepEqual(projected.slice(0,3).map(f => f.label), ['中文简称', '英文名称', 'Skills 描述']);
    assert(projected.slice(0,3).every(f => f.required));
  }
});

const row = {title:'订单', toolName:'orders', description:'查询订单数量', query:'select count(*) from orders'};
test('batch uses the selected source and cannot inject approval or publication flags', () => {
  const [item] = JSON.parse(skillBatch(JSON.stringify([{...row, enabled:true, governance:{}, datasourceId:'other'}]), 'source'));
  assert.equal(item.datasourceId, 'source');
  assert.equal(item.description, row.description);
  assert.equal(item.sqlSteps[0].sqlContent, row.query);
  assert(!('governance' in item || 'enabled' in item));
});
test('batch rejects incomplete and conflicting definitions', () => {
  assert.throws(() => skillBatch(JSON.stringify([row])));
  assert.throws(() => skillBatch(JSON.stringify([row,{...row,toolName:'ORDERS'}]),'source'));
  assert.throws(() => skillBatch(JSON.stringify([{...row,description:' '}]),'source'));
});

test('metadata-only saves omit historical workflows, credentials, policy and test arguments', () => {
  const before = {...row, sqlSteps:[{parameters:{}, dependencies:['a']}], governance:{}, password:'hidden', enabled:true};
  assert.deepEqual(queryContent({...before, description:'changed', parameters:{id:2}}, before), {description:'changed'});
  assert.equal(queryContent(before, before), null);
  assert.deepEqual(queryContent({...before, sqlSteps:[]}, before), {sqlSteps:[]});
});

test('execution templates use stable codes and only expose Skills and execution inputs', () => {
  for (const [kind, inputs] of Object.entries({
    commandTemplate: ['commandTemplate', 'parameterSchemaJson'],
    sqlTemplate: ['databaseType', 'datasourceId', 'sqlTemplate', 'parameterSchemaJson'],
    jmxTemplate: ['serviceUrl', 'username', 'password', 'queriesJson'],
  })) {
    const keys = ['title', 'code', 'description', ...inputs];
    const fields = skillFields(kind, [...keys, 'category', 'enabled', 'intentSignalsJson',
      'riskLevel', 'routingLabelsJson', 'runtimeAction', 'toolName'].map(key => ({ key })));
    assert.deepEqual(fields.map(f => f.key), keys);
    assert.deepEqual(fields.slice(0, 3).map(f => f.label), ['中文简称', '英文名称', 'Skills 描述']);
    assert(fields.slice(0, 3).every(f => f.required));
  }
});
