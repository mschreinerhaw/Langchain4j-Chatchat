import { nextTick } from "vue";
import { ChevronDown, MoreHorizontal, Pencil, RefreshCw, Trash2 } from "@lucide/vue";
import {
  createDomainSkill, createDomainSkillCategory, deleteDomainSkill, deleteDomainSkillCategory, fetchDomainSkills,
  fetchDomainSkillImportTask, getStoredAuthSession, fetchMcpSkillSources, createMcpSkillSource,
  updateMcpSkillSource, syncMcpSkillSource, deleteMcpSkillSource,
  importDomainSkill, importDomainSkillFromUrl, importDomainSkillDirectory, publishDomainSkill, recallDomainSkill, reindexDomainSkill,
  reindexDomainSkillCategory, renameDomainSkillCategory, updateDomainSkill, fetchSkillPublicationOptions
} from "../../services/api.js";
import { formatDateTime } from "../utils/uiFormatters.js";
import "../../styles/pages/domain-skills.css";

const starter = `# 领域技能名称

## 适用场景

说明该技能适合解决的问题和使用边界。

## 工作步骤

1. 明确输入和目标。
2. 按领域规则分析并验证。
3. 输出结论、依据和风险提示。`;

const emptyForm = () => ({ id: "", name: "", category: "", description: "", markdownContent: starter, runtimeCompilationEnabled: true, nativeSourceId: "" });
const emptyMcpSource = () => ({ id: "", name: "", endpoint: "", authorization: "", defaultCategory: "MCP Skills", allowPrivateNetwork: false, enabled: true });
const editorStateKey = (form = {}) => JSON.stringify({
  id: form.id || "", name: form.name || "", category: form.category || "",
  description: form.description || "", markdownContent: form.markdownContent || "", runtimeCompilationEnabled: form.runtimeCompilationEnabled !== false
});
const importStateKey = (state = {}) => JSON.stringify({
  mode: state.importMode || "file", name: state.importName || "", category: state.importCategory || "",
  url: state.importUrl || "", fileName: state.importFile?.name || "", fileSize: state.importFile?.size || 0,
  fileModified: state.importFile?.lastModified || 0, httpMethod: state.importHttpMethod || "GET",
  queryParams: state.importQueryParams || "", headers: state.importHeaders || "",
  requestBody: state.importRequestBody || "", allowPrivateNetwork: Boolean(state.importAllowPrivateNetwork),
  kind: state.importSkillKind, compile: state.importCompilationEnabled,
  directory: (state.importFiles || []).map(f => [f.webkitRelativePath, f.size, f.lastModified])
});

const parseRequestMap = (value, label) => {
  if (!String(value || "").trim()) return {};
  let parsed;
  try { parsed = JSON.parse(value); }
  catch { throw new Error(`${label}必须是有效的 JSON 对象`); }
  if (!parsed || Array.isArray(parsed) || typeof parsed !== "object") {
    throw new Error(`${label}必须是 JSON 对象`);
  }
  return Object.fromEntries(Object.entries(parsed).map(([key, item]) => {
    if (item !== null && typeof item === "object") throw new Error(`${label}的值只能是字符串、数字或布尔值`);
    return [key, item == null ? "" : String(item)];
  }));
};

export default {
  name: "DomainSkillsView",
  components: { ChevronDown, MoreHorizontal, Pencil, RefreshCw, Trash2 },
  data: () => ({
    loading: true, refreshing: false, initialLoadComplete: false,
    busy: false, error: "", message: "", skills: [], builtinSkills: [], builtinDetail: null, categories: [],
    builtinCategorySelected: false,
    publishOpen: false, publishLoading: false, publishError: "", publishTarget: null,
    publishEngines: [], publishBinding: { engine: "CLINE_NATIVE" },
    quota: { maximum: 5, published: 0, remaining: 5, source: "DEFAULT", limited: true, licenseValid: true },
    filters: { keyword: "", category: "", status: "", page: 0, pageSize: 12 },
    total: 0, skillCount: 0, totalPages: 0, editorOpen: false, importOpen: false, form: emptyForm(),
    importMode: "file", importFile: null, importUrl: "", importName: "", importCategory: "",
    importSkillKind: "NATIVE", importCompilationEnabled: false, importFiles: [], importDirectory: false,
    importAdvancedOpen: false, importHttpMethod: "GET", importQueryParams: "", importHeaders: "",
    importRequestBody: "", importAllowPrivateNetwork: false, categoryDialogOpen: false,
    newCategoryName: "", categorySaving: false, categoryError: "", categoryDialogMode: "create",
    editingCategoryId: "", editingCategoryOriginalName: "", categoryMenuId: "", skillMenuId: "", publicationLimitOpen: false,
    publicationLimit: { maximum: 5, published: 5, skillName: "" }, editorMessage: "", importMessage: "",
    editorSnapshot: "", importSnapshot: "", importTask: null, importPollTimer: null,
    mcpSourcesOpen: false, mcpSourceEditorOpen: false, mcpSourcesLoading: false, mcpSources: [],
    mcpSourceForm: emptyMcpSource(), mcpSyncingId: "", mcpSourceSaving: false,
    noticeTimers: { message: null, error: null },
    confirmDialog: { open: false, kind: "", title: "", message: "", confirmLabel: "确定", danger: false, skill: null, category: null }
  }),
  computed: {
    visibleBuiltinSkills() {
      if (!this.builtinCategorySelected) return [];
      const keyword = String(this.filters.keyword || "").trim().toLowerCase();
      return this.builtinSkills.filter(skill =>
        (!this.filters.status || (this.filters.status === "PUBLISHED" && skill.enabled !== false))
        && (!keyword || [skill.displayName, skill.descriptionZh, skill.name, skill.id, skill.source]
          .join(" ").toLowerCase().includes(keyword)));
    },
    isAdmin() {
      const session = getStoredAuthSession() || {};
      const permissionCodes = session.user?.permissionCodes || session.permissionCodes;
      return Array.isArray(permissionCodes)
        && permissionCodes.includes("capability:data-science");
    },
    categoryOptions() {
      return this.categories.map((category) => typeof category === "string"
        ? { id: "", name: category, count: 0, manageable: false }
        : { id: category?.id || "", name: category?.name || "", count: Number(category?.count || 0), manageable: Boolean(category?.manageable) })
        .filter((category) => category.name);
    },
    importTaskRunning() { return ["QUEUED", "RUNNING"].includes(this.importTask?.status); }
  },
  watch: {
    message(value) { this.scheduleNoticeDismiss("message", value, 3200); },
    error(value) { this.scheduleNoticeDismiss("error", value, 6000); }
  },
  mounted() { this.load(); },
  beforeUnmount() {
    if (this.importPollTimer) clearTimeout(this.importPollTimer);
    Object.values(this.noticeTimers || {}).forEach((timer) => { if (timer) clearTimeout(timer); });
  },
  methods: {
    nativeInfo(skill) { try { return JSON.parse(skill.nativeMetadataJson || "{}"); } catch { return {}; } },
    compilationLabel(skill) { return skill.runtimeCompilationEnabled === false ? "系统编译关闭" : ({ SUCCEEDED: "系统编译成功", FAILED: "系统编译失败", DISABLED: "待系统编译" })[skill.compilationStatus] || "沿用原编译行为"; },
    changeImportKind() { this.importCompilationEnabled = this.importSkillKind === "RUNTIME"; this.importFiles = []; this.importDirectory = false; },
    chooseDirectory(event) { this.importFiles = [...(event.target.files || [])]; this.importMessage = ""; },
    engineLabel(engine) { return ({ CLINE_NATIVE: "Cline", GOOGLE_ADK_NATIVE: "Google ADK（原生 Skills）", LANGCHAIN4J: "LangChain4j", OPENAI_COMPATIBLE: "OpenAI 兼容运行时" })[engine] || engine; },
    async openPublish(skill) {
      this.publishTarget = skill; this.publishOpen = true; this.publishLoading = true; this.publishError = "";
      this.publishEngines = [];
      this.publishBinding = { engine: "CLINE_NATIVE" };
      try {
        const options = await fetchSkillPublicationOptions();
        this.publishEngines = options.engines || [];
        if (this.publishEngines.length) {
          this.publishBinding.engine = this.publishEngines.includes(skill.executionEngine)
            ? skill.executionEngine : this.publishEngines[0];
        }
      } catch (error) { this.publishError = error?.message || "加载发布配置失败，请重试"; }
      finally { this.publishLoading = false; }
    },
    async confirmPublish() {
      if (this.busy || this.publishLoading || !this.publishTarget) return;
      if (!this.publishEngines.includes(this.publishBinding.engine)) {
        this.publishError = "请选择可用的执行引擎"; return;
      }
      await this.publishSkill(this.publishTarget, { ...this.publishBinding });
      if (this.publicationLimitOpen) this.publishOpen = false;
      else if (this.error) this.publishError = this.error;
      else this.publishOpen = false;
    },
    formatTime: formatDateTime,
    async openMcpSources() {
      this.mcpSourcesOpen = true;
      await this.loadMcpSources();
    },
    async loadMcpSources() {
      this.mcpSourcesLoading = true;
      this.error = "";
      try { this.mcpSources = await fetchMcpSkillSources() || []; }
      catch (error) { this.error = error.message || "MCP Skill 源加载失败"; }
      finally { this.mcpSourcesLoading = false; }
    },
    openMcpSourceEditor(source = null) {
      this.mcpSourceForm = source ? {
        id: source.id, name: source.name || "", endpoint: source.endpoint || "", authorization: "",
        defaultCategory: source.defaultCategory || "MCP Skills",
        allowPrivateNetwork: Boolean(source.allowPrivateNetwork), enabled: Boolean(source.enabled)
      } : emptyMcpSource();
      this.mcpSourceEditorOpen = true;
    },
    async saveMcpSource() {
      if (!this.mcpSourceForm.name.trim() || !this.mcpSourceForm.endpoint.trim() || !this.mcpSourceForm.defaultCategory.trim()) return;
      this.mcpSourceSaving = true;
      this.error = "";
      try {
        const payload = { ...this.mcpSourceForm };
        if (payload.id) await updateMcpSkillSource(payload.id, payload);
        else await createMcpSkillSource(payload);
        this.mcpSourceEditorOpen = false;
        this.message = payload.id ? "MCP Skill 源已更新" : "MCP Skill 源已创建，可开始发现同步";
        await this.loadMcpSources();
      } catch (error) { this.error = error.message || "MCP Skill 源保存失败"; }
      finally { this.mcpSourceSaving = false; }
    },
    async synchronizeMcpSource(source) {
      this.mcpSyncingId = source.id;
      this.error = "";
      try {
        const result = await syncMcpSkillSource(source.id);
        this.message = `同步完成：发现 ${result?.discovered || 0}，新增 ${result?.created || 0}，更新 ${result?.updated || 0}，跳过 ${result?.skipped || 0}`;
        await Promise.all([this.loadMcpSources(), this.load(true, { silent: true })]);
      } catch (error) { this.error = error.message || "MCP Skill 同步失败"; }
      finally { this.mcpSyncingId = ""; }
    },
    async removeMcpSource(source) {
      if (!window.confirm(`确定删除 MCP Skill 源“${source.name}”吗？已发布技能需先回收。`)) return;
      this.error = "";
      try {
        await deleteMcpSkillSource(source.id);
        this.message = "MCP Skill 源已删除";
        await this.loadMcpSources();
      } catch (error) { this.error = error.message || "MCP Skill 源删除失败"; }
    },
    async load(resetPage = false, options = {}) {
      if (resetPage) this.filters.page = 0;
      const silent = Boolean(options?.silent);
      const initialLoad = !this.initialLoadComplete;
      const showRefreshing = !initialLoad && !silent;
      if (initialLoad) this.loading = true;
      if (showRefreshing) this.refreshing = true;
      this.error = "";
      try {
        const payload = await fetchDomainSkills(this.filters);
        this.skills = Array.isArray(payload?.skills) ? payload.skills : [];
        this.builtinSkills = Array.isArray(payload?.builtinSkills) ? payload.builtinSkills : [];
        this.categories = Array.isArray(payload?.categories) ? payload.categories : [];
        this.quota = payload?.quota || this.quota;
        this.total = Number(payload?.total || 0); this.skillCount = Number(payload?.skillCount ?? payload?.total ?? 0);
        this.totalPages = Number(payload?.totalPages || 0);
      } catch (error) { this.error = error.message || "领域技能加载失败"; }
      finally {
        if (initialLoad) {
          this.loading = false;
          this.initialLoadComplete = true;
        }
        if (showRefreshing) this.refreshing = false;
      }
    },
    scheduleNoticeDismiss(kind, value, delay) {
      if (!this.noticeTimers) this.noticeTimers = { message: null, error: null };
      if (this.noticeTimers[kind]) clearTimeout(this.noticeTimers[kind]);
      this.noticeTimers[kind] = null;
      if (!value) return;
      this.noticeTimers[kind] = setTimeout(() => {
        if (this[kind] === value) this[kind] = "";
        this.noticeTimers[kind] = null;
      }, delay);
    },
    dismissNotice(kind) {
      if (kind !== "message" && kind !== "error") return;
      this[kind] = "";
      if (this.noticeTimers?.[kind]) clearTimeout(this.noticeTimers[kind]);
      if (this.noticeTimers) this.noticeTimers[kind] = null;
    },
    openCreate() {
      this.form = { ...emptyForm(), category: this.filters.category || this.categoryOptions[0]?.name || "" };
      this.editorSnapshot = editorStateKey(this.form);
      this.editorOpen = true;
      this.editorMessage = "";
      this.error = "";
    },
    openImport() {
      if (this.importTaskRunning) { this.importOpen = true; return; }
      this.importCategory = this.filters.category || this.categoryOptions[0]?.name || "";
      this.importMode = "file";
      this.importFile = null;
      this.importFiles = []; this.importDirectory = false; this.importSkillKind = "NATIVE"; this.importCompilationEnabled = false;
      this.importUrl = "";
      this.importName = "";
      this.importAdvancedOpen = false;
      this.importHttpMethod = "GET";
      this.importQueryParams = "";
      this.importHeaders = "";
      this.importRequestBody = "";
      this.importAllowPrivateNetwork = false;
      this.importSnapshot = importStateKey(this);
      this.importOpen = true;
      this.importMessage = "";
      this.importTask = null;
      this.error = "";
    },
    async selectCategory(category) {
      this.builtinCategorySelected = false;
      this.categoryMenuId = "";
      this.skillMenuId = "";
      this.filters.category = category;
      await this.load(true);
    },
    selectBuiltinCategory() {
      this.builtinCategorySelected = true;
      this.filters.category = "";
      this.filters.page = 0;
      this.categoryMenuId = "";
      this.skillMenuId = "";
    },
    async openCategoryDialog() {
      this.categoryDialogMode = "create";
      this.editingCategoryId = "";
      this.editingCategoryOriginalName = "";
      this.newCategoryName = "";
      this.categoryDialogOpen = true;
      this.categoryError = "";
      this.error = "";
      this.message = "";
      await nextTick();
      this.$refs.categoryNameInput?.focus();
    },
    closeCategoryDialog() {
      if (this.categorySaving) return;
      this.categoryDialogOpen = false;
      this.newCategoryName = "";
      this.categoryError = "";
    },
    async openRenameCategory(category) {
      this.categoryMenuId = "";
      this.categoryDialogMode = "rename";
      this.editingCategoryId = category.id;
      this.editingCategoryOriginalName = category.name;
      this.newCategoryName = category.name;
      this.categoryDialogOpen = true;
      this.categoryError = "";
      this.error = "";
      await nextTick();
      this.$refs.categoryNameInput?.focus();
      this.$refs.categoryNameInput?.select();
    },
    async saveCategory() {
      const name = this.newCategoryName.trim();
      if (!name) {
        this.categoryError = "请输入分类名称";
        this.$refs.categoryNameInput?.focus();
        return;
      }
      this.categorySaving = true;
      this.categoryError = "";
      try {
        const saved = this.categoryDialogMode === "rename"
          ? await renameDomainSkillCategory(this.editingCategoryId, name)
          : await createDomainSkillCategory(name);
        const categoryName = saved?.name || name;
        this.categoryDialogOpen = false;
        this.newCategoryName = "";
        if (this.categoryDialogMode !== "rename" || this.filters.category === this.editingCategoryOriginalName) {
          this.filters.category = categoryName;
          this.builtinCategorySelected = false;
        }
        this.message = this.categoryDialogMode === "rename"
          ? `分类已重命名为“${categoryName}”`
          : `分类“${categoryName}”已创建`;
        this.scheduleNoticeDismiss?.("message", this.message, 3200);
        await this.load(true);
      } catch (error) {
        this.categoryError = error.message || "分类创建失败";
      } finally {
        this.categorySaving = false;
      }
    },
    toggleCategoryMenu(category) {
      const key = category.id || category.name;
      this.skillMenuId = "";
      this.categoryMenuId = this.categoryMenuId === key ? "" : key;
    },
    toggleSkillMenu(skill) {
      const key = skill?.id || "";
      this.categoryMenuId = "";
      this.skillMenuId = this.skillMenuId === key ? "" : key;
    },
    requestDeleteCategory(category) {
      this.categoryMenuId = "";
      this.openConfirmDialog("delete-category", "删除技能分类？",
        category.count > 0
          ? `分类“${category.name}”下还有 ${category.count} 个技能，请先移动或删除这些技能。`
          : `确定删除空分类“${category.name}”吗？`,
        category.count > 0 ? "我知道了" : "删除", category.count === 0, null, category);
    },
    openEdit(skill) { this.form = { id: skill.id, name: skill.name || "", category: skill.category || "", description: skill.description || "", markdownContent: skill.markdownContent || "", nativeSourceId: skill.nativeSourceId || "", runtimeCompilationEnabled: skill.runtimeCompilationEnabled !== false }; this.editorSnapshot = editorStateKey(this.form); this.editorMessage = ""; this.editorOpen = true; },
    async save() {
      if (!this.form.name.trim() || !this.form.category.trim() || !this.form.markdownContent.trim()) return;
      await this.perform(async () => {
        const saved = this.form.id
          ? await updateDomainSkill(this.form.id, this.form)
          : await createDomainSkill(this.form);
        if (saved?.id) this.form.id = saved.id;
        this.editorSnapshot = editorStateKey(this.form);
        this.editorMessage = saved?.status === "PUBLISHED" && !saved.publicationDirty
          ? "领域技能内容已更新并生效"
          : "领域技能草稿已保存";
        await this.load(false, { silent: true });
      }, "领域技能保存失败");
    },
    chooseImport(event) { this.importFile = event.target.files?.[0] || null; this.importMessage = ""; },
    async importSkill() {
      const category = this.importCategory.trim();
      const url = this.importUrl.trim();
      if (!category || (this.importMode === "file" ? this.importDirectory ? !this.importFiles.length : !this.importFile : !url)) return;
      let request = {};
      if (this.importMode === "url") {
        try {
          const method = this.importHttpMethod || "GET";
          request = {
            method,
            queryParams: parseRequestMap(this.importQueryParams, "Query 参数"),
            headers: parseRequestMap(this.importHeaders, "请求头"),
            body: method === "GET" ? "" : (this.importRequestBody || ""),
            allowPrivateNetwork: Boolean(this.importAllowPrivateNetwork)
          };
        } catch (error) {
          this.error = error.message;
          this.importAdvancedOpen = true;
          return;
        }
      }
      this.busy = true;
      this.error = "";
      try {
        let task;
        const options = { skillKind: this.importSkillKind || "NATIVE", runtimeCompilationEnabled: Boolean(this.importCompilationEnabled) };
        if (this.importMode === "url") {
          task = await importDomainSkillFromUrl(url, this.importName.trim(), category, request, options);
        } else if (this.importDirectory) {
          task = await importDomainSkillDirectory(this.importFiles, this.importName.trim(), category, options.runtimeCompilationEnabled);
        } else {
          task = await importDomainSkill(this.importFile, this.importName.trim(), category, options);
        }
        this.importTask = task;
        this.importMessage = "已提交后台处理，可以关闭弹窗继续使用其他功能。";
        this.pollImportTask(task?.taskId);
      } catch (error) {
        this.error = error.message || "技能包导入提交失败";
      } finally {
        this.busy = false;
      }
    },
    async pollImportTask(taskId) {
      if (!taskId) return;
      if (this.importPollTimer) clearTimeout(this.importPollTimer);
      try {
        const task = await fetchDomainSkillImportTask(taskId);
        if (this.importTask?.taskId !== taskId) return;
        this.importTask = task;
        if (task.status === "SUCCEEDED") {
          this.importFile = null; this.importFiles = []; this.importUrl = ""; this.importName = "";
          this.importHttpMethod = "GET"; this.importQueryParams = ""; this.importHeaders = "";
          this.importRequestBody = ""; this.importAllowPrivateNetwork = false; this.importAdvancedOpen = false;
          if (this.$refs?.importFileInput) this.$refs.importFileInput.value = "";
          this.importSnapshot = importStateKey(this);
          this.importMessage = "技能包已在后台导入为草稿，可以继续导入其他技能。";
          await this.load(true);
          return;
        }
        if (task.status === "FAILED") {
          this.error = task.errorMessage || "技能包后台导入失败";
          return;
        }
        this.importPollTimer = setTimeout(() => this.pollImportTask(taskId), 1200);
      } catch (error) {
        if (this.importTask?.taskId !== taskId) return;
        this.importMessage = "后台任务仍在运行，状态连接暂时中断，正在重试。";
        this.importPollTimer = setTimeout(() => this.pollImportTask(taskId), 2500);
      }
    },
    requestCloseEditor() {
      if (this.busy) return;
      if (editorStateKey(this.form) !== this.editorSnapshot) {
        this.openConfirmDialog("editor", "放弃未保存的修改？", "当前技能内容尚未保存，关闭后修改将无法恢复。", "放弃修改", true);
        return;
      }
      this.editorOpen = false;
    },
    requestCloseImport() {
      if (this.busy) return;
      if (this.importTaskRunning) { this.importOpen = false; return; }
      if (importStateKey(this) !== this.importSnapshot) {
        this.openConfirmDialog("import", "放弃当前导入？", "已填写的导入内容尚未提交，关闭后需要重新选择或填写。", "放弃导入", true);
        return;
      }
      this.importOpen = false;
    },
    openConfirmDialog(kind, title, message, confirmLabel = "确定", danger = false, skill = null, category = null) {
      this.confirmDialog = { open: true, kind, title, message, confirmLabel, danger, skill, category };
    },
    closeConfirmDialog() {
      this.confirmDialog = { open: false, kind: "", title: "", message: "", confirmLabel: "确定", danger: false, skill: null, category: null };
    },
    async confirmPendingAction() {
      const { kind, skill, category } = this.confirmDialog;
      this.closeConfirmDialog();
      if (kind === "editor") this.editorOpen = false;
      if (kind === "import") this.importOpen = false;
      if (kind === "delete" && skill) {
        await this.perform(async () => {
          await deleteDomainSkill(skill.id);
          this.skills = this.skills.filter((item) => item.id !== skill.id);
          this.total = Math.max(0, this.total - 1);
          this.skillCount = Math.max(0, this.skillCount - 1);
          this.message = "领域技能已删除";
          this.scheduleNoticeDismiss?.("message", this.message, 3200);
          await this.load(false, { silent: true });
        }, "领域技能删除失败");
      }
      if (kind === "delete-category" && category?.count > 0) return;
      if (kind === "delete-category" && category) {
        await this.perform(async () => {
          await deleteDomainSkillCategory(category.id);
          if (this.filters.category === category.name) this.filters.category = "";
          this.message = `分类“${category.name}”已删除`;
          this.scheduleNoticeDismiss?.("message", this.message, 3200);
          await this.load(true);
        }, "技能分类删除失败");
      }
    },
    async publishSkill(skill, binding) {
      this.busy = true; this.error = ""; this.message = "";
      try {
        const value = binding ? await publishDomainSkill(skill.id, binding) : await publishDomainSkill(skill.id);
        this.message = `“${value.name}”已发布到领域技能索引`;
        this.scheduleNoticeDismiss?.("message", this.message, 3200);
        await this.load(false, { silent: true });
      } catch (error) {
        if (String(error?.message || "").includes("SKILL_LICENSE_LIMIT_EXCEEDED")) {
          this.publicationLimit = {
            maximum: Number(this.quota?.maximum || 5),
            published: Number(this.quota?.published || this.quota?.maximum || 5),
            skillName: skill?.name || ""
          };
          this.publicationLimitOpen = true;
        } else {
          this.error = error?.message || "领域技能发布失败";
        }
      } finally {
        this.busy = false;
      }
    },
    closePublicationLimit() { this.publicationLimitOpen = false; },
    async viewPublishedSkills() {
      this.publicationLimitOpen = false;
      this.filters.status = "PUBLISHED";
      await this.load(true);
    },
    async recallSkill(skill) { await this.perform(async () => { await recallDomainSkill(skill.id); this.message = `“${skill.name}”已回收，Agent 将不再加载该技能`; this.scheduleNoticeDismiss?.("message", this.message, 3200); await this.load(false, { silent: true }); }, "领域技能回收失败"); },
    async reindexSkill(skill) {
      await this.perform(async () => {
        await reindexDomainSkill(skill.id);
        this.message = `“${skill.name}”索引已重建`;
        this.scheduleNoticeDismiss?.("message", this.message, 3200);
      }, "领域技能索引重建失败");
    },
    async reindexCategory(category) {
      await this.perform(async () => {
        const result = await reindexDomainSkillCategory(category.name);
        this.message = `分类“${category.name}”索引重建完成：成功 ${result?.reindexed || 0}，跳过 ${result?.skipped || 0}，失败 ${result?.failed || 0}`;
        this.scheduleNoticeDismiss?.("message", this.message, 3200);
      }, "分类索引重建失败");
    },
    async removeSkill(skill) {
      this.skillMenuId = "";
      this.openConfirmDialog("delete", "删除领域技能？", `确定删除“${skill.name}”吗？删除后无法恢复。`, "删除", true, skill);
    },
    async perform(action, fallback) { this.busy = true; this.error = ""; try { await action(); } catch (error) { this.error = error.message || fallback; } finally { this.busy = false; } },
    go(page) { if (page >= 0 && page < this.totalPages) { this.filters.page = page; this.load(); } }
  }
};
