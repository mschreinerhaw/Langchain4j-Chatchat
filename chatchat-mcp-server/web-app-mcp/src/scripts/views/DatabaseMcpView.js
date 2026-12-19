import { skillFields, skillBatch, queryContent } from '../../utils/skill-contract';
﻿import CrudCatalog from "../../components/CrudCatalog.vue";
import { assetsApi, databaseApi as api } from "../../services/api";
import CategoryCardPager from "../../components/CategoryCardPager.vue";
import ModalPanel from "../../components/ModalPanel.vue";
import { prettyJson } from "../../utils/json";
import { buildTestNotification } from "../../utils/test-result";
import { databaseQueryProfile } from "../../utils/database-query-profile";
import "../../styles/views/database-mcp.css";

const inputSchema = { type: "object", properties: {}, required: [], additionalProperties: false };
const internalFinancialDatasource = {
  value: "builtin_financial_market",
  label: "builtin_financial_market / 内置金融采集库 / DEV / financial_market",
};

export default {
  name: "DatabaseMcpView",
  components: { CrudCatalog, CategoryCardPager, ModalPanel },
  props: {
    queryFamily: { type: String, default: "relational" },
    section: { type: String, default: "queries" },
  },
  emits: ["notify", "error", "result"],
  data() {
    const queryProfile = databaseQueryProfile(null, this.queryFamily);
    return {
      api,
      studioDetail: null,
      studioDetailOpen: false,
      detailSections: [],
      detailMetadataLoading: false,
      detailMetadataError: false,
      metadataActions: [
        {
          key: "query-metadata",
          label: "详情",
          disabled: (row) => !row?.id,
          run: async (row) => {
            const detail =
              row.sourceKind === "SQL_STUDIO"
                ? await api.studioPublication(row.templateId)
                : { ...row };
            this.studioDetail = detail;
            this.detailSections = [];
            this.detailMetadataError = false;
            this.detailMetadataLoading = false;
            this.studioDetailOpen = true;
          },
        },
      ],
      activeTab: this.section,
      busy: false,
      sqlAssets: [],
      querySources: [],
      categories: [],
      allQueries: [],
      selectedCategory: "",
      calendarFunctionName: "trade_date",
      calendarQueryTestPassed: false,
      calendar: {
        enabled: true,
        datasourceId: "",
        sqlTemplate: "select ZRR,JYR from dsc_cfg.t_xtjyr order by ZRR",
      },
      dslBody: "",
      dslDatasourceId: "",
      validatedBatch: "",
      dslResult: "",
      defaults: {
        sourceKind: "MANUAL",
        sourceLabel: "手工模板",
        enabled: true,
        datasourceId: "",
        categoryId: "",
        capabilityCategory: "",


        tags: [],
        indexTags: [],
        maxRows: 50,
        timeoutSeconds: 30,
        inputSchema,
        parameters: {},
        governance: {},
        sqlSteps: [],
      },
      columns: [
        { key: "title", label: "模板名称", formatter: (value, row) => value || row.toolName },
        {
          key: "businessGroupName",
          label: "业务分类",
          formatter: (value, row) => this.queryCategory(row),
        },
        { key: "sourceLabel", label: "来源", formatter: (value) => value || "手工模板" },
        {
          key: "datasourceId",
          label: "数据源",
          formatter: (value, row) => this.queryDatasource(row),
        },
        {
          key: "enabled",
          label: "状态",
          type: "badge",
          formatter: (value, row) => this.queryStatus(row),
        },
      ],
      formFields: [
        {
          key: "toolName",
          label: "工具名称",
          required: true,
          placeholder: "如 query_customer_orders",
          help: "用于 MCP Tool 注册，建议使用小写字母、数字和下划线，保存后需保持稳定。",
          section: "basic",
          sectionTitle: "基础信息",
          sectionSubtitle: "定义 MCP 工具标识、展示名称、所属数据源和业务分类。",
        },
        {
          key: "title",
          label: "显示名称",
          required: true,
          placeholder: "如 查询客户订单",
          help: "面向业务用户展示的名称，尽量说明这个查询能解决什么问题。",
          section: "basic",
        },
        {
          key: "datasourceId",
          label: "数据源资产",
          type: "select",
          required: true,
          options: () => [
            ...(this.queryFamily === "relational" ? [internalFinancialDatasource] : []),
            ...this.querySourceOptions.filter((option) => option.enabled),
          ],
          placeholder: "选择资产配置中已启用的数据源",
          help: "复用资产配置中的关系库、Trino、图库和检索资产；查询语法随数据源自动适配。",
          section: "basic",
        },
        {
          key: "description",
          label: "工具描述",
          type: "textarea",
          required: true,
          span: "col-12",
          placeholder: "说明查询用途、适用场景、返回字段含义和数据口径。",
          help: "描述会参与工具检索，建议包含业务对象、指标口径和使用限制。",
          section: "basic",
        },
        {
          key: "sqlSteps",
          label: "查询步骤",
          type: "databaseSqlSteps",
          required: true,
          span: "col-12",
          help: "不同数据源共用步骤编排、输入参数、结果语义和运行策略。",
          section: "query",
          sectionTitle: "查询流程编排",
          sectionSubtitle: "维护查询节点、执行依赖、独立参数映射和结果集业务语义。",
        },
        {
          key: "queryParameters",
          label: "查询参数配置",
          type: "databaseParamConfig",
          schemaKey: "inputSchema",
          paramsKey: "parameters",
          sqlKey: "sqlTemplate",
          sqlStepsKey: "sqlSteps",
          defaultSchema: inputSchema,
          span: "col-12",
          tableTitle: "查询参数配置",
          tableSubtitle: "维护模型入参和页面测试值。日期参数可在“默认来源”中直接选择。",
          help: queryProfile.parameterHint,
          section: "query",
        },
      ],
    };
  },
  computed: {
    batchKey() {
      return JSON.stringify([this.dslDatasourceId, this.dslBody]);
    },
    sharedFormFields() {
      const profile = databaseQueryProfile(null, this.queryFamily);
      const fields = this.formFields.map(field => ({
        ...field,
        visible: form => field.key !== "sqlSteps" || (form.sourceKind !== "SQL_STUDIO" && !!form.sqlSteps?.length),
        readonly: form => !!form.id && ["datasourceId", "toolName"].includes(field.key),
      }));
      fields.push({
        key: "sqlTemplate",
        label: profile.queryLabel,
        type: "databaseSqlEditor",
        required: true,
        span: "col-12",
        section: "query",
        visible: form => !form.sqlSteps?.length || form.sourceKind === "SQL_STUDIO",
        readonly: form => form.sourceKind === "SQL_STUDIO",
        help: form => form.sourceKind === "SQL_STUDIO"
          ? "请在 SQL Studio 源工程修改语句与参数。"
          : profile.hint,
      });
      return skillFields('query', fields);
    },
    pageTitle() {
      return this.section === "calendar"
        ? "交易日历"
        : this.section === "dsl"
          ? "批量导入"
          : {
              relational: "关系库查询",
              trino: "Trino 查询",
              neo4j: "Neo4j 查询",
              opensearch: "OpenSearch 查询",
              elasticsearch: "Elasticsearch 查询",
            }[this.queryFamily];
    },
    parentTemplateName() {
      return this.queryFamily === "relational"
        ? "database_query_template_query"
        : this.queryFamily + "_query_template_query";
    },
    familyQueries() {
      return this.allQueries.filter((query) => this.queryMatchesFamily(query));
    },
    querySourceOptions() {
      return this.querySources
        .filter(
          (source) => this.section !== "queries" || this.sourceFamily(source) === this.queryFamily
        )
        .map((source) => ({
          value: source.id,
          label: `${source.name} / ${source.databaseType} / ${source.queryLanguage}`,
          enabled: source.enabled,
        }));
    },
    enabledDatasourceOptions() {
      return [internalFinancialDatasource, ...this.datasourceOptions(true)];
    },
    datasourceSelectOptions() {
      return this.datasourceOptions(false);
    },
    categoryOptions() {
      return this.categories
        .filter((item) => item.enabled !== false)
        .map((item) => ({ value: item.id, label: `${item.name} / ${item.code}` }));
    },
    categoryCards() {
      return [
        {
          id: "",
          code: "",
          name: "全部能力",
          description: "查看本类型的查询能力",
          count: this.familyQueries.length,
        },
        ...this.categories
          .filter((item) => item.enabled !== false)
          .map((item) => ({
            ...item,
            count: this.familyQueries.filter(
              (query) => query.categoryId === item.id || query.capabilityCategory === item.code
            ).length,
          })),
      ];
    },
    tradingCalendarFunctionOptions() {
      return [
        { value: "trade_date", label: "当前交易日 trade_date" },
        { value: "trade_date-1", label: "上一交易日 trade_date-1" },
        { value: "trade_date+1", label: "下一交易日 trade_date+1" },
        { value: "today", label: "当天自然日 today" },
        { value: "month", label: "当前月份 month" },
        { value: "month_start", label: "当月第一天 month_start" },
        { value: "month_end", label: "当月最后一天 month_end" },
      ];
    },
  },
  mounted() {
    this.loadSqlAssets();
    this.loadQuerySources();
    this.loadCategories();
    this.loadTradingCalendar();
  },
  activated() {
    this.loadSqlAssets();
    this.loadQuerySources();
    this.loadCategories();
    this.$refs.catalog?.load();
  },
  methods: {
    async loadQueryItem(row) {
      if (row.sourceKind !== "SQL_STUDIO") return { ...row, sourceLabel: "手工模板" };
      const detail = await api.studioPublication(row.templateId);
      return {
        ...detail,
        id: row.id,
        inputSchema: detail.parameterSchema,
        parameters: detail.testEvidence?.parameters || {},
        categoryId: this.categories.find((c) => c.code === detail.capabilityCategory)?.id || "",
        expectedVersion: detail.expectedVersion,
      };
    },
    studioActionBody(row, parameters) {
      return {
        expectedVersion: row.expectedVersion,
        title: row.title,
        description: row.description,
        category:
          this.categories.find((c) => c.id === row.categoryId)?.code || row.capabilityCategory,
        parameters,
        testId:
          globalThis.crypto.randomUUID?.() ||
          "test-" + Date.now() + "-" + Math.random().toString(16).slice(2),
        expectedActiveReleaseId: row.publicationId,
      };
    },
    async saveQuery(payload, original) {
      if (payload.sourceKind !== "SQL_STUDIO") {
        const changes = queryContent(payload, original);
        return changes ? api.save({ id: payload.id, ...changes }) : payload;
      }
      const parameters = payload.parameters || {};
      return api.actStudioPublication(
        payload.templateId,
        "metadata",
        this.studioActionBody(payload, parameters)
      );
    },
    async testStudio(row, parameters) {
      const result = await api.actStudioPublication(
        row.templateId,
        "test",
        this.studioActionBody(row, parameters || {})
      );
      const evidence = result.testEvidence || {};
      return {
        success: evidence.success === true,
        message: evidence.diagnostic,
        data: { ...evidence.preview, rowCount: evidence.rowCount, durationMs: evidence.durationMs },
        testEvidence: evidence,
      };
    },
    prettyJson,
    async loadDetailMetadata() {
      const detail = this.studioDetail;
      if (
        !detail ||
        detail.sourceKind === "SQL_STUDIO" ||
        !this.detailSections.includes("records") ||
        detail.technicalMetadata !== undefined ||
        this.detailMetadataLoading
      )
        return;
      this.detailMetadataLoading = true;
      this.detailMetadataError = false;
      try {
        const metadata = await api.metadata(detail.id);
        if (this.studioDetail === detail) detail.technicalMetadata = metadata;
      } catch {
        if (this.studioDetail === detail) this.detailMetadataError = true;
      } finally {
        if (this.studioDetail === detail) this.detailMetadataLoading = false;
      }
    },
    queryDatasource(row) {
      if (row.datasourceName) return row.datasourceName;
      if (row.datasourceId === internalFinancialDatasource.value) return "内置金融采集库";
      return (
        this.querySources.find((source) => source.id === row.datasourceId)?.name ||
        this.sqlAssets.find((source) => source.id === row.datasourceId)?.name ||
        "数据源不可用"
      );
    },
    queryCategory(row) {
      return (
        this.categories.find(
          (category) => category.code === row.capabilityCategory || category.id === row.categoryId
        )?.name ||
        row.businessGroupName ||
        "未分类"
      );
    },
    queryStatus(row) {
      if (row.sourceKind !== "SQL_STUDIO") return row.enabled === false ? "已停用" : "已启用";
      return (
        {
          RUNNING: "已发布",
          OFFLINE: "已下线",
          FAILED: "发布失败",
          STARTING: "发布中",
          DRAFT: "草稿",
        }[row.publicationState] || (row.enabled === false ? "暂不可用" : "已发布")
      );
    },
    queryDate(value) {
      if (!value) return "—";
      const date = new Date(value);
      return Number.isNaN(date.getTime()) ? "—" : date.toLocaleString("zh-CN", { hour12: false });
    },
    async loadCatalogQueries() {
      const manual = (await api.list()) || [];
      const studio =
        this.queryFamily === "relational" ? (await api.studioPublications()) || [] : [];
      return [
        ...studio,
        ...manual.map((row) => ({ ...row, sourceKind: "MANUAL", sourceLabel: "手工模板" })),
      ];
    },
    sourceFamily(source) {
      if (source?.type === "TRINO") return "trino";
      if (source?.type === "GRAPH") return "neo4j";
      if (source?.type === "UNSTRUCTURED")
        return source.databaseType === "elasticsearch" ? "elasticsearch" : "opensearch";
      return "relational";
    },
    queryMatchesFamily(query) {
      const source = this.querySources.find((item) => item.id === query.datasourceId);
      const type = query.databaseType;
      return (
        (source
          ? this.sourceFamily(source)
          : ["trino", "neo4j", "opensearch", "elasticsearch"].includes(type)
            ? type
            : "relational") === this.queryFamily
      );
    },
    dataAvailabilityLabel(value, row) {
      if (value === "NOT_APPLICABLE") return "外部数据源";
      if (value === "READY") return "已采集";
      if (value === "DATASET_NOT_COLLECTED") {
        const missing = Array.isArray(row?.missingDatasetTables)
          ? row.missingDatasetTables.join("、")
          : "";
        return missing ? `未采集：${missing}` : "未采集";
      }
      if (value === "FINANCIAL_STORAGE_UNAVAILABLE") return "存储未就绪";
      return value || "未知";
    },
    async loadCategories() {
      try {
        const [categories, queries] = await Promise.all([
          api.listCategories(),
          this.loadCatalogQueries(),
        ]);
        this.categories = categories || [];
        this.allQueries = queries || [];
      } catch (error) {
        this.$emit("error", error);
      }
    },
    async listQueries() {
      await this.loadQuerySources();
      const queries = await this.loadCatalogQueries();
      this.allQueries = queries;
      if (!this.selectedCategory) return this.familyQueries;
      return this.familyQueries.filter(
        (query) =>
          query.categoryId === this.selectedCategory ||
          query.capabilityCategory === this.selectedCategory
      );
    },
    async selectCategory(category) {
      this.selectedCategory = category.id || category.code || "";
      this.activeTab = "queries";
      await this.$nextTick();
      await this.$refs.catalog?.load?.();
    },
    datasourceOptions(enabledOnly) {
      return this.sqlAssets
        .filter(
          (asset) =>
            !["neo4j", "opensearch", "elasticsearch"].some(
              (type) => asset.driverClass === type + "-http"
            ) &&
            !(
              ["neo4j", "opensearch", "elasticsearch"].includes(asset.databaseType) &&
              /^https?:\/\//.test(asset.jdbcUrl || "")
            )
        )
        .filter((asset) => !enabledOnly || asset.enabled !== false)
        .map((asset) => ({
          value: asset.id,
          label: [
            asset.toolName || asset.name || asset.id,
            asset.environment || "DEV",
            asset.databaseType,
          ]
            .filter(Boolean)
            .join(" / "),
        }))
        .sort((a, b) => a.label.localeCompare(b.label));
    },
    datasourceLabel(value) {
      if (!value) return "-";
      if (value === internalFinancialDatasource.value) return internalFinancialDatasource.label;
      return (
        this.querySourceOptions.find((option) => option.value === value)?.label ||
        this.datasourceSelectOptions.find((option) => option.value === value)?.label ||
        value
      );
    },
    async loadQuerySources() {
      try {
        this.querySources = (await api.listSources()) || [];
      } catch (error) {
        this.$emit("error", error);
      }
    },
    async loadSqlAssets() {
      try {
        this.sqlAssets = (await assetsApi.listSql()) || [];
      } catch (error) {
        this.$emit("error", error);
      }
    },
    async refreshTradingCalendar() {
      await Promise.all([this.loadSqlAssets(), this.loadTradingCalendar()]);
    },
    testSaved(item, args) {
      if (item.sourceKind === "SQL_STUDIO") return this.testStudio(item, args);
      return api.testSaved(item.id, args);
    },
    testDraft(payload, args) {
      if (payload.sourceKind === "SQL_STUDIO") return this.testStudio(payload, args);
      return api.testDraft({
        sql: payload.sqlTemplate,
        sqlSteps: payload.sqlSteps || [],
        inputSchema: payload.inputSchema || {},
        params: args || payload.parameters || {},
        maxRows: payload.maxRows,
        timeoutSeconds: payload.timeoutSeconds,
        datasourceId: payload.datasourceId,
      });
    },
    async loadTradingCalendar() {
      this.busy = true;
      try {
        await this.loadSqlAssets();
        this.calendar = { ...this.calendar, ...((await api.getTradingCalendar()) || {}) };
        this.resetCalendarFunctionTestState();
      } catch (error) {
        this.$emit("error", error);
      } finally {
        this.busy = false;
      }
    },
    async saveCalendar() {
      await this.run(() => api.saveTradingCalendar(this.calendar), "交易日历配置已保存");
      this.resetCalendarFunctionTestState();
    },
    async testCalendar() {
      const result = await this.runTest(() => api.testTradingCalendar(this.calendar), {
        successTitle: "交易日历查询通过",
        failureTitle: "交易日历查询失败",
      });
      this.calendarQueryTestPassed = !!result?.success;
      if (result) this.$emit("result", { title: "交易日历测试结果", value: result });
    },
    async testCalendarFunction() {
      const result = await this.runTest(
        () =>
          api.testTradingCalendarFunction({
            ...this.calendar,
            functionName: this.calendarFunctionName,
          }),
        {
          successTitle: "交易日函数测试通过",
          failureTitle: "交易日函数测试失败",
        }
      );
      if (result) this.$emit("result", { title: "交易日函数测试结果", value: result });
    },
    resetCalendarFunctionTestState() {
      this.calendarQueryTestPassed = false;
    },
    async validateDsl() {
      await this.runDsl(api.validateDsl, "批量导入内容校验完成");
    },
    async importDsl() {
      if (this.validatedBatch !== this.batchKey) return;
      await this.runDsl(api.importDsl, "批量导入完成");
      await this.$refs.catalog?.load?.();
    },
    async runDsl(action, message) {
      const key = this.batchKey;
      this.validatedBatch = "";
      this.busy = true;
      this.dslResult = "";
      try {
        const result = await action({
          dsl: skillBatch(this.dslBody, this.dslDatasourceId),
          datasourceId: this.dslDatasourceId || undefined,
        });
        if (key !== this.batchKey) return;
        if (action === api.validateDsl && result.valid) this.validatedBatch = key;
        const issues = result.errors?.length ? result.errors : result.warnings;
        this.dslResult = issues?.length ? issues.join("\n") : message;
        if (result.valid === false) return;
        this.$emit("notify", { title: message });
      } catch (error) {
        this.$emit("error", error);
      } finally {
        this.busy = false;
      }
    },
    async run(action, message) {
      this.busy = true;
      try {
        const result = await action();
        this.$emit("notify", { title: message });
        return result;
      } catch (error) {
        this.$emit("error", error);
        return null;
      } finally {
        this.busy = false;
      }
    },
    async runTest(action, notificationOptions) {
      this.busy = true;
      try {
        const result = await action();
        this.$emit("notify", buildTestNotification(result, notificationOptions));
        return result;
      } catch (error) {
        this.$emit("error", error);
        return null;
      } finally {
        this.busy = false;
      }
    },
  },
};
