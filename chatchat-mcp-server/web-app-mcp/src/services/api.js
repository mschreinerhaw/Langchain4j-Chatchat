import { API_BASE } from './config';
import { apiFetch } from './http';

const SEARCH_INDEX_URL = `${API_BASE}/mcp-search-index`;

export const authApi = {
  users: params => apiFetch(`${API_BASE}/admin/users?${new URLSearchParams(params)}`),
  menuCatalog: () => apiFetch(`${API_BASE}/admin/users/menu-catalog`),
  saveUser: (username, payload) => apiFetch(`${API_BASE}/admin/users${username ? '/' + encodeURIComponent(username) : ''}`, {
    method: username ? 'PUT' : 'POST', body: JSON.stringify(payload)
  }),
  currentUser: () => apiFetch(`${API_BASE}/admin/auth/me`),
  loginAudits: (params) => {
    const query = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && String(value) !== '') query.set(key, value);
    });
    return apiFetch(`${API_BASE}/admin/login-audits${query.toString() ? `?${query}` : ''}`);
  },
  changePassword: (currentPassword, newPassword) =>
    apiFetch(`${API_BASE}/admin/auth/password`, {
      method: 'POST',
      body: JSON.stringify({ currentPassword, newPassword })
    }),
  changeManagedPassword: (payload) =>
    apiFetch(`${API_BASE}/admin/auth/password`, {
      method: 'POST',
      body: JSON.stringify(payload || {})
    })
};

export const pythonApi = {
  deleteEnvironment: id => apiFetch(`${API_BASE}/python/environments/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  deleteTemplate: id => apiFetch(`${API_BASE}/python/templates/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  environments: () => apiFetch(`${API_BASE}/python/environments`),
  saveEnvironment: (environment) =>
    apiFetch(
      `${API_BASE}/python/environments${
        environment.id ? `/${encodeURIComponent(environment.id)}` : ''
      }`,
      {
        method: environment.id ? 'PUT' : 'POST',
        body: JSON.stringify(environment)
      }
    ),
  publishEnvironment: (id, published) =>
    apiFetch(
      `${API_BASE}/python/environments/${encodeURIComponent(id)}/published?published=${published}`,
      { method: 'POST' }
    ),
  templates: () => apiFetch(`${API_BASE}/python/templates`),
  searchTemplates: (query, categoryId = '', limit = 20) => {
    const params = new URLSearchParams({
      query: String(query || ''),
      categoryId: String(categoryId || ''),
      limit: String(limit)
    });
    return apiFetch(`${API_BASE}/python/templates/search?${params}`);
  },
  indexOverview: () => apiFetch(`${API_BASE}/python/templates/index`),
  rebuildIndex: () => apiFetch(`${API_BASE}/python/templates/index/rebuild`, { method: 'POST' }),
  updateTemplateMetadata: (id, metadata) =>
    apiFetch(`${API_BASE}/python/templates/${encodeURIComponent(id)}/metadata`, {
      method: 'PUT',
      body: JSON.stringify(metadata)
    }),
  setTemplateEnabled: (id, enabled) =>
    apiFetch(`${API_BASE}/python/templates/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, {
      method: 'POST'
    }),
  executeTemplate: (id, tenantId, ownerId, parameters = {}) => {
    const tenantScope = encodeScopeHeader(tenantId, 'tenantId');
    const ownerScope = encodeScopeHeader(ownerId, 'ownerId');
    return apiFetch(`${API_BASE}/python/templates/${encodeURIComponent(id)}/execute`, {
      method: 'POST',
      headers: {
        'X-Tenant-Scope': tenantScope,
        'X-Owner-Scope': ownerScope
      },
      body: JSON.stringify(parameters)
    });
  }
};

function encodeScopeHeader(value, fieldName) {
  const scope = String(value || '').trim();
  if (!scope) {
    throw new Error(`Python 模板缺少 ${fieldName}，无法确定执行作用域`);
  }
  const bytes = new TextEncoder().encode(scope);
  let binary = '';
  bytes.forEach(byte => { binary += String.fromCharCode(byte); });
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

export const businessCategoriesApi = {
  list: () => apiFetch(`${API_BASE}/business-categories`),
  save: (category) => saveEntity(`${API_BASE}/business-categories`, category),
  remove: (id) =>
    apiFetch(`${API_BASE}/business-categories/${encodeURIComponent(id)}`, { method: 'DELETE' })
};

export const apiServicesApi = {
  list: () => apiFetch(`${API_BASE}/api-services`),
  save: (service) => saveEntity(`${API_BASE}/api-services`, service, toApiServicePayload),
  remove: (id) =>
    apiFetch(`${API_BASE}/api-services/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  batchRemove: (ids) =>
    apiFetch(`${API_BASE}/api-services/batch-delete`, {
      method: 'POST',
      body: JSON.stringify({ ids })
    }),
  setEnabled: (id, enabled) =>
    apiFetch(`${API_BASE}/api-services/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, {
      method: 'POST'
    }),
  test: (id, args) =>
    apiFetch(`${API_BASE}/api-services/${encodeURIComponent(id)}/test`, {
      method: 'POST',
      body: JSON.stringify(args || {})
    }),
  refresh: () => apiFetch(`${API_BASE}/api-services/refresh`, { method: 'POST' }),
  rebuildIndex: () => apiFetch(`${SEARCH_INDEX_URL}/api-services/rebuild`, { method: 'POST' }),
  listCategories: () => apiFetch(`${API_BASE}/business-categories`),
};

export const mcpServicesApi = {
  list: () => apiFetch(`${API_BASE}/mcp-services`),
  save: (service) => saveEntity(`${API_BASE}/mcp-services`, service),
  remove: (id) =>
    apiFetch(`${API_BASE}/mcp-services/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  setEnabled: (id, enabled) =>
    apiFetch(`${API_BASE}/mcp-services/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, {
      method: 'POST'
    }),
  generateToken: () => apiFetch(`${API_BASE}/mcp-services/generate-token`, { method: 'POST' }),
  regenerateToken: (id) =>
    apiFetch(`${API_BASE}/mcp-services/${encodeURIComponent(id)}/token`, { method: 'POST' })
};

export const externalMcpServicesApi = {
  list: () => apiFetch(`${API_BASE}/external-mcp-services`),
  parents: () => apiFetch(`${API_BASE}/external-mcp-services/parents`),
  workflows: () => apiFetch(`${API_BASE}/external-mcp-services/workflows`),
  save: (service) => saveEntity(`${API_BASE}/external-mcp-services`, service),
  remove: (id) => apiFetch(`${API_BASE}/external-mcp-services/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  setEnabled: (id, enabled) => apiFetch(
    `${API_BASE}/external-mcp-services/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, { method: 'POST' }
  ),
  discover: (id) => apiFetch(`${API_BASE}/external-mcp-services/${encodeURIComponent(id)}/discover`, { method: 'POST' }),
  invoke: (id, toolName, args) => apiFetch(
    `${API_BASE}/external-mcp-services/${encodeURIComponent(id)}/tools/${encodeURIComponent(toolName)}/invoke`,
    { method: 'POST', body: JSON.stringify(args || {}) }
  )
};

export const newsApi = {
  listSources: () => apiFetch(`${API_BASE}/news/sources`),
  listPresets: () => apiFetch(`${API_BASE}/news/presets`),
  listCollectionTemplates: () => apiFetch(`${API_BASE}/news/collection-templates`),
  listPatternPresets: () => apiFetch(`${API_BASE}/news/pattern-presets`),
  getRule: (id) => apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}/rule`),
  saveSource: (source) => saveEntity(`${API_BASE}/news/sources`, source),
  saveRule: (id, rule) =>
    apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}/rule`, {
      method: 'PUT',
      body: JSON.stringify(rule || {})
    }),
  removeSource: (id) =>
    apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  collect: (id) =>
    apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}/collect`, { method: 'POST' }),
  collectionStatus: (id, executionId) =>
    apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}/collections/${encodeURIComponent(executionId)}`),
  listCollectionTasks: (limit = 100) =>
    apiFetch(`${API_BASE}/news/collections?limit=${encodeURIComponent(limit)}`),
  checkRobots: (id) =>
    apiFetch(`${API_BASE}/news/sources/${encodeURIComponent(id)}/robots-check`, { method: 'POST' }),
  listRecords: (params) => {
    const query = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && String(value) !== '') query.set(key, value);
    });
    return apiFetch(`${API_BASE}/news/records?${query}`);
  },
  searchIndex: (request) =>
    apiFetch(`${API_BASE}/news/search`, { method: 'POST', body: JSON.stringify(request || {}) })
};

export const assetsApi = {
  businessAccess: () => apiFetch(`${API_BASE}/ops/business/access`),
  businessAccount: id => apiFetch(API_BASE+'/ops/business/assets/'+encodeURIComponent(id)+'/account',{cache:'no-store'}),
  testBusinessLogin: draft => apiFetch(API_BASE+'/ops/business/assets/test-login',{method:'POST',body:JSON.stringify(draft)}),
  listBusinessAssets: () => apiFetch(`${API_BASE}/ops/business/assets`),
  saveBusinessAssets: item => saveEntity(`${API_BASE}/ops/business/assets`, item),
  removeBusinessAssets: id => apiFetch(`${API_BASE}/ops/business/assets/${encodeURIComponent(id)}`, {method:'DELETE'}),
  listBusinessTemplates: () => apiFetch(`${API_BASE}/ops/business/templates`),
  saveBusinessTemplates: item => saveEntity(`${API_BASE}/ops/business/templates`, item),
  removeBusinessTemplates: id => apiFetch(`${API_BASE}/ops/business/templates/${encodeURIComponent(id)}`, {method:'DELETE'}),
  listCategories: () => apiFetch(`${API_BASE}/business-categories`),
  listSsh: () => apiFetch(`${API_BASE}/ops/ssh-hosts`),
  setSshEnabled: (id, enabled) => apiFetch(
    `${API_BASE}/ops/ssh-hosts/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, { method: 'POST' }
  ),
  saveSsh: (asset) => saveEntity(`${API_BASE}/ops/ssh-hosts`, asset),
  deleteSsh: (id) =>
    apiFetch(`${API_BASE}/ops/ssh-hosts/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  testSsh: (asset) =>
    apiFetch(`${API_BASE}/ops/ssh-hosts/test`, { method: 'POST', body: JSON.stringify(asset) }),
  listHttp: () => apiFetch(`${API_BASE}/ops/http-endpoints`),
  setHttpEnabled: (id, enabled) => apiFetch(
    `${API_BASE}/ops/http-endpoints/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, { method: 'POST' }
  ),
  saveHttp: (asset) => saveEntity(`${API_BASE}/ops/http-endpoints`, asset),
  deleteHttp: (id) =>
    apiFetch(`${API_BASE}/ops/http-endpoints/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  testAuthentication: draft => apiFetch(`${API_BASE}/ops/http-endpoints/test-auth`, {
    method: 'POST', body: JSON.stringify(draft)
  }),
  testGateway: (id) =>
    apiFetch(`${API_BASE}/ops/http-endpoints/${encodeURIComponent(id)}/test-gateway`, { method: 'POST' }),
  testHttp: (asset, requestArguments = {}) =>
    apiFetch(`${API_BASE}/ops/http-endpoints/test-with-arguments`, {
      method: 'POST',
      body: JSON.stringify({ asset, arguments: requestArguments })
    }),
  refreshOps: () => apiFetch(`${API_BASE}/ops/refresh-tools`, { method: 'POST' }),
  listSql: () => apiFetch(`${API_BASE}/sql/datasources`),
  setSqlEnabled: (id, enabled) => apiFetch(
    `${API_BASE}/sql/datasources/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, { method: 'POST' }
  ),
  saveSql: (asset) => saveEntity(`${API_BASE}/sql/datasources`, asset),
  deleteSql: (id) =>
    apiFetch(`${API_BASE}/sql/datasources/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  testSql: (asset) =>
    apiFetch(`${API_BASE}/sql/datasources/test`, { method: 'POST', body: JSON.stringify(asset) }),
  refreshSqlTools: () => apiFetch(`${API_BASE}/sql/refresh-tools`, { method: 'POST' }),
  refreshSqlMetadata: (id) =>
    apiFetch(`${API_BASE}/sql/datasources/${encodeURIComponent(id)}/metadata/refresh`, {
      method: 'POST'
    }),
  getSqlMetadata: id => apiFetch(`${API_BASE}/sql/datasources/${encodeURIComponent(id)}/metadata`),
  listCommandTemplates: () => apiFetch(`${API_BASE}/ops/command-templates`),
  saveCommandTemplate: (template) => saveEntity(`${API_BASE}/ops/command-templates`, template),
  deleteCommandTemplate: (id) =>
    apiFetch(`${API_BASE}/ops/command-templates/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  listJmxTemplates: () => apiFetch(`${API_BASE}/ops/jmx-templates`),
  saveJmxTemplate: (template) => saveEntity(`${API_BASE}/ops/jmx-templates`, template),
  deleteJmxTemplate: (id) =>
    apiFetch(`${API_BASE}/ops/jmx-templates/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  testJmxTemplate: (template) =>
    apiFetch(`${API_BASE}/ops/jmx-templates/test`, {
      method: 'POST',
      body: JSON.stringify(template)
    }),
  listSqlTemplates: () => apiFetch(`${API_BASE}/sql/templates`),
  saveSqlTemplate: (template) => saveEntity(`${API_BASE}/sql/templates`, template),
  deleteSqlTemplate: (id) =>
    apiFetch(`${API_BASE}/sql/templates/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  rebuildAssetIndex: (assetType) =>
    apiFetch(
      `${SEARCH_INDEX_URL}${
        assetType ? `/assets/${encodeURIComponent(assetType)}/rebuild` : '/assets/rebuild'
      }`,
      { method: 'POST' }
    ),
  rebuildSelectedSshAssetIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/assets/ssh_host/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildSelectedSqlAssetIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/assets/sql_datasource/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildSelectedHttpAssetIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/assets/http_endpoint/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildTemplateIndex: () => apiFetch(`${SEARCH_INDEX_URL}/templates/rebuild`, { method: 'POST' }),
  rebuildSelectedCommandTemplateIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/templates/ssh-command/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildSelectedSqlTemplateIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/templates/sql/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildSelectedJmxTemplateIndexes: (ids) =>
    apiFetch(`${SEARCH_INDEX_URL}/templates/jmx/rebuild-selected`, {
      method: 'POST',
      body: JSON.stringify({ ids: ids || [] })
    }),
  rebuildEnterpriseMetadataIndex: () =>
    apiFetch(`${SEARCH_INDEX_URL}/enterprise-metadata/rebuild`, { method: 'POST' }),
  enterpriseMetadataStatus: () => apiFetch(`${API_BASE}/admin/enterprise-metadata/status`),
  searchIndex: (request) =>
    apiFetch(`${SEARCH_INDEX_URL}/search`, { method: 'POST', body: JSON.stringify(request || {}) }),
  validateTemplateDsl: (request) =>
    apiFetch(`${API_BASE}/template-dsl/validate`, {
      method: 'POST',
      body: JSON.stringify(request || {})
    }),
  importTemplateDsl: (request) =>
    apiFetch(`${API_BASE}/template-dsl/import`, {
      method: 'POST',
      body: JSON.stringify(request || {})
    })
};

export const databaseApi = {
  studioPublications: () => apiFetch(`${API_BASE}/database-query/studio-publications`),
  studioPublication: id => apiFetch(`${API_BASE}/database-query/studio-publications/${encodeURIComponent(id)}`),
  actStudioPublication: (id, action, body) => apiFetch(`${API_BASE}/database-query/studio-publications/${encodeURIComponent(id)}/${action}`, { method: 'POST', body: JSON.stringify(body) }),
  metadata: id => apiFetch(`${API_BASE}/database-query/${encodeURIComponent(id)}/metadata`),
  listSources: () => apiFetch(`${API_BASE}/database-query/datasources`),
  list: () => apiFetch(`${API_BASE}/database-query`),
  listCategories: () => apiFetch(`${API_BASE}/business-categories`),
  save: (query) => saveEntity(`${API_BASE}/database-query`, query, ({id, ...definition}) => definition),
  remove: (id) =>
    apiFetch(`${API_BASE}/database-query/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  batchRemove: (ids) =>
    apiFetch(`${API_BASE}/database-query/batch-delete`, {
      method: 'POST',
      body: JSON.stringify({ ids })
    }),
  setEnabled: (id, enabled) =>
    apiFetch(`${API_BASE}/database-query/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, {
      method: 'POST'
    }),
  testSaved: (id, params) =>
    apiFetch(`${API_BASE}/database-query/${encodeURIComponent(id)}/test`, {
      method: 'POST',
      body: JSON.stringify(params || {})
    }),
  testDraft: (payload) =>
    apiFetch(`${API_BASE}/database-query/test`, { method: 'POST', body: JSON.stringify(payload) }),
  rebuildIndex: () => apiFetch(`${SEARCH_INDEX_URL}/database-queries/rebuild`, { method: 'POST' }),
  validateDsl: (request) =>
    apiFetch(`${API_BASE}/template-dsl/database-query/validate`, {
      method: 'POST',
      body: JSON.stringify(request || {})
    }),
  importDsl: (request) =>
    apiFetch(`${API_BASE}/template-dsl/database-query/import`, {
      method: 'POST',
      body: JSON.stringify(request || {})
    }),
};

export const cacheApi = {
  getConfig: () => apiFetch(`${API_BASE}/cache/database-query/config`),
  saveConfig: (config) =>
    apiFetch(`${API_BASE}/cache/database-query/config`, {
      method: 'PUT',
      body: JSON.stringify(config)
    }),
  getStats: () => apiFetch(`${API_BASE}/cache/database-query/stats`),
  getDatabaseEntries: () => apiFetch(`${API_BASE}/cache/database-query/entries?limit=200`),
  listTemplates: (filters = {}) => {
    const params = new URLSearchParams();
    if (filters.keyword) params.set('keyword', filters.keyword);
    if (filters.category) params.set('category', filters.category);
    const query = params.toString();
    return apiFetch(`${API_BASE}/cache/database-query/templates${query ? `?${query}` : ''}`);
  },
  saveTemplate: (id, policy) =>
    apiFetch(`${API_BASE}/cache/database-query/templates/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify(policy)
    }),
  getRedisConfig: () => apiFetch(`${API_BASE}/cache/database-query/storage/redis`),
  saveRedisConfig: (config) =>
    apiFetch(`${API_BASE}/cache/database-query/storage/redis`, {
      method: 'PUT',
      body: JSON.stringify(config)
    }),
  testRedisConfig: (config) =>
    apiFetch(`${API_BASE}/cache/database-query/storage/redis/test`, {
      method: 'POST',
      body: JSON.stringify(config)
    }),
  cleanupExpired: () =>
    apiFetch(`${API_BASE}/cache/database-query/cleanup-expired`, { method: 'POST' }),
  evictAll: () => apiFetch(`${API_BASE}/cache/database-query/evict`, { method: 'POST' }),
  getFinancialConfig: () => apiFetch(`${API_BASE}/cache/financial-query/config`),
  saveFinancialConfig: (config) =>
    apiFetch(`${API_BASE}/cache/financial-query/config`, {
      method: 'PUT',
      body: JSON.stringify(config)
    }),
  getFinancialEntries: (limit = 200) =>
    apiFetch(`${API_BASE}/cache/financial-query/entries?limit=${encodeURIComponent(limit)}`),
  cleanupFinancialExpired: () =>
    apiFetch(`${API_BASE}/cache/financial-query/cleanup-expired`, { method: 'POST' }),
  evictFinancialAll: () => apiFetch(`${API_BASE}/cache/financial-query/evict`, { method: 'POST' })
};

export const notificationApi = {
  list: () => apiFetch(`${API_BASE}/notifications`),
  save: (channel) => saveEntity(`${API_BASE}/notifications`, channel),
  setEnabled: (id, enabled) =>
    apiFetch(`${API_BASE}/notifications/${encodeURIComponent(id)}/enabled?enabled=${enabled}`, {
      method: 'POST'
    }),
  setRuntimeAction: (id, runtimeAction) =>
    apiFetch(
      `${API_BASE}/notifications/${encodeURIComponent(
        id
      )}/runtime-action?runtimeAction=${encodeURIComponent(runtimeAction)}`,
      { method: 'POST' }
    ),
  test: (id, payload) =>
    apiFetch(`${API_BASE}/notifications/${encodeURIComponent(id)}/test`, {
      method: 'POST',
      body: JSON.stringify(payload || {})
    }),
  refresh: () => apiFetch(`${API_BASE}/notifications/refresh`, { method: 'POST' })
};

export const auditApi = {
  list: (params) => {
    const query = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && String(value) !== '') query.set(key, value);
    });
    return apiFetch(`${API_BASE}/audit-logs${query.toString() ? `?${query}` : ''}`);
  },
  get: (id) => apiFetch(`${API_BASE}/audit-logs/${encodeURIComponent(id)}`),
  cleanup: ({ from, to, auditCategory = '' }) => {
    const query = new URLSearchParams({ from: String(from), to: String(to) });
    if (auditCategory) query.set('auditCategory', auditCategory);
    return apiFetch(`${API_BASE}/audit-logs?${query}`, { method: 'DELETE' });
  },
  listCommands: (params) => {
    const query = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && String(value) !== '') query.set(key, value);
    });
    return apiFetch(`${API_BASE}/audit-logs/commands${query.toString() ? `?${query}` : ''}`);
  },
  getCommand: (id) => apiFetch(`${API_BASE}/audit-logs/commands/${encodeURIComponent(id)}`)
};

export const licenseApi = {
  status: () => apiFetch(`${API_BASE}/license/status`),
  menus: () => apiFetch(`${API_BASE}/license/menus`),
  catalog: () => apiFetch(`${API_BASE}/license/menu-catalog`)
};

function saveEntity(baseUrl, entity, mapper = (value) => value) {
  const body = JSON.stringify(mapper(entity));
  if (entity.id) {
    return apiFetch(`${baseUrl}/${encodeURIComponent(entity.id)}`, { method: 'PUT', body });
  }
  return apiFetch(baseUrl, { method: 'POST', body });
}

function toApiServicePayload(service) {
  return {
    toolName: service.toolName,
    title: service.title,
    description: service.description,
    businessGroup: service.businessGroup,
    businessGroupName: service.businessGroupName,
    businessGroupDescription: service.businessGroupDescription,
    categoryId: service.categoryId,
    gatewayId: service.gatewayId,
    method: service.method,
    urlTemplate: service.urlTemplate,
    headers: service.headers,
    bodyTemplate: service.bodyTemplate,
    inputSchema: service.inputSchema,
    outputSchema: service.outputSchema,
    capabilitySpec: service.capabilitySpec,
    dependencySpec: service.dependencySpec,
    governance: service.governance,
    enabled: service.enabled,
    timeoutMs: null,
    cacheEnabled: service.cacheEnabled,
    cacheTtlSeconds: service.cacheTtlSeconds
  };
}
