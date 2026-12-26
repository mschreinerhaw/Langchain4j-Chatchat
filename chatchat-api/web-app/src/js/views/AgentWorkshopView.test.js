import { beforeEach, describe, expect, it, vi } from "vitest";
import { readFileSync } from "node:fs";
import { parse as parseVueTemplate } from "@vue/compiler-dom";

const { downloadPublishedAgentGuide, authSession } =
  vi.hoisted(() => ({
    downloadPublishedAgentGuide: vi.fn(),
    authSession: { current: null },
  }));

vi.mock("../../services/api.js", () => ({
  createWorkshopAgent: vi.fn(),
  deleteWorkshopAgent: vi.fn(),
  fetchAgentWorkshop: vi.fn(),
  fetchAgentResourceOptions: vi.fn().mockResolvedValue([]),
  fetchSkills: vi.fn(),
  downloadPublishedAgentGuide,
  getStoredAuthSession: vi.fn(() => authSession.current),
  publishWorkshopAgent: vi.fn(),
  recallWorkshopAgent: vi.fn(),
  setDefaultWorkshopAgent: vi.fn(),
  updateWorkshopAgent: vi.fn(),
}));

import AgentWorkshopView from "./AgentWorkshopView.js";

describe("AgentWorkshopView query service management", () => {
  it("drops legacy limits without changing the selected execution controls", () => {
    const legacy = {
      maxSteps: 1, costBudget: 10, latencyBudgetMs: 1000,
      max_steps: 1, cost_budget: 10, latency_budget_ms: 1000,
    };
    const config = AgentWorkshopView.methods.normalizeWorkflowConfig.call(
      { form: { id: "existing" } },
      { executionStrategy: { ...legacy, mode: "parallel", toolRetryAttempts: 2 } },
      []
    );
    expect(config.executionStrategy).toMatchObject({ mode: "parallel", toolRetryAttempts: 2 });
    for (const key of Object.keys(legacy)) expect(config.executionStrategy).not.toHaveProperty(key);
  });

  it('round-trips independent resource toggles and strategy for role-chat configurations',()=>{
    const context=AgentWorkshopView.data();
    for(const [key,method] of Object.entries(AgentWorkshopView.methods))context[key]=method.bind(context);
    for(const [key,get] of Object.entries(AgentWorkshopView.computed))if(typeof get==='function')Object.defineProperty(context,key,{get:()=>get.call(context),configurable:true});
    context.openCreateDialog();
    expect(context.form.id).toMatch(/^agent_[0-9a-f]{24}$/);
    expect(context.form.workflowConfig.openCodeSubagentIds).toEqual([]);
    context.resourceOptions=[{id:'knowledge_documents'},{id:'financial_news'},{id:'financial_market'}];
    context.form=context.agentToForm({id:'research',name:'Research',defaultMode:'role_chat',workflowConfig:{openCodeSubagentIds:['reviewer'],resourceExploration:{
      resourcePermissions:[{resourceId:'financial_news',enabled:true,access:'read'},{resourceId:'financial_market',enabled:false,access:'read'}],selectionStrategy:'explicit_request'}}});
    expect(context.form.resourceIds).toEqual(['financial_news']);
    context.form.resourceIds.push('financial_market');let payload=context.formToPayload();
    expect(payload.workflowConfig.openCodeSubagentIds).toEqual(['reviewer']);
    expect(payload.workflowConfig.resourceExploration.selectionStrategy).toBe('explicit_request');
    expect(payload.workflowConfig.resourceExploration.resourcePermissions.filter(r=>r.enabled).map(r=>r.resourceId)).toEqual(['financial_news','financial_market']);
    context.form=context.agentToForm(payload);context.form.resourceIds=['financial_market'];payload=context.formToPayload();
    expect(payload.workflowConfig.resourceExploration.resourcePermissions.find(r=>r.resourceId==='financial_news').enabled).toBe(false);
    expect(context.agentToForm(payload).resourceIds).toEqual(['financial_market']);
  });
  it("retires legacy image toggles and excludes image assets from business selection", () => {
    const context = { form: { id: "agent-a" } };
    const a = AgentWorkshopView.methods.normalizeWorkflowConfig.call(context,
      { disabledBuiltinSkillIds: ["builtin:python-data-analysis"] }, []);
    const b = AgentWorkshopView.methods.normalizeWorkflowConfig.call({ form: { id: "agent-b" } }, {}, []);
    expect(a).not.toHaveProperty("disabledBuiltinSkillIds");
    expect(b).not.toHaveProperty("disabledBuiltinSkillIds");
    expect(AgentWorkshopView.computed.selectedDomainSkillIds.call({form:{boundDomainSkillIds:["builtin:python-data-analysis", "business-a", "builtin:python-code-development"]}})).toEqual(["business-a"]);
    const template=readFileSync(new URL("../../views/AgentWorkshopView.vue",import.meta.url),"utf8");
    expect(template).not.toMatch(/禁用内置|agent-builtin-skill|disabledBuiltinSkillIds/);
  });
  it("retains the local service editor and removes professional compute registration", () => {
    const template = readFileSync(new URL("../../views/AgentWorkshopView.vue", import.meta.url), "utf8");
    expect(() => parseVueTemplate(template)).not.toThrow();
    expect(template).toContain("新增Agent");
    expect(template).not.toMatch(/接入专有分析|联合分析|remoteDialogOpen|analyze-with-agent/);
    expect(AgentWorkshopView.methods.openCreateDialog).toBeTypeOf("function");
    expect(AgentWorkshopView.methods.openRemoteDialog).toBeUndefined();
  });

});

describe("AgentWorkshopView MCP Chinese aliases", () => {
  it('filters published tool choices by business classification instead of backend type',()=>{
    const rows=[{category:'客户服务',backendServiceTypes:['sql'],description:'查询客户'},{category:'数据核验',backendServiceTypes:['sql'],description:'检查差异'}];
    const filtered=AgentWorkshopView.computed.filteredMcpTools.call({toolSearchQuery:'',toolBackendServiceTypeFilter:'all',toolBusinessCategoryFilter:'客户服务',normalizedMcpTools:rows,toolSearchText:()=>''});
    expect(filtered).toEqual([rows[0]]);
  });
  it("keeps the English tool identity while exposing the Chinese alias for search and hover", () => {
    const tools = AgentWorkshopView.computed.normalizedMcpTools.call({
      registeredMcpTools: [
        { localToolName: "mcp_demo_search", remoteToolName: "search", chineseAlias: "检索资料" },
      ],
    });
    expect(tools[0]).toMatchObject({
      localToolName: "mcp_demo_search",
      remoteToolName: "search",
      chineseAlias: "检索资料",
    });
    expect(AgentWorkshopView.methods.toolSearchText.call({}, tools[0])).toContain("检索资料");
    expect(AgentWorkshopView.methods.applicabilityTooltip.call({}, tools[0])).toContain(
      "英文名称：search"
    );
  });
});

describe("AgentWorkshopView published Agent curl access", () => {
  beforeEach(() => {
    authSession.current = null;
    downloadPublishedAgentGuide.mockReset();
  });

  it("downloads the same Markdown guide rendered in the API dialog", () => {
    const markdown = "# Agent API";
    const context = { curlExample: { agentId: "finance-agent", markdown }, downloadFile: vi.fn() };
    AgentWorkshopView.methods.downloadCurlGuide.call(context);
    expect(downloadPublishedAgentGuide).not.toHaveBeenCalled();
    expect(context.downloadFile).toHaveBeenCalledWith("finance-agent-api.md", markdown, "text/markdown; charset=UTF-8");
  });

  it("shows the API action only with the persisted registry permission", () => {
    authSession.current = {
      user: { username: "operator", permissionCodes: ["system:agent-registry:manage"] },
    };
    expect(AgentWorkshopView.computed.isPlatformAdmin()).toBe(true);

    authSession.current = { user: { username: "admin", permissionCodes: [] } };
    expect(AgentWorkshopView.computed.isPlatformAdmin()).toBe(false);
  });

  it("loads and renders the per-endpoint guide for the selected published Agent", async () => {
    const markdown = "## Status\n\n| Field | Type |\n| --- | --- |\n| terminal | boolean |\n\n<script>alert(1)</script>";
    downloadPublishedAgentGuide.mockResolvedValue(markdown);
    const context = { isPlatformAdmin: true };

    await AgentWorkshopView.methods.openCurlExample.call(context, {
      id: "finance-agent",
      name: "Finance",
      marketStatus: "published",
    });

    expect(downloadPublishedAgentGuide).toHaveBeenCalledWith("finance-agent");
    expect(context.curlExampleOpen).toBe(true);
    expect(context.curlExampleLoading).toBe(false);
    expect(context.curlExample).toEqual({ agentId: "finance-agent", agentName: "Finance", markdown });
    const html = AgentWorkshopView.computed.curlGuideHtml.call(context);
    expect(html).toContain("<h2>Status</h2>", "<table>", "<td>boolean</td>");
    expect(html).not.toContain("<script>");
  });

  it("shows a guide loading error and leaves no document to download", async () => {
    downloadPublishedAgentGuide.mockRejectedValue(new Error("HTTP 403"));
    const context = { isPlatformAdmin: true };
    await AgentWorkshopView.methods.openCurlExample.call(context, {
      id: "finance-agent", marketStatus: "published",
    });
    expect(context.curlExampleError).toBe("HTTP 403");
    expect(context.curlExampleLoading).toBe(false);
    expect(context.curlExample).toBeNull();
  });
});

describe("AgentWorkshopView knowledge document selection", () => {
  it("counts published domain skills as bound knowledge resources", () => {
    const label = AgentWorkshopView.methods.documentCountLabel({
      boundDocumentIds: ["doc-1"],
      boundDomainSkillIds: ["skill-risk"],
    });

    expect(label).toBe("2 个");
  });

  it("filters existing documents by keyword, category and type", () => {
    const context = {
      documents: [
        {
          docId: "doc-options",
          title: "股票期权业务指南",
          category: "两融业务人员",
          documentType: "PDF",
          lifecycleStatus: "INDEXED",
          tags: ["期权"],
        },
        {
          docId: "doc-risk",
          title: "客户风险制度",
          category: "风险管理",
          documentType: "DOCX",
          lifecycleStatus: "INDEXED",
        },
      ],
      selectedDocumentIds: [],
      documentSearchQuery: "期权",
      documentCategoryFilter: "两融业务人员",
      documentTypeFilter: "PDF",
      documentSearchText: AgentWorkshopView.methods.documentSearchText,
    };
    context.normalizedDocuments = AgentWorkshopView.computed.normalizedDocuments.call(context);
    context.normalizedKnowledgeDocuments =
      AgentWorkshopView.computed.normalizedKnowledgeDocuments.call(context);

    const result = AgentWorkshopView.computed.filteredDocuments.call(context);

    expect(result.map((document) => document.docId)).toEqual(["doc-options"]);
  });

  it("adds and removes a bound document without affecting runtime mode", () => {
    const context = {
      form: { defaultMode: "role_chat", boundDocumentIds: [] },
    };
    Object.defineProperty(context, "selectedDocumentIds", {
      get: () => AgentWorkshopView.computed.selectedDocumentIds.call(context),
    });

    AgentWorkshopView.methods.toggleDocument.call(context, "doc-options");
    expect(context.form.boundDocumentIds).toEqual(["doc-options"]);
    expect(context.form.defaultMode).toBe("role_chat");

    AgentWorkshopView.methods.toggleDocument.call(context, "doc-options");
    expect(context.form.boundDocumentIds).toEqual([]);
  });

  it("paginates large document catalogs and supports selecting the current page", () => {
    const context = {
      normalizedKnowledgeDocuments: Array.from({ length: 105 }, (_, index) => ({
        docId: `doc-${index + 1}`,
        title: `文档 ${index + 1}`,
        resourceKind: "knowledge_document",
        lifecycleStatus: "INDEXED",
      })),
      documentSearchQuery: "",
      documentCategoryFilter: "all",
      documentTypeFilter: "all",
      documentPickerPage: 3,
      resourcePickerPageSize: 20,
      form: { boundDocumentIds: [] },
      documentSearchText: AgentWorkshopView.methods.documentSearchText,
      documentSelectable: AgentWorkshopView.methods.documentSelectable,
    };
    Object.defineProperty(context, "selectedDocumentIds", {
      get: () => AgentWorkshopView.computed.selectedDocumentIds.call(context),
    });
    context.filteredDocuments = AgentWorkshopView.computed.filteredDocuments.call(context);
    context.pagedDocuments = AgentWorkshopView.computed.pagedDocuments.call(context);

    expect(context.filteredDocuments).toHaveLength(105);
    expect(context.pagedDocuments[0].docId).toBe("doc-41");
    expect(AgentWorkshopView.computed.documentPickerPageCount.call(context)).toBe(6);

    AgentWorkshopView.methods.toggleDocumentPage.call(context, true);
    expect(context.form.boundDocumentIds).toHaveLength(20);
    expect(context.form.boundDocumentIds).toContain("doc-41");
    expect(context.form.boundDocumentIds).toContain("doc-60");
  });

  it("filters published domain skills separately and stores them as skill bindings", () => {
    const context = {
      documents: [
        { docId: "doc-1", title: "普通研报", documentType: "PDF", lifecycleStatus: "INDEXED" },
      ],
      domainSkills: [
        { id: "skill-risk", name: "风险识别", category: "合规风控", description: "识别风险事项" },
      ],
      form: { boundDocumentIds: [], boundDomainSkillIds: [] },
      skillSearchQuery: "",
      skillCategoryFilter: "all",
      documentSearchText: AgentWorkshopView.methods.documentSearchText,
    };
    Object.defineProperty(context, "selectedDocumentIds", {
      get: () => AgentWorkshopView.computed.selectedDocumentIds.call(context),
    });
    Object.defineProperty(context, "selectedDomainSkillIds", {
      get: () => AgentWorkshopView.computed.selectedDomainSkillIds.call(context),
    });
    context.normalizedDocuments = AgentWorkshopView.computed.normalizedDocuments.call(context);
    context.normalizedDomainSkills =
      AgentWorkshopView.computed.normalizedDomainSkills.call(context);

    const result = AgentWorkshopView.computed.filteredDomainSkills.call(context);
    expect(result).toHaveLength(1);
    expect(result[0]).toMatchObject({
      docId: "skill-risk",
      documentType: "领域技能",
      lifecycleStatus: "PUBLISHED",
    });

    AgentWorkshopView.methods.toggleDocument.call(context, result[0]);
    expect(context.form.boundDomainSkillIds).toEqual(["skill-risk"]);
    expect(context.form.boundDocumentIds).toEqual([]);
  });
});

describe("AgentWorkshopView resource picker dialogs", () => {
  it("opens only one lightweight picker at a time and closes it independently", () => {
    const context = {
      documentPickerOpen: false,
      skillPickerOpen: false,
      documentPickerPage: 2,
      skillPickerPage: 2,
      toolPickerOpen: false,
    };

    AgentWorkshopView.methods.openDocumentPicker.call(context);
    expect(context.documentPickerOpen).toBe(true);
    expect(context.toolPickerOpen).toBe(false);

    AgentWorkshopView.methods.openSkillPicker.call(context);
    expect(context.documentPickerOpen).toBe(false);
    expect(context.skillPickerOpen).toBe(true);
    expect(context.skillPickerPage).toBe(1);

    AgentWorkshopView.methods.openToolPicker.call(context);
    expect(context.documentPickerOpen).toBe(false);
    expect(context.skillPickerOpen).toBe(false);
    expect(context.toolPickerOpen).toBe(true);

    AgentWorkshopView.methods.closeToolPicker.call(context);
    expect(context.toolPickerOpen).toBe(false);
  });
});
