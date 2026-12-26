import { ArrowLeft, ClipboardList, KeyRound, Plus, RotateCw, ShieldCheck, SlidersHorizontal, UsersRound } from "@lucide/vue";
import "../../styles/pages/system-auth.css";
import AppConfirmDialog from "../../components/AppConfirmDialog.vue";
import { useAppConfirmation } from "../utils/useAppConfirmation";
import { computed, onMounted, ref } from "vue";
import ExternalAccountMapping from "../../components/ExternalAccountMapping.vue";
import OpenPageManager from "../../components/OpenPageManager.vue";
import { apiRequest } from "../../services/api";
import { beginOidc, finishOidc, takeOidcCallback } from "../../services/oidcBrowser";

export default {
  name: "SystemAuthView",
  components: { AppConfirmDialog, ArrowLeft, ClipboardList, ExternalAccountMapping, KeyRound, OpenPageManager, Plus, RotateCw, ShieldCheck, SlidersHorizontal, UsersRound },
  setup() {
    const { confirmation, confirmAction, settleConfirmation } = useAppConfirmation();
    const base = "/enterprise/auth-management";
    const ticketDefaults = { endpoint: "", method: "POST", parameter: "ticket", clientId: "", secretRef: "",
      requestFormat: "FORM", successPath: "success", issuerPath: "iss", audiencePath: "aud", expiresAtPath: "exp", timeoutMillis: 3000 };
    const oidcDefaults = { authorizationEndpoint: "", tokenEndpoint: "", redirectUri: "", clientId: "",
      secretRef: "", scopes: "openid", userInfoEndpoint: "", timeoutMillis: 3000 };
    const sessionDefaults = { endpoint: "", method: "GET", headerName: "Authorization", headerScheme: "Bearer",
      activePath: "", issuerPath: "", audiencePath: "", expiresAtPath: "", timeoutMillis: 3000, localSessionSeconds: 120, portalOrigin: "",
      embed: { enabled: false, hideNavigation: true, hideSidebar: false, hideLogout: true } };
    const config = () => ({
      name: "", protocol: "SESSION_TOKEN", issuer: "", audience: "", tokenType: "lingdong-login+jwt",
      publicKey: "", identityPath: "sub", admissionPath: "aiAccess", autoProvision: false,
      displayNamePath: null, emailPath: null, syncProfile: false, jwksUrl: "",
      ticket: { ...ticketDefaults }, oidc: { ...oidcDefaults },
      sessionToken: { ...sessionDefaults, embed: { ...sessionDefaults.embed } }
    });
    const settings = ref(null);
    const section = ref("sources");
    const editor = ref(false);
    const editorSection = ref("configuration");
    const protocolLabels = { SESSION_TOKEN: "会话 Token", JWT: "JWT", TICKET: "Ticket", OIDC: "OIDC" };
    const protocolDescriptions = {
      SESSION_TOKEN: "将会话 Token 放入指定请求头，调用对接系统的接口校验会话。配置门户地址后，可从对方系统进入灵动智策。",
      JWT: "使用公钥或 JWKS 校验 JWT 签名，并检查签发方、受众和令牌类型。",
      TICKET: "将一次性票据发给对接系统的校验接口，按配置的响应字段确认票据有效。",
      OIDC: "将用户引导到对接系统登录，回调后使用授权码换取身份凭证，并通过 JWKS 校验。"
    };
    const policyLabels = { LOCAL: "仅本地登录", EXTERNAL: "仅第三方登录", MIXED: "混合登录" };
    const auditLabels = {
      "auth-provider-delete": "删除认证源",
      "auth-policy": "更新登录策略", "auth-provider-create": "新建认证源", "auth-draft-update": "保存草稿",
      "auth-test-success": "验证凭证", "auth-test-failure": "验证凭证", "auth-publish": "发布认证源",
      "auth-provider-enable": "启用认证源", "auth-provider-disable-and-revoke": "停用认证源", "auth-rollback": "回滚版本",
      "auth-bind": "新增账号绑定", "auth-binding-update-and-revoke": "修改账号绑定", "auth-unbind-and-revoke": "解除账号绑定",
      "auth-auto-bind": "自动绑定账号", "auth-oidc-backchannel-logout": "OIDC 退出"
    };
    const health = ref(null);
    const tenants = ref([]);
    const policy = ref(null);
    const sourceCode = ref("");
    const provider = computed(() => settings.value?.providers.find(item => item.code === sourceCode.value));
    const draft = ref(config());
    const newCode = ref("");
    const tenantId = ref("");
    const credential = ref("");
    const testResult = ref(null);
    const savedPayload = ref("");
    const ticketParams = ref("");
    const ticketHeaders = ref("");
    const connection = ref(null);
    const versions = ref([]);
    const events = ref([]);
    const historyRevision = ref(null);
    const selectedVersion = computed(() => versions.value.find(version => version.revision === historyRevision.value));
    const busy = ref(false);
    const error = ref("");
    const notice = ref("");

    const write = (path, method, body) => apiRequest(base + path, { method, body: JSON.stringify(body) });
    const route = (code, suffix) => "/providers/" + encodeURIComponent(code) + "/" + suffix;

    async function refresh() {
      settings.value = await apiRequest(base + "/settings");
    }

    async function refreshAudit() {
      [events.value, health.value] = await Promise.all([apiRequest(base + "/audit"), apiRequest(base + "/health")]);
    }

    function selectSection(next) {
      section.value = next;
      error.value = "";
      notice.value = "";
      if (next === "audit" && !health.value) run(refreshAudit);
    }

    async function savePolicy() {
      await write("/policy", "PUT", policy.value);
      await refresh();
      policy.value = { ...settings.value.policy };
    }

    function editSource(code) {
      return run(async () => {
        await choose(code);
        editor.value = true;
        editorSection.value = "configuration";
      });
    }

    async function deleteSource(item) {
      if (busy.value) return;
      if (settings.value.policy?.defaultProvider === item.code) {
        notice.value = "";
        error.value = "请先在登录策略中更换或取消默认认证源并保存，再删除此认证源。";
        return;
      }
      if (!await confirmAction(
        "确定删除认证源「" + item.draft.name + "」（" + item.code + "）吗？将删除草稿、历史版本和外部账号映射，并撤销该认证源的登录会话。本地账号保留。此操作不可撤销。",
        { title: "删除认证源", confirmLabel: "确认删除", tone: "danger" }
      )) return;
      return run(async () => {
        const query = new URLSearchParams({ revision: item.revision, tenantId: item.tenantId, enabled: item.enabled });
        await apiRequest(base + "/providers/" + encodeURIComponent(item.code) + "?" + query, { method: "DELETE" });
        settings.value.providers = settings.value.providers.filter(source => source.code !== item.code);
        if (policy.value?.defaultProvider === item.code) policy.value.defaultProvider = null;
        health.value = null;
      }, "认证源已删除");
    }

    function closeEditor() {
      editor.value = false;
      credential.value = "";
      error.value = "";
      notice.value = "";
    }

    async function run(work, message = "") {
      busy.value = true;
      error.value = "";
      notice.value = "";
      try {
        await work();
        notice.value = message;
      } catch (exception) {
        error.value = exception.message;
      } finally {
        busy.value = false;
      }
    }

    async function choose(code) {
      sourceCode.value = code;
      const saved = provider.value?.draft;
      draft.value = { ...config(), ...saved, jwksUrl: saved?.jwksUrl || "",
        ticket: { ...ticketDefaults, ...saved?.ticket, requestFormat: saved?.ticket?.requestFormat || "FORM" },
        oidc: { ...oidcDefaults, ...saved?.oidc, userInfoEndpoint: saved?.oidc?.userInfoEndpoint || "" },
        sessionToken: { ...sessionDefaults, ...saved?.sessionToken,
          embed: { ...sessionDefaults.embed, ...saved?.sessionToken?.embed } } };
      ticketParams.value = saved?.ticket?.requestParameters ? JSON.stringify(saved.ticket.requestParameters, null, 2) : "";
      ticketHeaders.value = saved?.ticket?.requestHeaders ? JSON.stringify(saved.ticket.requestHeaders, null, 2) : "";
      savedPayload.value = draftSnapshot();
      tenantId.value = provider.value?.tenantId || tenants.value.find(tenant => tenant.current)?.id || "";
      newCode.value = "";
      credential.value = "";
      testResult.value = null;
      connection.value = null;
      historyRevision.value = null;
      versions.value = code ? await apiRequest(base + route(code, "history")) : [];
    }

    async function saveDraft() {
      const code = sourceCode.value || newCode.value;
      await write(route(code, "draft"), "PUT", {
        tenantId: tenantId.value,
        expectedRevision: provider.value?.revision ?? null,
        config: configPayload()
      });
      await refresh();
      await choose(code);
      editorSection.value = "verification";
    }

    function draftSnapshot() {
      return JSON.stringify([draft.value, ticketParams.value, ticketHeaders.value]);
    }

    function parseMap(input) {
      if (!input.trim()) return null;
      let map;
      try {
        map = JSON.parse(input);
      } catch {
        throw new Error("票据固定参数和请求头必须填写 JSON 对象");
      }
      if (!map || typeof map !== "object" || Array.isArray(map) || Object.values(map).some(value => typeof value !== "string")) {
        throw new Error("票据固定参数和请求头只支持字符串键值");
      }
      return map;
    }

    function configPayload() {
      const value = draft.value;
      return {
        ...value,
        displayNamePath: value.displayNamePath || null,
        emailPath: value.emailPath || null,
        jwksUrl: ["JWT", "OIDC"].includes(value.protocol) ? value.jwksUrl || null : null,
        issuer: value.issuer || null,
        audience: value.audience || null,
        publicKey: value.protocol === "JWT" && !value.jwksUrl ? value.publicKey : null,
        ticket: value.protocol === "TICKET"
          ? { ...value.ticket, secretRef: value.ticket.secretRef || null, clientId: value.ticket.clientId || null,
            requestFormat: value.ticket.method === "GET" ? null : value.ticket.requestFormat,
            requestParameters: parseMap(ticketParams.value), requestHeaders: parseMap(ticketHeaders.value) } : null,
        sessionToken: value.protocol === "SESSION_TOKEN"
          ? {
              ...value.sessionToken,
              headerScheme: value.sessionToken.headerScheme || null,
              activePath: value.sessionToken.activePath || null,
              issuerPath: value.sessionToken.issuerPath || null,
              audiencePath: value.sessionToken.audiencePath || null,
              expiresAtPath: value.sessionToken.expiresAtPath || null,
              portalOrigin: value.sessionToken.portalOrigin || null
            }
          : null,
        oidc: value.protocol === "OIDC"
          ? { ...value.oidc, secretRef: value.oidc.secretRef || null, userInfoEndpoint: value.oidc.userInfoEndpoint || null } : null
      };
    }

    async function testConnection() {
      connection.value = await write(route(sourceCode.value, "connection"), "POST", { revision: provider.value.revision });
    }

    async function test() {
      if (provider.value.draft.protocol === "OIDC") {
        await beginOidc(sourceCode.value, provider.value.revision);
        return;
      }
      const value = credential.value;
      credential.value = "";
      testResult.value = await write(route(sourceCode.value, "test"), "POST", {
        revision: provider.value.revision, credential: value
      });
      await refresh();
    }

    async function publish() {
      await write(route(sourceCode.value, "publish"), "POST", { revision: provider.value.revision });
      await refresh();
      await choose(sourceCode.value);
    }

    async function activate(enabled, revision = null) {
      await write(route(sourceCode.value, "active"), "PUT", { revision, enabled });
      await refresh();
      await choose(sourceCode.value);
    }

    const draftChanged = computed(() => editor.value && savedPayload.value !== draftSnapshot());
    const canPublish = computed(() => provider.value?.testPassed && !draftChanged.value
      && !versions.value.some(version => version.revision === provider.value.revision));

    onMounted(() => run(async () => {
      await refresh();
      policy.value = settings.value.policy ? { ...settings.value.policy } : null;
      tenants.value = await apiRequest(base + "/tenants");
      const callback = takeOidcCallback(true);
      if (callback) {
        if (callback.payload) {
          await choose(callback.payload.providerCode);
          editor.value = true;
          editorSection.value = "verification";
        }
        testResult.value = await finishOidc(callback);
        await refresh();
      }
    }));
    return {
      settings, section, selectSection, health, tenants, policy, savePolicy, policyLabels, protocolLabels, protocolDescriptions, auditLabels,
      confirmation, settleConfirmation, deleteSource,
      editor, editorSection, editSource, closeEditor, sourceCode, provider, draft, newCode, tenantId, credential,
      platformOrigin: window.location.origin,
      ticketParams, ticketHeaders, testResult, connection, testConnection, versions, historyRevision, selectedVersion,
      busy, error, notice, run, refresh, refreshAudit, saveDraft, test, publish, activate, canPublish, draftChanged, events
    };
  }
};
