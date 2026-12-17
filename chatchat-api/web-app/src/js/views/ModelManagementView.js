import OpenCodeActivityLog from '../../components/OpenCodeActivityLog.vue';
import {openCodeActivity} from '../utils/runtimeObservationPresentation';
import {requestWithNativeActivity} from '../../services/nativeActivityApi';
import {
  Cpu,
  Database,
  KeyRound,
  MessageSquare,
  Pencil,
  Plus,
  Search,
  Star,
  Trash2,
  X,
} from "@lucide/vue";
import AppPagination from "../../components/AppPagination.vue";
import AppConfirmDialog from "../../components/AppConfirmDialog.vue";
import {
  deletePlatformModel,
  fetchPlatformModels,
  publishPlatformModel,
  savePlatformModel,
  setDefaultPlatformModel,
} from "../../services/api";
import "../../styles/pages/model-management.css";
import { apiRequest } from "../../services/api";

const defaultReasoningLevels = {low:'low',medium:'medium',xhigh:'xhigh'};
const standardWireLevels = ['none','minimal','low','medium','high','xhigh','max','no_think'];
const reasoningFormats = [
  {id:'standard',label:'OpenAI / 兼容接口',levels:defaultReasoningLevels,values:standardWireLevels},
  {id:'deepseek-thinking',label:'DeepSeek V4',levels:{low:'low',medium:'high',xhigh:'max'},values:['low','high','max']},
  {id:'qwen-thinking',label:'Qwen',levels:defaultReasoningLevels,values:standardWireLevels.filter(level=>level!=='no_think')},
  {id:'hunyuan-template',label:'腾讯混元 Hy3',levels:{low:'low',medium:'high'},values:['no_think','low','high']},
];
const reasoningLevels = [
  {value:'low',label:'低 (low)'},{value:'medium',label:'中 (medium)'},{value:'xhigh',label:'极高 (xhigh)'},
  {value:'minimal',label:'极简 (minimal)'},{value:'high',label:'高 (high)'},
];
const defaultReasoning = () => ({enabled:true,parameter:'standard',levels:{...defaultReasoningLevels}});
const defaultMaxOutputTokens = 4096;
const contextByEffort = { minimal: 16384, low: 32768, medium: 65536, high: 131072, xhigh: 200000 };
const effectiveMaxOutputTokens = (value, engine) =>
  value == null || value === "" || (engine === "OPENCODE" && value === -1)
    ? defaultMaxOutputTokens
    : value;
const emptyForm = () => ({
  name: "",
  alias: "",
  description: "",
  type: "chat",
  providerModel: "",
  baseUrl: "",
  protocol: "auto",
  dimension: 1024,
  requestTimeoutSeconds: 300,
  maxTokens: defaultMaxOutputTokens,
  openCodeRegularTokens: null,
  openCodeCompactionTokens: null,
  contextWindowTokens: contextByEffort.low,
  codingEngine: "OPENCODE",
  maxRetries: 3,
  apiKey: "",
  enabled: true,
  defaultModel: false,
  internetSearchEnabled: false,
  searchProviderId: "",
  searchProviderIds: [],
  codingReasoning: defaultReasoning(),
});
const emptyProvider = () => ({id:"",name:"",kind:"TAVILY",endpoint:"",apiKey:"",secretId:"",enabled:true,
  timeoutMillis:10000,requestsPerMinute:30,maxTaskCalls:12,maxDailyCalls:1000});

export default {
  name: "ModelManagementView",
  components: {
    OpenCodeActivityLog,
    AppPagination,
    AppConfirmDialog,
    Cpu,
    Database,
    KeyRound,
    MessageSquare,
    Pencil,
    Plus,
    Search,
    Star,
    Trash2,
    X,
  },
  data: () => ({
    models: [],
    searchProviders: [],
    providerListState: "idle",
    providerPage: 1,
    providerPageSize: 3,
    providerManagerOpen: false,
    providerForm: emptyProvider(),
    providerSaving: false,
    providerError: "",
    providerMessage: "",
    pendingProviderDelete: null,
    loading: false,
    saving: false,
    editing: false,
    keepEditorOpen: false,
    isNew: true,
    form: emptyForm(),
    reasoningFormats,
    reasoningLevels,
    tokenPreset: "low",
    message: "",
    error: false,
    publishingKey: "",
    pendingDelete: null,
    compatibilityModel: null,
    compatibilityActivity: [],
    compatibilityProfile: null,
    compatibilityBusy: false,
    compatibilityError: "",
    compatibilityLabels: {
      chat: "基本对话", json: "JSON 输出", schema: "Schema 遵循", dag: "DAG 规划",
      nativeTools: "原生工具", multiTools: "多工具", toolContinuation: "多轮工具",
      longContext: "长上下文", codeGeneration: "代码生成", codeRepair: "代码修复",
      streaming: "流式响应", reportDelivery: "报告交付", taskRecovery: "任务恢复",
    },
    compatibilityStatuses: { PASS: "通过", FAIL: "未通过", ERROR: "请求异常", UNVERIFIED: "未验证" },
    searchQuery: "",
    typeFilter: "",
    page: 1,
    pageSize: 9,
  }),
  computed: {
    requestTimeoutMinutes: {
      get() {
        const seconds = this.form.requestTimeoutSeconds;
        return seconds === -1 || seconds === "" ? seconds : seconds / 60;
      },
      set(minutes) {
        this.form.requestTimeoutSeconds = minutes === -1 || minutes === "" ? minutes : minutes * 60;
      },
    },
    reasoningSupported() {
      if (this.form.type !== 'chat') return false;
      const protocol = (this.form.protocol || 'auto').trim().toLowerCase().replaceAll('_', '-');
      if (protocol === 'openai' || protocol === 'openai-compatible') return true;
      if (protocol !== 'auto') return false;
      if (!this.form.baseUrl) return true;
      try {
        const path = new URL(this.form.baseUrl).pathname.toLowerCase().replace(/\/+$/, '');
        return !/\/(?:multimodal|text)-generation\/generation$/.test(path);
      } catch {
        return false;
      }
    },
    reasoningWireValues(){
      return reasoningFormats.find(format=>format.id===this.form.codingReasoning?.parameter)?.values || [];
    },
    providerPageCount() {
      return Math.max(1, Math.ceil(this.searchProviders.length / this.providerPageSize));
    },
    pagedSearchProviders() {
      const start = (this.providerPage - 1) * this.providerPageSize;
      return this.searchProviders.slice(start, start + this.providerPageSize);
    },
    readySearchProviders() { return this.searchProviders.filter(p=>p.enabled&&p.configured); },
    unavailableSearchProviders() {
      return this.form.searchProviderIds.filter(id=>!this.readySearchProviders.some(p=>p.id===id))
        .map(id=>({id,name:this.searchProviders.find(p=>p.id===id)?.name||id}));
    },
    filteredModels() {
      const query = this.searchQuery.toLocaleLowerCase();
      return this.models.filter((model) => {
        if (this.typeFilter && model.type !== this.typeFilter) return false;
        if (!query) return true;
        return [
          model.alias,
          model.name,
          model.description,
          model.providerModel,
          model.baseUrl,
        ].some((value) =>
          String(value || "")
            .toLocaleLowerCase()
            .includes(query)
        );
      });
    },
    pageCount() {
      return Math.max(1, Math.ceil(this.filteredModels.length / this.pageSize));
    },
    pagedModels() {
      const start = (this.page - 1) * this.pageSize;
      return this.filteredModels.slice(start, start + this.pageSize);
    },
  },
  watch: {
    providerPageCount() {
      this.providerPage = Math.min(this.providerPage, this.providerPageCount);
    },
    searchQuery() {
      this.page = 1;
    },
    typeFilter() {
      this.page = 1;
    },
    filteredModels() {
      this.page = Math.min(this.page, this.pageCount);
    },
  },
  mounted() {
    this.load();
  },
  methods: {
    async showCompatibility(model) {
      if (this.compatibilityBusy) return;
      this.compatibilityModel = model;
      this.compatibilityProfile = null;
      this.compatibilityActivity = [];
      await this.loadCompatibility(false);
    },
    async loadCompatibility(run) {
      const model = this.compatibilityModel;
      if (!model || this.compatibilityBusy) return;
      this.compatibilityBusy = true;
      this.compatibilityError = "";
      try {
        const path = "/platform/models/compatibility";
        if (run) {
          this.compatibilityActivity = [];
          this.compatibilityProfile = await requestWithNativeActivity(path, {type: model.type, name: model.name}, {
            onActivity: model.codingEngine === 'OPENCODE'
              ? events => { this.compatibilityActivity = openCodeActivity(events); } : undefined
          });
        } else {
          this.compatibilityProfile = await apiRequest(`${path}?name=${encodeURIComponent(model.name)}`);
        }
      } catch (failure) {
        this.compatibilityError = failure.message;
      } finally {
        this.compatibilityBusy = false;
      }
    },
    closeCompatibility() {
      if (!this.compatibilityBusy) this.compatibilityModel = null;
    },
    onEnabledChange() {
      if (!this.form.enabled) this.form.defaultModel = false;
    },
    clearFilters() {
      this.searchQuery = "";
      this.typeFilter = "";
      this.page = 1;
    },
    async load() {
      this.loading = true;
      try {
        this.models = await fetchPlatformModels();
        this.error = false;
        await this.loadProviders();
      } catch (error) {
        this.message = error.message;
        this.error = true;
      } finally {
        this.loading = false;
      }
    },
    openCreate() {
      this.tokenPreset = "low";
      this.form = emptyForm();
      this.message = "";
      this.isNew = true;
      this.keepEditorOpen = true;
      this.editing = true;
    },
    dismissOnBackdrop() {
      if (!this.keepEditorOpen) this.editing = false;
    },
    setReasoningEnabled(enabled) {
      if(!enabled) { this.form.codingReasoning={enabled:false}; return; }
      this.applyReasoningFormat('standard');
    },
    applyReasoningFormat(id) {
      const format=reasoningFormats.find(option=>option.id===id);
      this.form.codingReasoning={enabled:true,parameter:id,levels:{...format.levels}};
    },
    openEdit(model) {
      this.tokenPreset = "low";
      this.form = { ...emptyForm(), ...model, requestTimeoutSeconds: model.requestTimeoutSeconds ?? 300, apiKey: "" };
      this.form.codingEngine = "OPENCODE";
      this.applyOutputTokenDefault();
      this.form.codingReasoning = model.codingReasoning
        ? {...model.codingReasoning, levels:{...model.codingReasoning.levels}}
        : defaultReasoning();
      this.form.searchProviderIds = [...(model.searchProviderIds ?? (model.searchProviderId ? [model.searchProviderId] : []))];
      this.message = "";
      this.isNew = false;
      this.keepEditorOpen = false;
      this.editing = true;
    },
    applyOutputTokenDefault() {
      if (this.form.type !== "chat") return;
      if (this.form.contextWindowTokens == null || this.form.contextWindowTokens === "")
        this.applyTokenPreset();
      const original = this.form.maxTokens;
      const output = effectiveMaxOutputTokens(original, this.form.codingEngine);
      this.form.maxTokens = output === original ? output
        : Math.min(output, Math.floor(this.form.contextWindowTokens / 2));
    },
    applyTokenPreset(includeOutput = false) {
      this.form.contextWindowTokens = contextByEffort[this.tokenPreset];
      if (includeOutput) this.form.maxTokens = defaultMaxOutputTokens;
    },
    async save() {
      if (this.saving) return;
      this.applyOutputTokenDefault();
      if (this.form.type === "chat" && (!Number.isInteger(this.form.contextWindowTokens)
          || this.form.contextWindowTokens <= Math.max(1, this.form.maxTokens))) {
        this.message = "上下文窗口必须是大于最大输出 Token 的整数";
        this.error = true;
        return;
      }
      if (this.form.type === "chat"
          && (!Number.isInteger(this.form.maxTokens) || this.form.maxTokens < 1)) {
        this.message = "最大输出 Token 必须是正整数";
        this.error = true;
        return;
      }
      if (this.form.type === "chat" && this.form.internetSearchEnabled && this.providerListState !== "ready") {
        this.message = "请等待检索引擎列表加载成功后再保存";
        this.error = true;
        return;
      }
      if(this.form.type==='chat'&&this.form.internetSearchEnabled&&(!this.form.searchProviderIds.length||this.unavailableSearchProviders.length)){
        this.message="请选择至少一个已配置并启用的检索引擎";this.error=true;return;
      }
      const seconds = this.form.requestTimeoutSeconds;
      if (!(this.form.type === "chat" && seconds === -1)
          && (!Number.isInteger(seconds) || seconds < 1 || seconds > 1200)) {
        this.message = this.form.type === "chat" ? "请输入 20 分钟以内的正数，或输入 -1"
          : "请输入 20 分钟以内的正数";
        this.error = true;
        return;
      }
      let codingReasoning = this.reasoningSupported ? this.form.codingReasoning : null;
      if(codingReasoning?.enabled){
        const levels=Object.fromEntries(Object.entries(codingReasoning.levels).filter(([,value])=>value));
        if(!Object.keys(levels).length){
          this.message="请至少配置一个可用的思考强度档位";
          this.error=true;
          return;
        }
        codingReasoning={...codingReasoning,levels};
      }
      const form = this.form;
      for (const key of ["openCodeRegularTokens", "openCodeCompactionTokens"]) {
        if (form.type !== "chat" || form[key] === "" || form[key] == null) form[key] = null;
        else if (!Number.isInteger(form[key]) || form[key] < 1 || form[key] > form.maxTokens) {
          this.error = true;
          this.message = "OpenCode 输出上限必须为正整数，且不能超过模型最大输出 Token";
          return;
        }
      }
      this.saving = true;
      try {
        await savePlatformModel({...form,codingEngine:form.type === "chat" ? "OPENCODE" : null,contextWindowTokens:form.contextWindowTokens || null,codingReasoning,searchProviderId:form.searchProviderIds[0]||""});
        if (this.form === form) {
          form.apiKey = "";
          this.isNew = false;
          if (!this.keepEditorOpen) this.editing = false;
          this.message = "模型草稿已保存，请在列表中发布";
          this.error = false;
        }
        await this.load();
      } catch (error) {
        if (this.form === form) {
          this.message = error.message;
          this.error = true;
        }
      } finally {
        this.saving = false;
      }
    },
    async loadProviders() {
      if (this.providerListState === "loading") return;
      this.providerListState = "loading";
      try {
        const providers = await apiRequest('/platform/models/search-providers');
        if (!Array.isArray(providers)) throw new Error("Invalid provider list");
        this.searchProviders = providers;
        this.providerListState = "ready";
      } catch {
        this.providerListState = "failed";
      }
    },
    async openProviderManager() {
      this.providerPage = 1;
      this.providerManagerOpen=true;this.providerError="";this.providerMessage="";this.providerForm=emptyProvider();
      await this.loadProviders();
    },
    editProvider(provider) {
      this.providerForm={...emptyProvider(),...provider,apiKey:"",secretId:""};
      this.providerError="";this.providerMessage="";
    },
    newProvider() {this.providerForm=emptyProvider();this.providerError="";this.providerMessage="";},
    closeProviderManager() {this.providerManagerOpen=false;this.providerForm=emptyProvider();this.providerError="";this.providerMessage="";},
    async saveProvider() {
      this.providerSaving=true;this.providerError="";this.providerMessage="";
      const keys=['id','name','kind','endpoint','apiKey','secretId','enabled','timeoutMillis','requestsPerMinute','maxTaskCalls','maxDailyCalls'];
      try {
        const saved=await apiRequest('/platform/models/search-providers',{method:'POST',body:JSON.stringify(Object.fromEntries(keys.map(k=>[k,this.providerForm[k]])))});
        this.providerForm.apiKey="";this.providerForm.secretId="";
        await this.loadProviders();
        const savedIndex = this.searchProviders.findIndex(provider => provider.id === saved.id);
        if (savedIndex >= 0) this.providerPage = Math.floor(savedIndex / this.providerPageSize) + 1;
        this.providerForm={...emptyProvider(),...saved,apiKey:"",secretId:""};this.providerMessage="检索引擎已保存";
      }catch(error){this.providerError=error.message;}
      finally{this.providerSaving=false;}
    },
    async confirmProviderDelete() {
      const provider=this.pendingProviderDelete;if(!provider)return;
      this.pendingProviderDelete=null;this.providerError="";this.providerMessage="";this.providerSaving=true;
      try{
        await apiRequest('/platform/models/search-providers/'+encodeURIComponent(provider.id),{method:'DELETE'});
        await this.loadProviders();
        if(this.providerForm.id===provider.id)this.providerForm=emptyProvider();
        this.providerMessage="检索引擎已删除";
      }catch(error){this.providerError=error.message;}finally{this.providerSaving=false;}
    },
    async makeDefault(model) {
      try {
        await setDefaultPlatformModel(model.type, model.name);
        this.message = "默认模型已设为待发布，请点击发布后生效";
        this.error = false;
        await this.load();
      } catch (error) {
        this.message = error.message;
        this.error = true;
      }
    },
    async publish(model) {
      this.publishingKey = `${model.type}:${model.name}`;
      try {
        await publishPlatformModel(model.type, model.name);
        this.message = "模型已发布并生效";
        this.error = false;
        await this.load();
      } catch (error) {
        this.message = error.message;
        this.error = true;
      } finally {
        this.publishingKey = "";
      }
    },
    remove(model) {
      this.pendingDelete = model;
    },
    async confirmDelete() {
      const model = this.pendingDelete;
      if (!model) return;
      this.pendingDelete = null;
      try {
        await deletePlatformModel(model.type, model.name);
        this.message = "模型已删除";
        this.error = false;
        await this.load();
      } catch (error) {
        this.message = error.message;
        this.error = true;
      }
    },
  },
};
