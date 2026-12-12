const API_BASE = "/api/v1";
const AUTH_SESSION_KEY = "chatchat.auth.session";
import { workspaceHeaders } from "../js/utils/workspaceContext";
import { requestedIframe } from "./portalLogin.js";
export const AUTH_REQUIRED_EVENT = "chatchat:auth-required";
let lastAuthRequiredEventAt = 0;
const BATCH_UPLOAD_MAX_FILES = 5;
const BATCH_UPLOAD_MAX_BYTES = 4 * 1024 * 1024;
const WORKBENCH_REQUEST_REUSE_MS = 5000;
const workbenchRequests = new Map();
let iframeSession = null;

export const fetchWorkspaces = () => apiRequest("/workspaces");
export const fetchWorkspaceCatalog = () => apiRequest("/workspaces/catalog");
export const fetchWorkspaceManifest = (id) => apiRequest(`/workspaces/${encodeURIComponent(id)}/manifest`);
export const fetchWorkspacePreferences = () => apiRequest("/workspaces/preferences");
export const saveWorkspacePreferences = (payload) => apiRequest("/workspaces/preferences", { method: "PUT", body: JSON.stringify(payload) });
export const fetchWorkspaceResourceContext = (type, id) => apiRequest(`/workspaces/context/${encodeURIComponent(type)}/${encodeURIComponent(id)}`);
export const fetchWorkspaceRegistrations = () => apiRequest("/enterprise/workspaces");
export const saveWorkspaceRegistration = (id, payload) => apiRequest(`/enterprise/workspaces/${encodeURIComponent(id)}`, { method: "PUT", body: JSON.stringify(payload) });
export const setDefaultWorkspace = (workspaceId) => apiRequest("/enterprise/workspaces/default", { method: "PUT", body: JSON.stringify({ workspaceId }) });

export function getStoredAuthSession() {
  if (requestedIframe()) return iframeSession;
  try {
    return JSON.parse(localStorage.getItem(AUTH_SESSION_KEY) || "null");
  } catch (error) {
    return null;
  }
}

export function storeAuthSession(session) {
  if (requestedIframe()) {
    iframeSession = session;
    return;
  }
  localStorage.setItem(AUTH_SESSION_KEY, JSON.stringify(session));
}

export function clearAuthSession() {
  if (requestedIframe()) {
    iframeSession = null;
    workbenchRequests.clear();
    return;
  }
  localStorage.removeItem(AUTH_SESSION_KEY);
}

export async function apiRequest(path, options = {}) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}${path}`, {
    ...options,
    headers: {
      ...(options.body instanceof FormData ? {} : { "Content-Type": "application/json; charset=UTF-8" }),
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}),
      ...workspaceHeaders(options.workspaceContext),
      ...(options.headers || {})
    }
  });

  if (options.responseType === "blob" && response.ok) {
    if (response.headers.get("content-type")?.split(";")[0] !== "application/octet-stream")
      throw new Error("????????????");
    return response.blob();
  }

  if (options.responseType === "pdf" && response.ok
      && response.headers.get("content-type")?.split(";")[0] === "application/pdf") {
    return response.blob();
  }
  if (options.responseType === "pdf" && response.ok) {
    throw new Error("服务器未返回 PDF 文件");
  }
  if (options.responseType === "markdown" && response.ok) {
    if (response.headers.get("content-type")?.split(";")[0] !== "text/markdown") {
      throw new Error("服务器未返回 Markdown 文档");
    }
    return response.text();
  }
  let payload = null;
  try {
    payload = await response.json();
  } catch (error) {
    payload = null;
  }

  notifyAuthRequiredIfNeeded(response, payload, path, session?.token);

  if (!response.ok) {
    const userMessage = userFacingApiErrorMessage(response, payload);
    if (userMessage) {
      throw Object.assign(new Error(userMessage), { status: response.status });
    }
    throw Object.assign(new Error(payload?.message || `请求失败：${response.status}`), { status: response.status });
  }

  return unwrapApiPayload(payload, path, session?.token);
}

export function sendInteractionMessage(payload) {
  return apiRequest("/interactions/chat", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function sendInteractionMessageStream(payload, handlers = {}) {
  return fetchEventStream("/interactions/chat/stream", payload, handlers);
}

export function fetchUiArtifact(artifactId) {
  return apiRequest(`/ui-artifacts/${encodeURIComponent(artifactId)}`);
}

export function fetchUiArtifactResource(artifactId, resourceId) {
  return apiRequest(
    `/ui-artifacts/${encodeURIComponent(artifactId)}/resources/${encodeURIComponent(resourceId)}`
  );
}

export const fetchPlatformModels = () => apiRequest("/platform/models");
export const savePlatformModel = (model) => apiRequest("/platform/models", {
  method: "PUT", body: JSON.stringify(model)
});
export const publishPlatformModel = (type, name) => apiRequest("/platform/models/publish", {
  method: "POST", body: JSON.stringify({ type, name })
});
export const setDefaultPlatformModel = (type, name) => apiRequest("/platform/models/default", {
  method: "POST", body: JSON.stringify({ type, name })
});
export const deletePlatformModel = (type, name) => apiRequest(
  `/platform/models?type=${encodeURIComponent(type)}&name=${encodeURIComponent(name)}`, { method: "DELETE" }
);

export function fetchPythonWorkbench() { return apiRequest("/data-science/python/workbench"); }
export function runPythonCodeTool(tool, assetId, source) {
  if (!['ruff-format', 'ruff-check'].includes(tool)) throw new Error('Unsupported Python code tool');
  return apiRequest(`/data-science/python/code-tools/${tool}`, { method: 'POST', body: JSON.stringify({ assetId, source }) });
}
export function fetchMcpPythonEnvironments() { return apiRequest("/data-science/python/environments"); }
export function fetchPythonCodeModels() { return apiRequest("/data-science/python/models"); }
export function fetchPythonAssistSkills() { return apiRequest("/data-science/python/assist/skills"); }
export function createPythonAsset(payload) { return apiRequest("/data-science/python/assets", { method: "POST", body: JSON.stringify(payload) }); }
export function setDefaultPythonEnvironment(id) { return apiRequest(`/data-science/python/assets/${encodeURIComponent(id)}/default`, { method: "POST" }); }
export function savePythonScript(payload) { return apiRequest("/data-science/python/scripts", { method: "POST", body: JSON.stringify(payload) }); }
export function deletePythonScript(id) { return apiRequest(`/data-science/python/scripts/${encodeURIComponent(id)}`, { method: "DELETE" }); }
export function savePythonScriptFolder(payload) { return apiRequest("/data-science/python/script-folders", { method: "POST", body: JSON.stringify(payload) }); }
export function deletePythonScriptFolder(id) { return apiRequest(`/data-science/python/script-folders/${encodeURIComponent(id)}`, { method: "DELETE" }); }
export function importPythonSystemExampleData(id) { return apiRequest(`/data-science/python/system-examples/${encodeURIComponent(id)}/data`, { method: "POST" }); }
export function executePythonScript(scriptId, parameters = {}, inputSchema = {}) { return apiRequest(`/data-science/python/scripts/${encodeURIComponent(scriptId)}/execute`, { method: "POST", body: JSON.stringify({ parameters, inputSchema: typeof inputSchema === "string" ? inputSchema : JSON.stringify(inputSchema) }) }); }
export function publishPythonScript(scriptId, payload) { return apiRequest(`/data-science/python/scripts/${encodeURIComponent(scriptId)}/publish`, { method: "POST", body: JSON.stringify(payload) }); }
export function fetchPythonScriptTemplate(scriptId) { return apiRequest(`/data-science/python/scripts/${encodeURIComponent(scriptId)}/template`); }
export function fetchPythonScriptVersions(scriptId) { return apiRequest(`/data-science/python/scripts/${encodeURIComponent(scriptId)}/versions`); }
export function requestPythonCodeAssist(payload) { return apiRequest("/data-science/python/assist", { method: "POST", body: JSON.stringify(payload) }); }
export function requestPythonCodePlan(payload) { return apiRequest("/data-science/python/assist/plan", { method: "POST", body: JSON.stringify(payload) }); }
export async function uploadPythonDataFile(formData) {
  const session = getStoredAuthSession();
  const path = "/data-science/python/data-files";
  const response = await fetch(`${API_BASE}${path}`, { method: "POST", headers: { ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}) }, body: formData });
  const payload = await readJsonSafely(response); notifyAuthRequiredIfNeeded(response, payload, path);
  if (!response.ok) throw new Error(payload?.message || `上传失败：${response.status}`);
  return unwrapApiPayload(payload, path);
}
export async function downloadPythonDataFile(id, fileName) {
  const session = getStoredAuthSession(); const path = `/data-science/python/data-files/${encodeURIComponent(id)}/download`;
  const response = await fetch(`${API_BASE}${path}`, { headers: { ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}) } });
  if (!response.ok) { const payload = await readJsonSafely(response); throw new Error(payload?.message || `下载失败：${response.status}`); }
  const url = URL.createObjectURL(await response.blob()); const link = document.createElement("a"); link.href = url; link.download = fileName || "data-file"; document.body.appendChild(link); link.click(); link.remove(); URL.revokeObjectURL(url);
}
export function deletePythonDataFile(id) { return apiRequest(`/data-science/python/data-files/${encodeURIComponent(id)}`, { method: "DELETE" }); }

export function fetchDomainSkills(filters = {}) {
  const params = new URLSearchParams();
  ["keyword", "category", "status", "page", "pageSize"].forEach((key) => {
    if (filters[key] !== undefined && filters[key] !== null && String(filters[key]) !== "") params.set(key, String(filters[key]));
  });
  const session = getStoredAuthSession();
  const managesSkills = (session?.user?.permissionCodes || session?.permissionCodes || []).includes("capability:data-science");
  const path = managesSkills ? "/data-science/domain-skills" : "/interactions/resources/skills";
  return apiRequest(`${path}${params.size ? `?${params}` : ""}`);
}

export function createDomainSkill(payload) {
  return apiRequest("/data-science/domain-skills", { method: "POST", body: JSON.stringify(payload) });
}

export function createDomainSkillCategory(name) {
  return apiRequest("/data-science/domain-skills/categories", {
    method: "POST",
    body: JSON.stringify({ name })
  });
}

export function renameDomainSkillCategory(categoryId, name) {
  return apiRequest(`/data-science/domain-skills/categories/${encodeURIComponent(categoryId)}`, {
    method: "PUT",
    body: JSON.stringify({ name })
  });
}

export function deleteDomainSkillCategory(categoryId) {
  return apiRequest(`/data-science/domain-skills/categories/${encodeURIComponent(categoryId)}`, { method: "DELETE" });
}

export function updateDomainSkill(id, payload) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export const fetchSkillPublicationOptions = () => apiRequest("/data-science/domain-skills/publication-options");
export function publishDomainSkill(id, binding) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}/publish`, {
    method: "POST", ...(binding ? { body: JSON.stringify(binding) } : {})
  });
}

export function recompileDomainSkill(id) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}/recompile`, { method: "POST" });
}

export function recallDomainSkill(id) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}/recall`, { method: "POST" });
}

export function reindexDomainSkill(id) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}/reindex`, { method: "POST" });
}

export function reindexDomainSkillCategory(category) {
  return apiRequest("/data-science/domain-skills/categories/reindex", {
    method: "POST",
    body: JSON.stringify({ category })
  });
}

export function deleteDomainSkill(id) {
  return apiRequest(`/data-science/domain-skills/${encodeURIComponent(id)}`, { method: "DELETE" });
}

export async function importDomainSkill(file, name = "", category = "", options = {}) {
  const session = getStoredAuthSession();
  const path = "/data-science/domain-skills/import";
  const formData = new FormData();
  formData.append("file", file);
  if (name) formData.append("name", name);
  formData.append("category", category);
  if (options.skillKind) formData.append("skillKind", options.skillKind);
  if (typeof options.runtimeCompilationEnabled === "boolean") formData.append("runtimeCompilationEnabled", String(options.runtimeCompilationEnabled));
  const response = await fetch(`${API_BASE}${path}`, {
    method: "POST",
    headers: { ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}) },
    body: formData
  });
  const payload = await readJsonSafely(response);
  notifyAuthRequiredIfNeeded(response, payload, path);
  if (!response.ok) throw new Error(payload?.message || `上传失败：${response.status}`);
  return unwrapApiPayload(payload, path);
}

export function importDomainSkillFromUrl(url, name = "", category = "", request = {}, options = {}) {
  return apiRequest("/data-science/domain-skills/import-url", {
    method: "POST",
    body: JSON.stringify({ url, name, category, request, ...options })
  });
}

export async function importDomainSkillDirectory(files, name, category, runtimeCompilationEnabled = false) {
  const { createSkillDirectoryArchive } = await import('../js/utils/skillDirectoryArchive.js');
  const archive = await createSkillDirectoryArchive(files);
  return importDomainSkill(archive, name, category, { skillKind: 'NATIVE', runtimeCompilationEnabled });
}

export function fetchDomainSkillImportTask(taskId) {
  return apiRequest(`/data-science/domain-skills/imports/${encodeURIComponent(taskId)}`);
}

export function fetchMcpSkillSources() {
  return apiRequest("/data-science/domain-skills/mcp-sources");
}

export function createMcpSkillSource(payload) {
  return apiRequest("/data-science/domain-skills/mcp-sources", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateMcpSkillSource(id, payload) {
  return apiRequest(`/data-science/domain-skills/mcp-sources/${encodeURIComponent(id)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function syncMcpSkillSource(id) {
  return apiRequest(`/data-science/domain-skills/mcp-sources/${encodeURIComponent(id)}/sync`, { method: "POST" });
}

export function deleteMcpSkillSource(id) {
  return apiRequest(`/data-science/domain-skills/mcp-sources/${encodeURIComponent(id)}`, { method: "DELETE" });
}

export function fetchTrendSemanticConfig() {
  return apiRequest("/ui-display/trend-semantics");
}

export function updateTrendSemanticConfig(config) {
  return apiRequest("/ui-display/trend-semantics", {
    method: "PUT",
    body: JSON.stringify(config)
  });
}

export function resetTrendSemanticConfig() {
  return apiRequest("/ui-display/trend-semantics", { method: "DELETE" });
}

export function submitAgentTask(payload) {
  return apiRequest("/agent/tasks", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function pollAgentTaskResult(taskId, timeoutMs = 5000, tenantId = "") {
  const params = new URLSearchParams();
  params.set("timeoutMs", String(timeoutMs));
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/result?${params.toString()}`);
}

export function cancelAgentTask(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/cancel${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export function killRuntimeTask(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/tasks/${encodeURIComponent(taskId)}/kill${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export function submitAgentTaskFeedback(taskId, tenantId = "", payload = {}) {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/feedback${query ? `?${query}` : ""}`, {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function fetchAgentRuntimeSummary(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.latestLimit) {
    params.set("latestLimit", String(filters.latestLimit));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime${query ? `?${query}` : ""}`);
}

export function fetchAgentTodos(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/todos${query ? `?${query}` : ""}`);
}

export function actAgentTodo(todoId, payload = {}) {
  return apiRequest(`/agent/tasks/runtime/todos/${encodeURIComponent(todoId)}/actions`, {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function fetchAgentRuntimeToolAudits(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.outcome) {
    params.set("outcome", filters.outcome);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/tool-audits${query ? `?${query}` : ""}`);
}

export function fetchAgentEffectAnalytics(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.lowScoreLimit) {
    params.set("lowScoreLimit", String(filters.lowScoreLimit));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/effects${query ? `?${query}` : ""}`);
}

export function fetchAgentExperiences(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/experiences${query ? `?${query}` : ""}`);
}

export function fetchToolGovernance(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/tool-governance${query ? `?${query}` : ""}`);
}

export function fetchAgentTasks(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.sessionId) {
    params.set("sessionId", filters.sessionId);
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks${query ? `?${query}` : ""}`);
}

export function fetchAgentSchedules(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.agentId) {
    params.set("agentId", filters.agentId);
  }
  if (filters.status) {
    params.set("status", filters.status);
  }
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  if (filters.keywordAgentIds?.length) {
    params.set("keywordAgentIds", filters.keywordAgentIds.join(","));
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/schedules${query ? `?${query}` : ""}`);
}

export function fetchAgentScheduleNotificationChannels() {
  return apiRequest("/agent/tasks/runtime/schedules/notification-channels");
}

export function saveAgentScheduleNotificationRecipient(channelType, receiver) {
  return apiRequest(`/agent/tasks/runtime/schedules/notification-recipients/${encodeURIComponent(channelType)}`, {
    method: "PUT",
    body: JSON.stringify({ receiver })
  });
}

export function deleteAgentScheduleNotificationRecipient(channelType) {
  return apiRequest(`/agent/tasks/runtime/schedules/notification-recipients/${encodeURIComponent(channelType)}`, {
    method: "DELETE"
  });
}

export function createAgentSchedule(payload) {
  return apiRequest("/agent/tasks/runtime/schedules", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function fetchAgentScheduleAudit(filters = {}) {
  const params = new URLSearchParams();
  ["tenantId", "agentId", "status", "keyword"].forEach((key) => {
    if (filters[key]) params.set(key, filters[key]);
  });
  if (filters.keywordAgentIds?.length) params.set("keywordAgentIds", filters.keywordAgentIds.join(","));
  params.set("page", String(filters.page || 1));
  params.set("pageSize", String(filters.pageSize || 10));
  return apiRequest(`/agent/tasks/runtime/schedules/audit?${params.toString()}`);
}

export function updateAgentSchedule(scheduleId, payload) {
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function pauseAgentSchedule(scheduleId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/pause?${params.toString()}`, {
    method: "POST"
  });
}

export function resumeAgentSchedule(scheduleId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/resume?${params.toString()}`, {
    method: "POST"
  });
}

export function rerunAgentSchedule(scheduleId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/rerun?${params.toString()}`, {
    method: "POST"
  });
}

export function stopAgentScheduleRun(scheduleId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/stop?${params.toString()}`, {
    method: "POST"
  });
}

export function deleteAgentSchedule(scheduleId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}?${params.toString()}`, {
    method: "DELETE"
  });
}

export function fetchAgentScheduleHistory(scheduleId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/history${query ? `?${query}` : ""}`);
}

export function fetchAgentScheduleNotificationHistory(scheduleId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  params.set("page", String(filters.page || 1));
  params.set("pageSize", String(filters.pageSize || 10));
  return apiRequest(`/agent/tasks/runtime/schedules/${encodeURIComponent(scheduleId)}/notification-history?${params.toString()}`);
}

export function fetchAgentTaskEvents(taskId, limit = 50, tenantId = "", afterSequence = 0) {
  const params = new URLSearchParams();
  params.set("limit", String(limit));
  if (Number(afterSequence) > 0) {
    params.set("afterSequence", String(afterSequence));
  }
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/events?${params.toString()}`);
}

export function fetchAgentTaskPlan(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/plan${query ? `?${query}` : ""}`);
}

export function fetchAgentTaskPlanDag(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/plan-dag${query ? `?${query}` : ""}`);
}

export function fetchAgentTaskPlanVersions(taskId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/agent/tasks/${encodeURIComponent(taskId)}/plan/versions${query ? `?${query}` : ""}`);
}

export function fetchGenericAgentRuntimeSnapshot() {
  return apiRequest("/agent/runtime/snapshot");
}

export function streamAgentTaskEvents(taskId, filters = {}, handlers = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) params.set("tenantId", filters.tenantId);
  if (filters.afterSequence) params.set("afterSequence", String(filters.afterSequence));
  if (filters.limit) params.set("limit", String(filters.limit));
  if (filters.pollIntervalMs) params.set("pollIntervalMs", String(filters.pollIntervalMs));
  if (filters.timeoutMs) params.set("timeoutMs", String(filters.timeoutMs));
  return fetchEventStreamGet(
    `/agent/tasks/${encodeURIComponent(taskId)}/events/stream?${params.toString()}`,
    handlers
  );
}

export function fetchGenericAgentProductionQuality(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.windowHours) {
    params.set("windowHours", String(filters.windowHours));
  }
  if (filters.sampleLimit) {
    params.set("sampleLimit", String(filters.sampleLimit));
  }
  const query = params.toString();
  return apiRequest(`/agent/runtime/quality${query ? `?${query}` : ""}`);
}

export function fetchGenericAgentRuns(filters = {}) {
  const params = new URLSearchParams();
  if (filters.status) {
    params.set("status", filters.status);
  }
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.conversationId) {
    params.set("conversationId", filters.conversationId);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (filters.offset) {
    params.set("offset", String(filters.offset));
  }
  const query = params.toString();
  return apiRequest(`/agent/runtime/runs${query ? `?${query}` : ""}`);
}

export function fetchGenericAgentRunTimeline(runId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.afterSequence) {
    params.set("afterSequence", String(filters.afterSequence));
  }
  if (filters.eventLimit) {
    params.set("eventLimit", String(filters.eventLimit));
  }
  if (filters.afterStep) {
    params.set("afterStep", String(filters.afterStep));
  }
  if (filters.stepLimit) {
    params.set("stepLimit", String(filters.stepLimit));
  }
  if (filters.observationOffset) {
    params.set("observationOffset", String(filters.observationOffset));
  }
  if (filters.observationLimit) {
    params.set("observationLimit", String(filters.observationLimit));
  }
  const query = params.toString();
  return apiRequest(`/agent/runtime/runs/${encodeURIComponent(runId)}/timeline${query ? `?${query}` : ""}`);
}

export function fetchGenericAgentRunTrace(runId) {
  return apiRequest(`/agent/runtime/runs/${encodeURIComponent(runId)}/trace`);
}

export function evaluateGenericAgentRun(runId, payload = {}) {
  return apiRequest(`/agent/runtime/runs/${encodeURIComponent(runId)}/evaluation`, {
    method: "POST",
    body: JSON.stringify(payload || {})
  });
}

export function cancelGenericAgentRun(runId) {
  return apiRequest(`/agent/runtime/runs/${encodeURIComponent(runId)}/cancel`, {
    method: "POST"
  });
}

export function streamGenericAgentRunEvents(runId, filters = {}, handlers = {}) {
  const params = new URLSearchParams();
  if (filters.afterSequence) {
    params.set("afterSequence", String(filters.afterSequence));
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (filters.pollIntervalMs) {
    params.set("pollIntervalMs", String(filters.pollIntervalMs));
  }
  if (filters.timeoutMs) {
    params.set("timeoutMs", String(filters.timeoutMs));
  }
  const query = params.toString();
  return fetchEventStreamGet(
    `/agent/runtime/runs/${encodeURIComponent(runId)}/events/stream${query ? `?${query}` : ""}`,
    handlers
  );
}

export function fetchRetrievalRules() {
  return apiRequest("/retrieval/rules");
}

export function refreshRetrievalRules() {
  return apiRequest("/retrieval/rules/refresh", {
    method: "POST"
  });
}

export function publishRetrievalRules() {
  return apiRequest("/retrieval/rules/versions/publish", {
    method: "POST"
  });
}

export function publishRetrievalRuleType(type, version = "") {
  const params = new URLSearchParams();
  if (version) {
    params.set("version", String(version));
  }
  const query = params.toString();
  return apiRequest(`/retrieval/rules/versions/${encodeURIComponent(type)}/publish${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export function activateRetrievalRuleVersion(type, version) {
  return apiRequest(`/retrieval/rules/versions/${encodeURIComponent(type)}/activate/${encodeURIComponent(version)}`, {
    method: "POST"
  });
}

export function saveIntentRule(payload) {
  const id = payload?.id;
  return apiRequest(`/retrieval/rules/intent${id ? `/${encodeURIComponent(id)}` : ""}`, {
    method: id ? "PUT" : "POST",
    body: JSON.stringify(payload || {})
  });
}

export function deleteIntentRule(id) {
  return apiRequest(`/retrieval/rules/intent/${encodeURIComponent(id)}`, {
    method: "DELETE"
  });
}

export function saveChunkTypeRule(payload) {
  const id = payload?.id;
  return apiRequest(`/retrieval/rules/chunk-type${id ? `/${encodeURIComponent(id)}` : ""}`, {
    method: id ? "PUT" : "POST",
    body: JSON.stringify(payload || {})
  });
}

export function deleteChunkTypeRule(id) {
  return apiRequest(`/retrieval/rules/chunk-type/${encodeURIComponent(id)}`, {
    method: "DELETE"
  });
}

export function saveExpandRule(payload) {
  const id = payload?.id;
  return apiRequest(`/retrieval/rules/expand${id ? `/${encodeURIComponent(id)}` : ""}`, {
    method: id ? "PUT" : "POST",
    body: JSON.stringify(payload || {})
  });
}

export function deleteExpandRule(id) {
  return apiRequest(`/retrieval/rules/expand/${encodeURIComponent(id)}`, {
    method: "DELETE"
  });
}

export function saveSemanticLexiconEntry(payload) {
  const id = payload?.id;
  return apiRequest(`/retrieval/rules/lexicon${id ? `/${encodeURIComponent(id)}` : ""}`, {
    method: id ? "PUT" : "POST",
    body: JSON.stringify(payload || {})
  });
}

export function deleteSemanticLexiconEntry(id) {
  return apiRequest(`/retrieval/rules/lexicon/${encodeURIComponent(id)}`, {
    method: "DELETE"
  });
}

export async function fetchConversationHistory(userId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (Number.isFinite(Number(filters.page)) && Number(filters.page) > 0) {
    params.set("page", String(filters.page));
  }
  const query = params.toString();
  const summaries = await apiRequest(
    `/conversations/user/${encodeURIComponent(userId)}/summaries${query ? `?${query}` : ""}`,
    { workspaceContext: filters.workspaceContext }
  );
  return (Array.isArray(summaries) ? summaries : []).map((summary) => ({
    ...summary,
    question: summary.title || "未命名会话",
    conversationId: summary.id || "",
    timestamp: summary.updatedAt,
    messages: [],
    analysisTree: {},
    detailsLoaded: false
  }));
}

export function fetchConversationDetail(conversationId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/conversations/${encodeURIComponent(conversationId)}${query ? `?${query}` : ""}`);
}

export function saveConversationHistory(payload) {
  return apiRequest("/data/history", {
    method: "POST",
    headers: workspaceHeaders(payload.workspaceContext),
    body: JSON.stringify(payload)
  });
}

export function updateConversationHistoryStatus(userId, historyId, payload) {
  const params = new URLSearchParams();
  if (payload?.tenantId) {
    params.set("tenantId", payload.tenantId);
  }
  const query = params.toString();
  return apiRequest(`/data/history/${encodeURIComponent(userId)}/${encodeURIComponent(historyId)}/status${query ? `?${query}` : ""}`, {
    method: "PATCH",
    body: JSON.stringify(payload)
  });
}

export function deleteConversationHistory(userId, historyId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/data/history/${encodeURIComponent(userId)}/${encodeURIComponent(historyId)}${query ? `?${query}` : ""}`, {
    method: "DELETE"
  });
}

export function fetchWorkbenchShortcuts(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (filters.category) {
    params.set("category", filters.category);
  }
  if (filters.targetType) {
    params.set("targetType", filters.targetType);
  }
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  const query = params.toString();
  const path = `/data/workbench${query ? `?${query}` : ""}`;
  const now = Date.now();
  const cached = workbenchRequests.get(path);
  if (cached && now < cached.expiresAt) {
    return cached.promise;
  }
  const promise = apiRequest(path).catch((error) => {
    workbenchRequests.delete(path);
    throw error;
  });
  workbenchRequests.set(path, { promise, expiresAt: now + WORKBENCH_REQUEST_REUSE_MS });
  return promise;
}

export function recordUserActivity(payload) {
  if (iframeSession?.code) return Promise.resolve();
  return apiRequest("/data/workbench/activities", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function addUserFavorite(payload) {
  return apiRequest("/data/workbench/favorites", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function removeUserFavorite(favoriteId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  const query = params.toString();
  return apiRequest(`/data/workbench/favorites/${encodeURIComponent(favoriteId)}${query ? `?${query}` : ""}`, {
    method: "DELETE"
  });
}

export function renameConversationHistory(conversationId, title, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) params.set("tenantId", tenantId);
  const query = params.toString();
  return apiRequest(`/conversations/${encodeURIComponent(conversationId)}${query ? `?${query}` : ""}`, {
    method: "PATCH",
    body: JSON.stringify({ title })
  });
}

export function deleteConversationMessage(conversationId, messageId, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) params.set("tenantId", tenantId);
  const query = params.toString();
  return apiRequest(`/conversations/${encodeURIComponent(conversationId)}/messages/${encodeURIComponent(messageId)}${query ? `?${query}` : ""}`, {
    method: "DELETE"
  });
}

export function saveVisualizationPreference(conversationId, messageId, preference, tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) params.set("tenantId", tenantId);
  const query = params.toString();
  return apiRequest(
    `/conversations/${encodeURIComponent(conversationId)}/messages/${encodeURIComponent(messageId)}/visualization-preference${query ? `?${query}` : ""}`,
    { method: "PATCH", body: JSON.stringify(preference || {}) }
  );
}

export function fetchAgentTaskPage(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) params.set("tenantId", filters.tenantId);
  if (filters.keyword) params.set("keyword", filters.keyword);
  if (filters.status) params.set("status", filters.status);
  params.set("page", String(Math.max(1, Number(filters.page) || 1)));
  params.set("pageSize", String(Math.max(1, Number(filters.pageSize) || 10)));
  return apiRequest(`/agent/tasks/page?${params.toString()}`);
}

export async function fetchConversationHistoryPage(userId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) params.set("tenantId", filters.tenantId);
  if (filters.keyword) params.set("keyword", filters.keyword);
  params.set("page", String(Math.max(1, Number(filters.page) || 1)));
  params.set("pageSize", String(Math.max(1, Number(filters.pageSize) || 10)));
  const payload = await apiRequest(
    `/conversations/user/${encodeURIComponent(userId)}/summaries/page?${params.toString()}`,
    { workspaceContext: filters.workspaceContext }
  );
  return {
    ...payload,
    items: (Array.isArray(payload?.items) ? payload.items : []).map((summary) => ({
      ...summary,
      question: summary.title || "未命名会话",
      conversationId: summary.id || "",
      timestamp: summary.updatedAt,
      messages: [],
      analysisTree: {},
      detailsLoaded: false
    }))
  };
}

export function fetchPersonalTodos(filters = {}) {
  const params = new URLSearchParams();
  params.set("tenantId", filters.tenantId || "");
  params.set("userId", filters.userId || "");
  params.set("includeCompleted", String(!!filters.includeCompleted));
  params.set("limit", String(filters.limit || 20));
  return apiRequest(`/data/workbench/todos?${params.toString()}`);
}

export function createPersonalTodo(payload) {
  return apiRequest("/data/workbench/todos", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updatePersonalTodo(todoId, payload) {
  return apiRequest(`/data/workbench/todos/${encodeURIComponent(todoId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deletePersonalTodo(todoId, filters = {}) {
  const params = new URLSearchParams({
    tenantId: filters.tenantId || "",
    userId: filters.userId || ""
  });
  return apiRequest(`/data/workbench/todos/${encodeURIComponent(todoId)}?${params.toString()}`, {
    method: "DELETE"
  });
}

export function createUserFavoriteCategory(payload) {
  return apiRequest("/data/workbench/favorite-categories", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function renameUserFavoriteCategory(categoryName, payload) {
  return apiRequest(`/data/workbench/favorite-categories/${encodeURIComponent(categoryName)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deleteUserFavoriteCategory(categoryName, filters = {}) {
  const params = new URLSearchParams({
    tenantId: filters.tenantId || "",
    userId: filters.userId || ""
  });
  return apiRequest(`/data/workbench/favorite-categories/${encodeURIComponent(categoryName)}?${params.toString()}`, {
    method: "DELETE"
  });
}

export function updateUserFavoriteCategory(favoriteId, payload) {
  return apiRequest(`/data/workbench/favorites/${encodeURIComponent(favoriteId)}/category`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function fetchSkills(filters = {}) {
  const params = new URLSearchParams();
  if (filters.scope) {
    params.set("scope", filters.scope);
  }
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  if (filters.category) {
    params.set("category", filters.category);
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/data/skills${query ? `?${query}` : ""}`);
}

export function createSkill(payload) {
  return apiRequest("/data/skills", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateSkill(skillId, payload) {
  return apiRequest(`/data/skills/${encodeURIComponent(skillId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deleteSkill(skillId) {
  return apiRequest(`/data/skills/${encodeURIComponent(skillId)}`, {
    method: "DELETE"
  });
}

export function setDefaultAgentSkill(skillId) {
  return apiRequest(`/data/skills/${encodeURIComponent(skillId)}/default-agent`, {
    method: "POST"
  });
}

export function fetchSkillVersions(skillId) {
  return apiRequest(`/data/skills/${encodeURIComponent(skillId)}/versions`);
}

export function rollbackSkillVersion(skillId, versionId) {
  return apiRequest(`/data/skills/${encodeURIComponent(skillId)}/rollback/${encodeURIComponent(versionId)}`, {
    method: "POST"
  });
}















export function fetchAuthorizedAgents() {
  return apiRequest("/interactions/resources/agents");
}

export function fetchAgentResourceOptions() {
  return apiRequest("/agents/workshop/resource-options");
}

export function fetchAgentWorkshop(filters = {}) {
  const params = new URLSearchParams();
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  if (filters.category) {
    params.set("category", filters.category);
  }
  if (filters.status) {
    params.set("status", filters.status);
  }
  if (filters.model) {
    params.set("model", filters.model);
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/agents/workshop${query ? `?${query}` : ""}`);
}

export function createWorkshopAgent(payload) {
  return apiRequest("/agents/workshop", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateWorkshopAgent(agentId, payload) {
  return apiRequest(`/agents/workshop/${encodeURIComponent(agentId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deleteWorkshopAgent(agentId) {
  return apiRequest(`/agents/workshop/${encodeURIComponent(agentId)}`, {
    method: "DELETE"
  });
}

export function setDefaultWorkshopAgent(agentId) {
  return apiRequest(`/agents/workshop/${encodeURIComponent(agentId)}/default`, {
    method: "POST"
  });
}

export function publishWorkshopAgent(agentId) {
  return apiRequest(`/agents/workshop/${encodeURIComponent(agentId)}/publish`, {
    method: "POST"
  });
}

export function recallWorkshopAgent(agentId) {
  return apiRequest(`/agents/workshop/${encodeURIComponent(agentId)}/recall`, {
    method: "POST"
  });
}

export function fetchPublishedAgentCurlExample(agentId) {
  return apiRequest(`/published-agents/${encodeURIComponent(agentId)}/curl-example`);
}

export function downloadPublishedAgentGuide(agentId) {
  return apiRequest(`/published-agents/${encodeURIComponent(agentId)}/curl-example?format=markdown`, {
    responseType: "markdown",
  });
}

export function fetchToolNames() {
  return apiRequest("/data/tools");
}

export function fetchMcpServices() {
  return apiRequest("/mcp/services");
}

export function fetchMcpRegisteredTools() {
  return apiRequest("/mcp/tools");
}

export function fetchMcpRuntimeTools(filters = {}) {
  const params = new URLSearchParams();
  if (filters.serviceId) {
    params.set("serviceId", filters.serviceId);
  }
  if (filters.capabilityCode) {
    params.set("capabilityCode", filters.capabilityCode);
  }
  for (const toolName of filters.toolNames || []) {
    params.append("toolNames", toolName);
  }
  const query = params.toString();
  return apiRequest(`/mcp/runtime/tools${query ? `?${query}` : ""}`);
}

export async function invokeDiscoveredMcpTool(toolName, argumentsPayload = {}, context = {}) {
  const normalizedToolName = String(toolName || "").trim();
  if (!normalizedToolName) {
    throw new Error("MCP 工具名称不能为空");
  }

  const candidates = await fetchMcpRuntimeTools({ toolNames: [normalizedToolName] });
  const exactMatches = (candidates || []).filter((tool) =>
    tool?.localToolName === normalizedToolName || tool?.remoteToolName === normalizedToolName
  );
  if (exactMatches.length === 0) {
    throw new Error(`未发现 MCP 工具：${normalizedToolName}`);
  }
  const serviceIds = [...new Set(exactMatches.map((tool) => tool.serviceId).filter(Boolean))];
  if (serviceIds.length !== 1) {
    throw new Error(`MCP 工具 ${normalizedToolName} 的服务归属不唯一`);
  }

  const result = await apiRequest("/mcp/runtime/invoke", {
    method: "POST",
    body: JSON.stringify({
      serviceId: serviceIds[0],
      toolName: normalizedToolName,
      arguments: argumentsPayload,
      context
    })
  });
  const successfulStatuses = new Set(["SUCCESS", "REPAIRED", "PARTIAL", "EMPTY_RESULT"]);
  if (!successfulStatuses.has(result?.status)) {
    throw new Error(result?.errorMessage || `MCP 工具调用失败：${normalizedToolName}`);
  }
  return result;
}

export function fetchPublishedToolTemplates(toolName) {
  return apiRequest(`/mcp/published-tool-templates?toolName=${encodeURIComponent(toolName)}`);
}

export function fetchMcpToolCards(filters = {}) {
  const params = new URLSearchParams();
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  if (filters.service) {
    params.set("service", filters.service);
  }
  if (filters.category) {
    params.set("category", filters.category);
  }
  if (filters.sourceType) {
    params.set("sourceType", filters.sourceType);
  }
  if (filters.groupMode) {
    params.set("groupMode", filters.groupMode);
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/mcp/tool-cards${query ? `?${query}` : ""}`);
}

export function refreshMcpRegistry() {
  return apiRequest("/mcp/refresh", {
    method: "POST"
  });
}

export function fetchMcpCenterStatus() {
  return apiRequest("/mcp/center/status");
}

export function syncMcpCenter() {
  return apiRequest("/mcp/center/sync", {
    method: "POST"
  });
}

export function searchDocuments(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.roles) {
    params.set("roles", Array.isArray(filters.roles) ? filters.roles.join(",") : filters.roles);
  }
  if (filters.keyword) {
    params.set("keyword", filters.keyword);
  }
  if (filters.tag) {
    params.set("tag", filters.tag);
  }
  if (filters.company) {
    params.set("company", filters.company);
  }
  if (filters.industry) {
    params.set("industry", filters.industry);
  }
  if (filters.docIds) {
    params.set("docIds", Array.isArray(filters.docIds) ? filters.docIds.join(",") : filters.docIds);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  if (filters.requestId) {
    params.set("requestId", filters.requestId);
  }
  const query = params.toString();
  return apiRequest(`/search/frontend${query ? `?${query}` : ""}`, {
    signal: filters.signal
  });
}

export function cancelDocumentSearch(requestId, filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  const query = params.toString();
  return apiRequest(`/search/frontend/${encodeURIComponent(requestId)}/cancel${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

function searchPermissionQuery(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.roles) {
    params.set("roles", Array.isArray(filters.roles) ? filters.roles.join(",") : filters.roles);
  }
  const query = params.toString();
  return query ? `?${query}` : "";
}

export function getSearchDocument(docId, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}${searchPermissionQuery(filters)}`);
}

export function getSearchDocumentVersions(docId, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}/versions${searchPermissionQuery(filters)}`);
}

export function getSearchDocumentVersion(docId, version, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}/versions/${encodeURIComponent(version)}${searchPermissionQuery(filters)}`);
}

export function deleteSearchDocument(docId, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}${searchPermissionQuery(filters)}`, {
    method: "DELETE"
  });
}

export function deleteSearchDocuments(docIds, filters = {}) {
  return apiRequest(`/search/documents/delete/batch${searchPermissionQuery(filters)}`, {
    method: "POST",
    body: JSON.stringify({ docIds: Array.isArray(docIds) ? docIds : [] })
  });
}

export function reindexSearchDocument(docId, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}/reindex${searchPermissionQuery(filters)}`, {
    method: "POST"
  });
}

export async function fetchDocumentFile(fileUrl) {
  const session = getStoredAuthSession();
  const response = await fetch(fileUrl, {
    headers: {
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {})
    }
  });

  if (!response.ok) {
    const errorPayload = await readJsonSafely(response);
    notifyAuthRequiredIfNeeded(response, errorPayload, fileUrl);
    throw new Error(errorPayload?.message || `文档文件下载失败：${response.status}`);
  }

  const contentType = response.headers.get("Content-Type") || "";
  if (contentType.includes("application/json")) {
    const errorPayload = await readJsonSafely(response);
    throw new Error(errorPayload?.message || "文档文件返回格式异常");
  }

  const buffer = await response.arrayBuffer();
  if (!buffer.byteLength) {
    throw new Error("文档文件为空，无法预览");
  }

  return {
    buffer,
    contentType,
    fileName: response.headers.get("Content-Disposition") || ""
  };
}

export function fetchResearchLibrary(filters = {}) {
  const params = new URLSearchParams();
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.roles) {
    params.set("roles", Array.isArray(filters.roles) ? filters.roles.join(",") : filters.roles);
  }
  if (filters.category) {
    params.set("category", filters.category);
  }
  if (filters.title) {
    params.set("title", filters.title);
  }
  if (filters.limit) {
    params.set("limit", String(filters.limit));
  }
  if (filters.page) {
    params.set("page", String(filters.page));
  }
  if (filters.pageSize) {
    params.set("pageSize", String(filters.pageSize));
  }
  const query = params.toString();
  return apiRequest(`/search/library${query ? `?${query}` : ""}`);
}

export function checkDocumentTitleExists(title, filters = {}) {
  const params = new URLSearchParams({ title });
  if (filters.tenantId) {
    params.set("tenantId", filters.tenantId);
  }
  if (filters.userId) {
    params.set("userId", filters.userId);
  }
  if (filters.roles) {
    params.set("roles", Array.isArray(filters.roles) ? filters.roles.join(",") : filters.roles);
  }
  return apiRequest(`/search/documents/title-exists?${params.toString()}`);
}

export function createResearchCategory(name) {
  return apiRequest("/search/library/categories", {
    method: "POST",
    body: JSON.stringify({ name })
  });
}

export function renameResearchCategory(name, nextName) {
  return apiRequest(`/search/library/categories/${encodeURIComponent(name)}`, {
    method: "PUT",
    body: JSON.stringify({ name: nextName })
  });
}

export function deleteResearchCategory(name) {
  return apiRequest(`/search/library/categories/${encodeURIComponent(name)}`, {
    method: "DELETE"
  });
}

export function reindexResearchCategory(name, filters = {}) {
  return apiRequest(`/search/library/categories/reindex${searchPermissionQuery(filters)}`, {
    method: "POST",
    body: JSON.stringify({ name })
  });
}

export function fetchResearchCategoryReindexStatus(filters = {}) {
  return apiRequest(`/search/library/categories/reindex/status${searchPermissionQuery(filters)}`);
}

export function updateSearchDocumentCategory(docId, category, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}/category${searchPermissionQuery(filters)}`, {
    method: "PUT",
    body: JSON.stringify({ category })
  });
}

export function fetchEnterpriseSummary() {
  return apiRequest("/enterprise/summary");
}

export async function loginEnterprise(payload) {
  const session = await apiRequest("/enterprise/auth/login", {
    method: "POST",
    body: JSON.stringify(payload)
  });
  if (session?.token) {
    storeAuthSession(session);
  }
  return session;
}

export function fetchLoginOptions() {
  return apiRequest("/enterprise/auth/options", { cache: "no-store" });
}

export function fetchOpenPage(code) {
  return apiRequest("/open-pages/options/" + encodeURIComponent(code), { cache: "no-store" });
}

export async function openPageSession(token, signal) {
  const result = await apiRequest("/open-pages/session", { headers: { Authorization: "Bearer " + token }, signal });
  return { ...result, token, embedded: true };
}

export function logoutOpenPage(token) {
  return apiRequest("/open-pages/logout", { method: "POST", headers: { Authorization: "Bearer " + token }, keepalive: true });
}

export async function loginExternal(payload, signal) {
  const session = await apiRequest("/enterprise/auth/external", {
    method: "POST",
    body: JSON.stringify(payload),
    signal
  });
  if (session?.token && !signal?.aborted && payload.mode !== "iframe") storeAuthSession(session);
  return session;
}

export function logoutExternal(token) {
  return apiRequest("/enterprise/auth/external/logout", {
    method: "POST",
    headers: { Authorization: "Bearer " + token },
    keepalive: true
  });
}

export function fetchCurrentEnterpriseUser() {
  return apiRequest("/enterprise/auth/me");
}

export function fetchEnterpriseMenus() {
  return apiRequest("/enterprise/menus");
}

export function updateSearchDocument(docId, document, filters = {}) {
  return apiRequest(`/search/documents/${encodeURIComponent(docId)}${searchPermissionQuery(filters)}`, {
    method: "PUT",
    body: JSON.stringify(document)
  });
}

export function fetchAgentApiTokens(userId = "") {
  const query = userId ? `?userId=${encodeURIComponent(userId)}` : "";
  return apiRequest(`/enterprise/agent-api-tokens${query}`);
}

export function createAgentApiToken(payload) {
  return apiRequest("/enterprise/agent-api-tokens", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function revokeAgentApiToken(tokenId) {
  return apiRequest(`/enterprise/agent-api-tokens/${encodeURIComponent(tokenId)}/revoke`, {
    method: "POST"
  });
}

export function resetAgentApiToken(tokenId, payload) {
  return apiRequest(`/enterprise/agent-api-tokens/${encodeURIComponent(tokenId)}/reset`, {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function fetchTenants() {
  return apiRequest("/enterprise/tenants");
}

export function fetchOrgs(tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/enterprise/orgs${query ? `?${query}` : ""}`);
}

export function createOrg(payload) {
  return apiRequest("/enterprise/orgs", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateOrg(orgId, payload) {
  return apiRequest(`/enterprise/orgs/${encodeURIComponent(orgId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deleteOrg(orgId) {
  return apiRequest(`/enterprise/orgs/${encodeURIComponent(orgId)}`, {
    method: "DELETE"
  });
}

export function fetchRoles(tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/enterprise/roles${query ? `?${query}` : ""}`);
}

export function createRole(payload) {
  return apiRequest("/enterprise/roles", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateRole(roleId, payload) {
  return apiRequest(`/enterprise/roles/${encodeURIComponent(roleId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deleteRole(roleId) {
  return apiRequest(`/enterprise/roles/${encodeURIComponent(roleId)}`, {
    method: "DELETE"
  });
}

export function fetchUsers(tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/enterprise/users${query ? `?${query}` : ""}`);
}

export function fetchLoginAuditLogs(filters = {}) {
  const params = new URLSearchParams();
  Object.entries(filters || {}).forEach(([key, value]) => {
    if (value !== undefined && value !== null && String(value) !== "") {
      params.set(key, String(value));
    }
  });
  const query = params.toString();
  return apiRequest(`/enterprise/audit-logs/logins${query ? `?${query}` : ""}`);
}

export function createUser(payload) {
  return apiRequest("/enterprise/users", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updateUser(userId, payload) {
  return apiRequest(`/enterprise/users/${encodeURIComponent(userId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function changeAdminPassword(payload) {
  return apiRequest("/enterprise/users/admin/password", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function deleteUser(userId) {
  return apiRequest(`/enterprise/users/${encodeURIComponent(userId)}`, {
    method: "DELETE"
  });
}

export function fetchPermissions() {
  return apiRequest("/enterprise/permissions");
}

export function fetchAgentOptions() {
  return apiRequest("/enterprise/agent-options");
}

export function fetchMenuConfigurations() {
  return apiRequest("/enterprise/menu-configurations");
}

export function fetchResourceGrants(tenantId, resourceType, agentId = "") {
  const query = new URLSearchParams({ tenantId, resourceType });
  if (agentId) query.set("agentId", agentId);
  return apiRequest(`/enterprise/resource-grants?${query}`);
}


export function createResourceGrant(payload) {
  return apiRequest("/enterprise/resource-grants", { method: "POST", body: JSON.stringify(payload) });
}

export function deleteResourceGrant(id) {
  return apiRequest(`/enterprise/resource-grants/${encodeURIComponent(id)}`, { method: "DELETE" });
}

export function fetchSkillResourceScopes(tenantId, skillId) {
  const query = new URLSearchParams({ tenantId, skillId });
  return apiRequest(`/enterprise/skill-resource-scopes?${query}`);
}

export function createSkillResourceScope(payload) {
  return apiRequest("/enterprise/skill-resource-scopes", { method: "POST", body: JSON.stringify(payload) });
}

export function deleteSkillResourceScope(id) {
  return apiRequest(`/enterprise/skill-resource-scopes/${encodeURIComponent(id)}`, { method: "DELETE" });
}

export function createPermission(payload) {
  return apiRequest("/enterprise/permissions", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function updatePermission(permissionId, payload) {
  return apiRequest(`/enterprise/permissions/${encodeURIComponent(permissionId)}`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function deletePermission(permissionId) {
  return apiRequest(`/enterprise/permissions/${encodeURIComponent(permissionId)}`, {
    method: "DELETE"
  });
}

export function fetchRoleAuthorization(roleId) {
  return apiRequest(`/enterprise/roles/${encodeURIComponent(roleId)}/authorization`);
}

export function saveRoleAuthorization(roleId, payload) {
  return apiRequest(`/enterprise/roles/${encodeURIComponent(roleId)}/authorization`, {
    method: "PUT",
    body: JSON.stringify(payload)
  });
}

export function changeRolePermissions(roleId, { added = [], removed = [] }) {
  return apiRequest(`/enterprise/roles/${encodeURIComponent(roleId)}/authorization`, {
    method: "POST",
    body: JSON.stringify({ added, removed }),
  });
}

export function syncEnterpriseOrgs(tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/enterprise/sync/orgs${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export function syncEnterpriseUsers(tenantId = "") {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  const query = params.toString();
  return apiRequest(`/enterprise/sync/users${query ? `?${query}` : ""}`, {
    method: "POST"
  });
}

export async function uploadSearchDocument(formData, options = {}) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}/search/documents/upload`, {
    method: "POST",
    headers: {
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}),
      ...(options.uploadRequestId ? { "X-Upload-Request-Id": options.uploadRequestId } : {})
    },
    body: formData,
    signal: options.signal
  });
  const payload = await readJsonSafely(response);
  notifyAuthRequiredIfNeeded(response, payload, "/search/documents/upload");
  if (!response.ok) {
    throw new Error(payload?.message || `请求失败：${response.status}`);
  }
  return unwrapApiPayload(payload, "/search/documents/upload");
}

export async function importSearchDocumentFromUrl(document, options = {}) {
  const session = getStoredAuthSession();
  const path = "/search/documents/import-url";
  const response = await fetch(`${API_BASE}${path}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}),
      ...(options.uploadRequestId ? { "X-Upload-Request-Id": options.uploadRequestId } : {})
    },
    body: JSON.stringify(document),
    signal: options.signal
  });
  const payload = await readJsonSafely(response);
  notifyAuthRequiredIfNeeded(response, payload, path);
  if (!response.ok) throw new Error(payload?.message || `请求失败：${response.status}`);
  return unwrapApiPayload(payload, path);
}

export async function uploadSearchDocuments(formData, options = {}) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}/search/documents/upload/batch`, {
    method: "POST",
    headers: {
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {}),
      ...(options.uploadRequestId ? { "X-Upload-Request-Id": options.uploadRequestId } : {})
    },
    body: formData,
    signal: options.signal
  });
  const payload = await readJsonSafely(response);
  notifyAuthRequiredIfNeeded(response, payload, "/search/documents/upload/batch");
  if (!response.ok) {
    throw new Error(payload?.message || `请求失败：${response.status}`);
  }
  return unwrapApiPayload(payload, "/search/documents/upload/batch");
}

export async function uploadSearchDocumentsInBatches(formData, files, options = {}) {
  const fileList = Array.from(files || []).filter(Boolean);
  if (!fileList.length) {
    return [];
  }
  const batches = createUploadBatches(
    fileList,
    options.maxFiles || BATCH_UPLOAD_MAX_FILES,
    options.maxBytes || BATCH_UPLOAD_MAX_BYTES
  );
  const uploaded = [];
  for (let index = 0; index < batches.length; index += 1) {
    const batchFormData = cloneFormDataWithoutFiles(formData);
    batches[index].forEach((file) => batchFormData.append("files", file));
    try {
      const result = await uploadSearchDocuments(batchFormData, options);
      uploaded.push(...(Array.isArray(result) ? result : [result]));
    } catch (error) {
      if (error?.name === "AbortError") {
        throw error;
      }
      throw new Error(`第 ${index + 1}/${batches.length} 批上传失败：${error.message || "上传失败"}`);
    }
  }
  return uploaded;
}

export function cancelSearchDocumentUpload(uploadRequestId) {
  const normalized = String(uploadRequestId || "").trim();
  if (!normalized) {
    return Promise.resolve(false);
  }
  return apiRequest(`/search/documents/upload/${encodeURIComponent(normalized)}/cancel`, {
    method: "POST"
  });
}

function createUploadBatches(files, maxFiles, maxBytes) {
  const batches = [];
  let batch = [];
  let batchBytes = 0;
  files.forEach((file) => {
    const fileBytes = Number(file?.size || 0);
    if (batch.length && (batch.length >= maxFiles || batchBytes + fileBytes > maxBytes)) {
      batches.push(batch);
      batch = [];
      batchBytes = 0;
    }
    batch.push(file);
    batchBytes += fileBytes;
  });
  if (batch.length) {
    batches.push(batch);
  }
  return batches;
}

function cloneFormDataWithoutFiles(formData) {
  const cloned = new FormData();
  for (const [key, value] of formData.entries()) {
    if (key !== "file" && key !== "files") {
      cloned.append(key, value);
    }
  }
  return cloned;
}

export async function uploadChatImage(formData) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}/images/upload`, {
    method: "POST",
    headers: {
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {})
    },
    body: formData
  });
  const payload = await readJsonSafely(response);
  notifyAuthRequiredIfNeeded(response, payload, "/images/upload");
  if (!response.ok) {
    throw new Error(payload?.message || `Request failed: ${response.status}`);
  }
  return unwrapApiPayload(payload, "/images/upload");
}

export function analyzeChatImage(payload) {
  return apiRequest("/images/analyze", {
    method: "POST",
    body: JSON.stringify(payload)
  });
}

export function fetchImageAnalysis(analysisId) {
  return apiRequest(`/images/analysis/${encodeURIComponent(analysisId)}`);
}

async function fetchEventStream(path, payload, handlers) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}${path}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json; charset=UTF-8",
      ...workspaceHeaders(payload.workspaceContext),
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {})
    },
    body: JSON.stringify(payload)
  });

  const contentType = response.headers.get("Content-Type") || "";
  if (!response.ok) {
    const errorPayload = await readJsonSafely(response);
    notifyAuthRequiredIfNeeded(response, errorPayload, path);
    throw new Error(errorPayload?.message || `请求失败：${response.status}`);
  }

  if (!contentType.includes("text/event-stream") || !response.body) {
    const directPayload = unwrapApiPayload(await readJsonSafely(response), path);
    handlers.direct?.(directPayload);
    handlers.done?.({ direct: true });
    return {
      type: "direct",
      data: directPayload
    };
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";
  const eventState = { ids: new Set(), lastSequence: 0 };

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop() || "";
    parts.forEach((part) => dispatchSseEvent(part, handlers, eventState));
  }

  if (buffer.trim()) {
    dispatchSseEvent(buffer, handlers, eventState);
  }

  return {
    type: "stream"
  };
}

async function fetchEventStreamGet(path, handlers = {}) {
  const session = getStoredAuthSession();
  const response = await fetch(`${API_BASE}${path}`, {
    method: "GET",
    signal: handlers.signal,
    headers: {
      Accept: "text/event-stream",
      ...(session?.token ? { Authorization: `Bearer ${session.token}` } : {})
    }
  });

  const contentType = response.headers.get("Content-Type") || "";
  if (!response.ok) {
    const errorPayload = await readJsonSafely(response);
    notifyAuthRequiredIfNeeded(response, errorPayload, path);
    throw new Error(errorPayload?.message || `璇锋眰澶辫触锛?{response.status}`);
  }

  if (!contentType.includes("text/event-stream") || !response.body) {
    const directPayload = unwrapApiPayload(await readJsonSafely(response), path);
    handlers.direct?.(directPayload);
    handlers.done?.({ direct: true });
    return {
      type: "direct",
      data: directPayload
    };
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";
  const eventState = { ids: new Set(), lastSequence: 0 };

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop() || "";
    parts.forEach((part) => dispatchSseEvent(part, handlers, eventState));
  }

  if (buffer.trim()) {
    dispatchSseEvent(buffer, handlers, eventState);
  }

  return {
    type: "stream"
  };
}

async function readJsonSafely(response) {
  try {
    return await response.json();
  } catch (error) {
    return null;
  }
}

function isAuthFailure(response, payload) {
  const status = response?.status || Number(payload?.status || payload?.code || 0);
  const message = String(payload?.message || payload?.error || "");
  return status === 401 || payload?.code === 401 || message.includes("请先登录");
}

function userFacingApiErrorMessage(response, payload) {
  const message = String(payload?.message || payload?.error || "");
  if (isAuthFailure(response, payload)) {
    return message || "请先登录";
  }
  if (isInfrastructureFailure(message)) {
    return "服务暂不可用，请稍后重试";
  }
  return "";
}

function isInfrastructureFailure(message) {
  const normalized = String(message || "").toLowerCase();
  return [
    "could not open jpa entitymanager",
    "entitymanager",
    "jdbc",
    "hikaripool",
    "connection is not available",
    "dataaccessresourcefailure",
    "sqltransientconnection"
  ].some((keyword) => normalized.includes(keyword));
}

function notifyAuthRequiredIfNeeded(response, payload, path = "", requestToken) {
  if (!isAuthFailure(response, payload) || ["/enterprise/auth/login", "/enterprise/auth/external", "/enterprise/auth/oidc/start", "/enterprise/auth/oidc/finish", "/enterprise/auth/options", "/open-pages/session", "/open-pages/logout"].includes(path)) {
    return;
  }
  // An old in-flight request must never clear a newer login session.
  if (arguments.length >= 4 && requestToken !== getStoredAuthSession()?.token) return;
  clearAuthSession();
  const now = Date.now();
  if (now - lastAuthRequiredEventAt < 500) {
    return;
  }
  lastAuthRequiredEventAt = now;
  if (typeof window !== "undefined") {
    window.dispatchEvent(
      new CustomEvent(AUTH_REQUIRED_EVENT, {
        detail: {
          path,
          status: response?.status || payload?.code || 401,
          message: payload?.message || "请先登录"
        }
      })
    );
  }
}

function unwrapApiPayload(payload, path = "", requestToken) {
  if (payload && typeof payload === "object" && "code" in payload) {
    if (payload.code !== 200) {
      if (arguments.length >= 3) notifyAuthRequiredIfNeeded(null, payload, path, requestToken);
      else notifyAuthRequiredIfNeeded(null, payload, path);
      const userMessage = userFacingApiErrorMessage(null, payload);
      if (userMessage) {
        throw new Error(userMessage);
      }
      throw new Error(payload.message || "服务端返回异常");
    }
    return payload.data;
  }
  return payload;
}

function dispatchSseEvent(chunk, handlers, state = { ids: new Set(), lastSequence: 0 }) {
  const lines = chunk.split(/\r?\n/);
  const event = lines.find((line) => line.startsWith("event:"))?.slice(6).trim() || "message";
  const eventId = lines.find((line) => line.startsWith("id:"))?.slice(3).trim() || "";
  const data = lines
    .filter((line) => line.startsWith("data:"))
    .map((line) => line.slice(5).trim())
    .join("\n");

  let payload = data;
  try {
    payload = JSON.parse(data);
  } catch (error) {
    payload = data;
  }

  const sequence = Number(payload?.sequence ?? payload?.cursor ?? eventId ?? 0);
  if (eventId && state.ids.has(eventId)) return;
  if (event === "event" && Number.isFinite(sequence) && sequence > 0
    && sequence <= state.lastSequence) return;
  if (eventId) state.ids.add(eventId);
  if (Number.isFinite(sequence) && sequence > 0) {
    state.lastSequence = Math.max(state.lastSequence, sequence);
  }
  const invoke = (handler, value) => {
    if (typeof handler !== "function") return;
    try {
      handler(value);
    } catch (error) {
      try {
        handlers.handlerError?.({ event, eventId, error });
      } catch (ignored) {
        // Event handler diagnostics must not terminate transport processing.
      }
    }
  };
  invoke(handlers[event], payload);
  invoke(handlers.message, { event, eventId, data: payload });
}
