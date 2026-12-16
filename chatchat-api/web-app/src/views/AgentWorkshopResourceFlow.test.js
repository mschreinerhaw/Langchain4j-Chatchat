// @vitest-environment jsdom
import { createApp, nextTick } from 'vue';
import { afterEach, describe, expect, it, vi } from 'vitest';
import * as api from '../services/api.js';
import AgentWorkshopView from './AgentWorkshopView.vue';

let app, host;
afterEach(() => { app?.unmount(); host?.remove(); vi.restoreAllMocks(); });

async function mountEditor(agent) {
  host = document.createElement('div');
  document.body.append(host);
  app = createApp({ ...AgentWorkshopView, mounted() {} });
  const vm = app.mount(host);
  vm.resourceOptions = [{ id: 'knowledge_documents', label: '企业知识文档' }];
  if (agent) vm.form = vm.agentToForm(agent);
  vm.dialogOpen = true;
  await nextTick();
  return vm;
}

describe('Agent resource configuration flow', () => {
  it('filters published collaborators and commits only confirmed selections across categories', async () => {
    const vm = await mountEditor({ id: 'self', workflowConfig: { openCodeSubagentIds: ['old'] } });
    const agents = ['self', 'report', 'risk', 'draft'].map(id => ({
      id, name: id, marketStatus: id === 'draft' ? 'draft' : 'published',
      skillTags: id === 'risk' ? ['风控', '金融'] : []
    }));
    vi.spyOn(api, 'fetchAgentWorkshop').mockResolvedValue({ agents });
    const dialog = host.querySelector('.agent-delegate-dialog');
    dialog.showModal = vi.fn();
    dialog.close = vi.fn();
    const open = async () => { vm.openDelegatePicker(); await Promise.resolve(); await nextTick(); };
    await open();
    expect(vm.filteredDelegates.map(item => item.id)).toEqual(['old', 'report', 'risk']);
    vm.delegateCategory = '金融';
    await nextTick();
    const first = () => dialog.querySelector('.delegate-results input');
    expect(first().value).toBe('risk');
    first().click();
    dialog.querySelector('footer .secondary-button').click();
    await open();
    expect(vm.delegateDraft).toEqual(['old']);
    first().click();
    vm.delegateQuery = 'REPORT';
    await nextTick();
    first().click();
    vm.delegateQuery = '';
    vm.delegateCategory = '风控';
    await nextTick();
    first().click();
    dialog.querySelector('footer .primary-button').click();
    expect(vm.form.workflowConfig.openCodeSubagentIds).toEqual(['report', 'risk']);
    vm.delegateDraft = Array.from({ length: 12 }, (_, i) => String(i));
    await nextTick();
    expect(first().disabled).toBe(true);
  });

  it('reveals document scope before strategy only after opting in, retaining choices when collapsed', async () => {
    const vm = await mountEditor();
    const resources = host.querySelector('[aria-label="可查阅的资料"]');
    expect(resources.querySelector('.agent-resource-settings')).toBeNull();
    resources.querySelector('input[type=checkbox]').click();
    await nextTick();
    const documents = resources.querySelector('.agent-resource-documents');
    const strategy = resources.querySelector('select');
    expect(documents).not.toBeNull();
    expect(documents.compareDocumentPosition(strategy) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    vm.form.boundDocumentIds = ['doc-1'];
    strategy.value = 'explicit_request';
    strategy.dispatchEvent(new Event('change', { bubbles: true }));
    await nextTick();
    resources.querySelector('input[type=checkbox]').click();
    await nextTick();
    expect(resources.querySelector('.agent-resource-settings')).toBeNull();
    expect(vm.form.boundDocumentIds).toEqual(['doc-1']);
    resources.querySelector('input[type=checkbox]').click();
    await nextTick();
    expect(resources.querySelector('select').value).toBe('explicit_request');
    expect(resources.querySelector('.agent-resource-selector-action').textContent).toContain('已选 1 份');
  });

  it('restores enabled persisted configuration and shows only relevant resource settings', async () => {
    const vm = await mountEditor({
      id: 'agent', name: 'Agent', boundDocumentIds: ['saved-document'],
      workflowConfig: { resourceExploration: {
        resourcePermissions: [{ resourceId: 'knowledge_documents', enabled: true, access: 'read' }],
        selectionStrategy: 'explicit_request'
      } }
    });
    const resources = host.querySelector('[aria-label="可查阅的资料"]');
    expect(resources.querySelector('input[type=checkbox]').checked).toBe(true);
    expect(resources.querySelector('.agent-resource-documents')).not.toBeNull();
    expect(resources.querySelector('select').value).toBe('explicit_request');
    expect(resources.querySelector('.agent-resource-selector-action').textContent).toContain('已选 1 份');
    vm.resourceOptions.push({ id: 'financial_news', label: '财经新闻' });
    vm.form.resourceIds = ['financial_news'];
    await nextTick();
    expect(resources.querySelector('.agent-resource-documents')).toBeNull();
    expect(resources.querySelector('select')).not.toBeNull();
    vm.form.resourceIds = [];
    await nextTick();
    expect(resources.querySelector('.agent-resource-settings')).toBeNull();
  });
});
