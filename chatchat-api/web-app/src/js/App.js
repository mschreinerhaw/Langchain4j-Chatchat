import {
  clearPortalRequest, iframeTransport, matchesPortalMessage, portalNonce, receivePortalToken,
  requestedIframe, requestedOpenPage, requestedPortalProvider, sendPortalMessage,
} from "../services/portalLogin";
import SystemAuthView from "../views/SystemAuthView.vue";
import AssistantLayout from "../components/AssistantLayout.vue";
import RightPanel from "../components/RightPanel.vue";
import LoginView from "../views/LoginView.vue";
import WorkspacesView from "../views/WorkspacesView.vue";
import BusinessWorkspaceNavigation from "../components/BusinessWorkspaceNavigation.vue";
import AsyncViewState from "../components/AsyncViewState.vue";
import { defineAsyncComponent } from "vue";
import { Check, Layers3, Plus } from "@lucide/vue";
import {
  actAgentTodo,
  addUserFavorite,
  AUTH_REQUIRED_EVENT,
  clearAuthSession,
  deleteConversationHistory,
  fetchAgentTodos,
  fetchConversationDetail,
  fetchConversationHistory,
  fetchConversationHistoryPage,
  fetchCurrentEnterpriseUser,
  fetchEnterpriseMenus,
  fetchLoginOptions,
  fetchOpenPage,
  fetchTrendSemanticConfig,
  fetchWorkbenchShortcuts,
  getStoredAuthSession,
  killRuntimeTask,
  loginExternal,
  openPageSession,
  removeUserFavorite,
  renameConversationHistory,
  storeAuthSession,
  logoutExternal,
  logoutOpenPage,
} from "../services/api";
import { notifyAgentTaskCancelled, onAgentTaskCancelled } from "./utils/agentTaskEvents";
import { clearChatRuntimeState, mergeChatRuntimeState } from "./utils/chatRuntimeState";
import { configureTrendSemantics } from "./utils/trendSemantics";
import { errorMessage } from "./utils/uiFormatters";
import floatingDrag from "./directives/floatingDrag";
import { permissionSections } from "./utils/permissionWorkspace";
import {
  fetchWorkspaces,
  fetchWorkspaceManifest,
  fetchWorkspacePreferences,
  saveWorkspacePreferences,
} from "../services/api";
import {
  parseWorkspaceRoute,
  chooseWorkspace,
  setWorkspaceContext,
} from "./utils/workspaceContext";
import "../styles/app.css";
import "../styles/components/dialog-close.css";

const USER_ID = "mx_48991534";
const IDLE_LOGOUT_MS = 30 * 60 * 1000;
const ACTIVITY_THROTTLE_MS = 1000;
const TODO_REFRESH_MS = 30000;
const HISTORY_PAGE_SIZE = 30;
const historyScope = (vm) => JSON.stringify([vm.tenantId, vm.userId, vm.currentWorkspace?.workspaceId]);
const ACTIVITY_EVENTS = [
  "click",
  "keydown",
  "mousemove",
  "mousedown",
  "scroll",
  "touchstart",
  "wheel",
];
const DEFAULT_VIEW = "chat";
const LOGIN_ROUTE = "login";
const REDIRECT_VIEW_KEY = "chatchat.auth.redirectView";
const asyncView = (loader) =>
  defineAsyncComponent({
    loader,
    loadingComponent: AsyncViewState,
    errorComponent: AsyncViewState,
    delay: 120,
    timeout: 30000,
    suspensible: false,
  });
const BusinessWorkspaceView = asyncView(() => import("../views/BusinessWorkspaceView.vue"));
const ChatAssistantView = asyncView(() => import("../views/ChatAssistantView.vue"));
const CapabilityMarketView = asyncView(() => import("../views/CapabilityMarketView.vue"));
const AiSearchView = asyncView(() => import("../views/AiSearchView.vue"));

const LibraryView = asyncView(() => import("../views/LibraryView.vue"));
const FavoritesView = asyncView(() => import("../views/FavoritesView.vue"));
const McpCenterView = asyncView(() => import("../views/McpCenterView.vue"));
const DataScienceView = asyncView(() => import("../views/DataScienceView.vue"));
const SqlStudioView = asyncView(() => import("../views/SqlStudioView.vue"));
const DataExplorationView = asyncView(() => import("../views/DataExplorationView.vue"));
const DomainSkillsView = asyncView(() => import("../views/DomainSkillsView.vue"));
const AgentWorkshopView = asyncView(() => import("../views/AgentWorkshopView.vue"));
const AgentScheduleView = asyncView(() => import("../views/AgentScheduleView.vue"));
const RetrievalRulesView = asyncView(() => import("../views/RetrievalRulesView.vue"));
const EvidenceDebuggerView = asyncView(() => import("../views/EvidenceDebuggerView.vue"));
const SystemUsersView = asyncView(() => import("../views/SystemUsersView.vue"));
const SystemOrganizationsView = asyncView(() => import("../views/SystemOrganizationsView.vue"));
const PermissionConsoleView = asyncView(() => import("../views/PermissionConsoleView.vue"));
const SystemLoginAuditView = asyncView(() => import("../views/PermissionAuditView.vue"));
const SharedSpaceView = asyncView(() => import("../views/SharedSpaceView.vue"));
const ReportWatermarkView = asyncView(() => import("../views/ReportWatermarkView.vue"));
const WorkspaceSettingsView = asyncView(() => import("../views/WorkspaceSettingsView.vue"));
const ModelManagementView = asyncView(() => import("../views/ModelManagementView.vue"));
const TasksView = asyncView(() => import("../views/TasksView.vue"));
const AccessDeniedView = asyncView(() => import("../views/AccessDeniedView.vue"));
const DATA_SCIENCE_TABS = {
  dataScience: "environment",
  dataScienceEnvironment: "environment",
  dataScienceDevelop: "develop",
  dataScienceData: "data",
  dataScienceScripts: "scripts",
};
const views = {
  workspaces: WorkspaceSettingsView,
  chat: ChatAssistantView,
  businessHome: BusinessWorkspaceView,
  search: AiSearchView,

  market: CapabilityMarketView,
  favorites: FavoritesView,
  library: LibraryView,
  mcp: McpCenterView,
  dataScience: DataScienceView,
  dataScienceEnvironment: DataScienceView,
  dataScienceDevelop: DataScienceView,
  dataScienceData: DataScienceView,
  dataScienceScripts: DataScienceView,
  dataScienceSkills: DomainSkillsView,
  sqlStudio: SqlStudioView,
  dataExploration: DataExplorationView,
  agents: AgentWorkshopView,
  schedules: AgentScheduleView,
  rules: RetrievalRulesView,
  debugger: EvidenceDebuggerView,
  tasks: TasksView,
  system: SystemUsersView,
  systemUsers: SystemUsersView,
  systemOrganizations: SystemOrganizationsView,
  systemRoles: PermissionConsoleView,
  systemLogins: SystemLoginAuditView,
  systemAuth: SystemAuthView,
  systemReportWatermark: ReportWatermarkView,
  systemSpaces: SharedSpaceView,
  systemResources: PermissionConsoleView,
  toolPublications: asyncView(() => import("../views/ToolPublicationsView.vue")),
  toolCategories: asyncView(() => import("../views/ToolCategoriesView.vue")),
  models: ModelManagementView,
};

function currentHashRoute() {
  let decoded;
  try {
    decoded = decodeURIComponent(window.location.hash || "");
  } catch (_) {
    return "";
  }
  return decoded.replace(/^#\/?/, "").split("?")[0].trim();
}

function viewFromHash() {
  const workspaceRoute = parseWorkspaceRoute(window.location.hash || "");
  if (workspaceRoute.workspaceId) return workspaceRoute.pageId;
  const route = currentHashRoute();
  if (route === "dataScience") return "dataScienceEnvironment";
  if (route === "system") return "systemUsers";
  return views[route] ? route : "";
}

function isAuthenticatedSession(session) {
  return !!session?.token;
}

function resolveSessionTenantId(session, fallbackUserId = USER_ID) {
  const user = session?.user || {};
  return user.tenantId || user.tenant_id || session?.tenantId || fallbackUserId;
}

export default {
  name: "App",
  components: {
    AssistantLayout,
    BusinessWorkspaceNavigation,
    AsyncViewState,
    Check,
    Layers3,
    LoginView,
    Plus,
    RightPanel,
    WorkspacesView,
  },
  directives: {
    floatingDrag,
  },
  data() {
    const storedAuthSession = getStoredAuthSession();
    const authSession = isAuthenticatedSession(storedAuthSession) ? storedAuthSession : null;
    const sessionUser = authSession?.user || {};
    return {
      authSession,
      portalProviderCode: requestedPortalProvider(),
      portalIframe: requestedIframe(),
      openPageCode: requestedOpenPage(),
      iframeLayout: null,
      iframeStatus: "正在连接第三方系统",
      iframeError: "",
      iframeBusy: false,
      iframeAttempt: null,
      iframePending: null,
      iframeActive: null,
      iframeRenewal: null,
      activeView: authSession ? viewFromHash() || DEFAULT_VIEW : DEFAULT_VIEW,
      userId: sessionUser.username || sessionUser.id || USER_ID,
      tenantId: resolveSessionTenantId(
        authSession,
        sessionUser.username || sessionUser.id || USER_ID
      ),
      tenantName: sessionUser.tenantName || sessionUser.tenant_name || "",
      historyLoading: false,
      historyRequestSerial: 0,
      historyDeleting: false,
      historyError: "",
      conversationHistory: [],
      historyHasMore: true,
      historyNextPage: 0,
      historyManagerItems: [],
      historyManagerTotal: 0,
      historyManagerPage: 1,
      historyManagerPageSize: 10,
      historyManagerPageCount: 1,
      historyManagerLoading: false,
      historyManagerRequestSerial: 0,
      historyManagerKeyword: "",
      favoriteConversationIds: [],
      favoriteConversationRecordIds: {},
      favoriteSavingIds: {},
      todoLoading: false,
      todoError: "",
      runtimeTodos: [],
      todoRefreshTimer: null,
      todoKillTimer: null,
      todoActionLoadingIds: {},
      selectedConversation: null,
      pendingChatDraft: null,
      pendingDocumentShortcut: null,

      activeHistoryId: "",
      idleLogoutTimer: null,
      stopAgentTaskCancelledListener: null,
      lastActivityAt: Date.now(),
      navItems: [],
      menuAuthorizationReady: false,
      workspaceItems: [],
      currentWorkspace: null,
      workspacePages: [],
      workspaceContexts: {},
      workspaceNavigationSerial: 0,
      workspaceBootstrapSerial: 0,
      workspaceLoading: false,
      workspaceError: "",
      workspaceReady: false,
      showWorkspaceSelection: false,
      workspacePreference: {},
      workspaceNotice: "",
      workspaceSaving: false,
      businessPanel: "chat",
    };
  },
  computed: {
    chatView() {
      return this.currentWorkspace?.workspaceId === 'business' ? 'businessHome' : 'chat';
    },
    workspaceContext() {
      return this.currentWorkspace
        ? {
            tenantId: this.tenantId,
            userId: this.authSession?.user?.id,
            workspaceId: this.currentWorkspace.workspaceId,
            configVersion: this.currentWorkspace.configVersion,
          }
        : null;
    },
    workspaceComponentKey() {
      const page = this.workspacePages.find((candidate) => candidate.id === this.activeView);
      const component = views[page?.componentKey || this.activeView];
      const stateDomain =
        Object.keys(views).find((key) => views[key] === component) || this.activeView;
      return `${this.tenantId}:${this.authSession?.user?.id}:${this.currentWorkspace?.workspaceId}:${stateDomain}${['systemRoles','systemResources'].includes(this.activeView)?':'+this.activeView:''}`;
    },
    visibleNavItems() {
      if(this.currentWorkspace?.workspaceId==='permissions'){
        const ids=new Set();const walk=items=>items.forEach(item=>{ids.add(item.id);if(item.children)walk(item.children);});
        this.navItems.forEach(group=>walk(group.items || []));
        return [{id:'permissions',label:'权限管理',items:permissionSections.filter(section=>ids.has(section.id))}];
      }
      return this.navItems
        .map((group) => ({
          ...group,
          items: Array.isArray(group.items)
            ? group.items
                .filter((item) => item.id !== "debugger")
                .map((item) => ({
                  ...item,
                  children: Array.isArray(item.children) ? item.children : undefined,
                }))
            : [],
        }))
        .filter((group) => group.items.length > 0);
    },
    activeComponent() {
      if (!this.menuAuthorizationReady) {
        return AsyncViewState;
      }
      const page = this.workspacePages?.find((candidate) => candidate.id === this.activeView);
      return this.canAccessView(this.activeView)
        ? views[page?.componentKey || this.activeView] || AccessDeniedView
        : AccessDeniedView;
    },
    activeComponentProps() {
      if(['systemRoles','systemResources'].includes(this.activeView))return {mode:this.activeView==='systemRoles'?'roles':'resources'};
      const pageProps =
        this.workspacePages?.find((page) => page.id === this.activeView)?.props || {};
      if (this.activeView === "workspaces")
        return {};
      return ["chat", "businessHome"].includes(this.activeView)
        ? {
            ...pageProps,
            ...(this.activeView === "businessHome"
              ? { panel: this.businessPanel } : {}),
            userId: this.userId,
            tenantId: this.tenantId,
            selectedConversation: this.selectedConversation,
            pendingDraft: this.pendingChatDraft,
            workspaceContext: this.workspaceContext,
          }
        : {
            ...pageProps,
            userId: this.userId,
            tenantId: this.tenantId,
            workspaceContext: this.workspaceContext,
            ...(DATA_SCIENCE_TABS[this.activeView]
              ? { initialTab: DATA_SCIENCE_TABS[this.activeView] }
              : {}),
            ...(this.activeView === "tasks" ? { tenantName: this.tenantName } : {}),

            ...(this.activeView === "agents"
              ? {
                  chatAvailable: this.canAccessView("chat"),
                }
              : {}),
            pendingDocumentShortcut:
              this.activeView === "search" ? this.pendingDocumentShortcut : null,
          };
    },
    recentConversations() {
      return this.conversationHistory.map((conversation) =>
        this.normalizeHistoryConversationStatus(conversation)
      );
    },
  },
  watch: {
    authSession(session) {
      if (!isAuthenticatedSession(session)) {
        this.handleUnauthenticated();
      }
    },
  },
  mounted() {
    window.addEventListener("hashchange", this.handleHashChange);
    window.addEventListener("focus", this.refreshAuthSession);
    window.addEventListener(AUTH_REQUIRED_EVENT, this.handleAuthRequired);
    this.stopAgentTaskCancelledListener = onAgentTaskCancelled(this.handleAgentTaskCancelled);
    if (this.portalIframe) {
      window.addEventListener("message", this.handleIframeMessage);
      this.connectIframe();
      return;
    }
    if (this.portalProviderCode) return;
    if (isAuthenticatedSession(this.authSession)) {
      this.loadTrendSemanticConfig();
      this.refreshAuthSession();
      this.loadConversationHistory({ suppressError: true });
      this.loadFavoriteConversationIds();
      this.loadRuntimeTodos({ silent: true, suppressError: true });
      this.startTodoRefresh();
      if (!this.authSession?.embedded) {
        this.startIdleLogoutWatcher();
      }
      return;
    }
    this.handleUnauthenticated();
  },
  beforeUnmount() {
    window.removeEventListener("message", this.handleIframeMessage);
    this.iframeAttempt?.abort();
    window.clearTimeout(this.iframeRenewal);
    window.removeEventListener("hashchange", this.handleHashChange);
    window.removeEventListener("focus", this.refreshAuthSession);
    window.removeEventListener(AUTH_REQUIRED_EVENT, this.handleAuthRequired);
    if (this.stopAgentTaskCancelledListener) {
      this.stopAgentTaskCancelledListener();
      this.stopAgentTaskCancelledListener = null;
    }
    this.stopIdleLogoutWatcher();
    this.stopTodoRefresh();
    this.stopTodoTimeoutKill();
  },
  methods: {
    async loadWorkspaces({ requestedView = "", selectedWorkspaceId = "", background = false } = {}) {
      if (!isAuthenticatedSession(this.authSession)) return;
      if (background && this.workspaceLoading) return;
      const bootstrap = (this.workspaceBootstrapSerial = (this.workspaceBootstrapSerial || 0) + 1);
      const navigation = this.workspaceNavigationSerial;
      const identity = this.authSession.user.id;
      if (!background) {
        this.workspaceLoading = true;
        this.workspaceError = "";
      }
      const isCurrent = () => bootstrap === this.workspaceBootstrapSerial
        && navigation === this.workspaceNavigationSerial && identity === this.authSession?.user?.id;
      try {
        const [items, preference] = await Promise.all([
          fetchWorkspaces(),
          fetchWorkspacePreferences(),
        ]);
        if (!isCurrent()) return;
        this.workspaceItems = items;
        this.workspacePreference = preference;
        const route = parseWorkspaceRoute(window.location.hash || "");
        const target = selectedWorkspaceId
          ? items.find((item) => item.workspaceId === selectedWorkspaceId)
          : chooseWorkspace(items, route, preference);
        if (!target || route.invalid) {
          this.workspaceError =
            selectedWorkspaceId || route.workspaceId || route.invalid
              ? "无权访问此工作空间或地址无效"
              : "当前账户没有可用工作空间";
          this.showWorkspaceSelection = true;
          this.navItems = [];
          this.workspaceReady = false;
          return;
        }
        const page = selectedWorkspaceId ? "" : route.pageId || requestedView || route.legacyView;
        if (background) await this.switchWorkspace(target.workspaceId, page, { background: true });
        else await this.switchWorkspace(target.workspaceId, page);
      } catch (error) {
        if (!isCurrent() || background) return;
        this.workspaceError = errorMessage(error, "工作空间加载失败");
        this.navItems = [];
        this.workspaceReady = false;
        this.showWorkspaceSelection = true;
      } finally {
        if (!background && isCurrent()) this.workspaceLoading = false;
      }
    },
    async switchWorkspace(id, requestedPage = "", { background = false } = {}) {
      const serial = ++this.workspaceNavigationSerial;
      const identity = this.authSession?.user?.id;
      if (!background) {
        this.workspaceLoading = true;
        this.workspaceError = "";
      }
      const isCurrent = () => serial === this.workspaceNavigationSerial
        && identity === this.authSession?.user?.id && !!this.authSession;
      try {
        // Share the async view's load so the navigation and its content can render together.
        const businessView = id === "business" ? BusinessWorkspaceView.__asyncLoader().catch(() => {}) : null;
        const [loaded] = await Promise.all([fetchWorkspaceManifest(id), businessView]);
        if (!isCurrent()) return;
        const manifest = loaded.manifest;
        const pages = manifest.pages.filter((page) => views[page.componentKey]);
        if (pages.length === 0) throw Object.assign(new Error("当前工作空间没有授权页面"), { status: 403 });
        if (
          !background &&
          parseWorkspaceRoute(window.location.hash || "").workspaceId &&
          requestedPage &&
          !pages.some((page) => page.id === requestedPage)
        )
          throw new Error("无权访问该工作空间页面");
        const from = this.currentWorkspace?.workspaceId;
        if (from && from !== id)
          this.workspaceContexts[from] = {
            activeView: this.activeView,
            selectedConversation: this.selectedConversation,
            activeHistoryId: this.activeHistoryId,
            pendingChatDraft: this.pendingChatDraft,
            pendingDocumentShortcut: this.pendingDocumentShortcut,
          };
        const saved = this.workspaceContexts[id] || {};
        // A sidebar selection may arrive while the initial workspace manifest loads.
        // Preserve it for the first workspace; later workspace switches use their own saved context.
        const initialSelection = !from ? this.selectedConversation : null;
        const pageIds = new Set(pages.map((page) => page.id));
        const selected = [
          initialSelection ? "chat" : requestedPage,
          saved.activeView,
          manifest.entryPage,
          pages[0].id,
        ].find((page) => pageIds.has(page));
        const convert = (node) => {
          const children = node.children.map(convert).filter(Boolean);
          const page = pages.find((candidate) => candidate.menuCode === node.id);
          if (!page && !children.length) return null;
          return {
            id: page?.id || node.id,
            label: node.title,
            icon: node.icon,
            ...(children.length ? { children } : {}),
          };
        };
        this.currentWorkspace = manifest;
        this.workspacePages = pages;
        this.navItems = loaded.menus
          .map((group) => {
            const direct = pages.some((page) => page.menuCode === group.id)
              ? [group]
              : group.children;
            const studioRoot =
              manifest.layoutType === "studio" && direct.length === 1 && direct[0].children?.length
                ? direct[0]
                : null;
            return {
              id: group.id,
              label: studioRoot ? manifest.name : group.title,
              items: (studioRoot ? studioRoot.children : direct).map(convert).filter(Boolean),
            };
          })
          .filter((group) => group.items.length);
        if (from !== id) {
          this.businessPanel = "chat";
          this.historyRequestSerial = (this.historyRequestSerial || 0) + 1;
          this.historyManagerRequestSerial = (this.historyManagerRequestSerial || 0) + 1;
          this.conversationHistory = [];
          this.historyNextPage = 0;
          this.historyHasMore = true;
          this.historyLoading = false;
          this.historyManagerItems = [];
          this.historyManagerTotal = 0;
          this.historyManagerLoading = false;
          this.selectedConversation = saved.selectedConversation || initialSelection || null;
          this.activeHistoryId = saved.activeHistoryId || initialSelection?.id || "";
          this.pendingChatDraft = saved.pendingChatDraft || null;
          this.pendingDocumentShortcut = saved.pendingDocumentShortcut || null;
        }
        this.activeView = selected;
        this.workspaceReady = true;
        this.workspaceError = "";
        this.menuAuthorizationReady = true;
        this.showWorkspaceSelection = false;
        setWorkspaceContext({
          tenantId: this.tenantId,
          userId: identity,
          workspaceId: id,
          configVersion: manifest.configVersion,
        });
        this.setHashRoute(`w/${id}/${selected}`);
        if (!background || from !== id) saveWorkspacePreferences({ lastWorkspaceId: id }).catch(() => {});
        if (from !== id) this.loadConversationHistory?.({ suppressError: true });
      } catch (error) {
        if (isCurrent() && (!background || [401, 403, 404].includes(error.status))) {
          this.workspaceError = errorMessage(error, "工作空间切换失败");
          if (background) {
            this.workspaceReady = false;
            this.navItems = [];
          }
          if (!this.workspaceReady) this.showWorkspaceSelection = true;
        }
      } finally {
        if (!background && isCurrent()) this.workspaceLoading = false;
      }
    },
    async switchWorkspaceFromAccount(id, event) {
      const account = event.currentTarget.closest(".user-account");
      if (id !== this.currentWorkspace?.workspaceId) await this.switchWorkspace(id);
      if (account?.isConnected) account.open = false;
    },
    openWorkspaceSelection() {
      return this.switchWorkspace("zhice", "workspaces");
    },
    async useDefaultWorkspace(id) {
      if (this.workspaceSaving) return;
      this.workspaceSaving = true;
      this.workspaceError = "";
      this.workspaceNotice = "";
      const identity = this.authSession?.user?.id;
      try {
        const preference = await saveWorkspacePreferences({ defaultWorkspaceId: id });
        if (identity !== this.authSession?.user?.id) return;
        this.workspacePreference = preference;
        this.workspaceNotice = "默认登录空间已保存，下次登录生效。";
      } catch (error) {
        if (identity === this.authSession?.user?.id)
          this.workspaceError = errorMessage(error, "默认工作空间保存失败");
      } finally {
        if (identity === this.authSession?.user?.id) this.workspaceSaving = false;
      }
    },
    async loadEnterpriseMenus({ reconcileRoute = true } = {}) {
      if (!isAuthenticatedSession(this.authSession)) return;
      if (this.workspaceReady && this.currentWorkspace) {
        await this.switchWorkspace(this.currentWorkspace.workspaceId, this.activeView);
        return;
      }
      try {
        const groups = await fetchEnterpriseMenus();
        const toNavItem = (node) => {
          if (!node?.id || !views[node.id]) return null;
          const children = (Array.isArray(node.children) ? node.children : [])
            .map(toNavItem)
            .filter(Boolean);
          return {
            id: node.id,
            label: node.title || node.id,
            icon: node.icon || "grid",
            ...(children.length ? { children } : {}),
          };
        };
        const configured = (Array.isArray(groups) ? groups : [])
          .map((group) => ({
            id: group.id,
            label: group.title || group.id,
            items: (Array.isArray(group.children) ? group.children : [])
              .map(toNavItem)
              .filter(Boolean),
          }))
          .filter((group) => group.items.length > 0);
        if (Array.isArray(groups)) {
          this.navItems = configured;
          if (reconcileRoute) {
            this.reconcileAuthorizedRoute();
          }
        }
      } catch (_) {
        this.navItems = [];
      } finally {
        this.menuAuthorizationReady = true;
      }
    },
    loadTrendSemanticConfig() {
      fetchTrendSemanticConfig()
        .then((config) => configureTrendSemantics(config))
        .catch(() => {
          // Keep built-in defaults during transient configuration failures.
        });
    },
    hasPermission(permissionCode) {
      const user = this.authSession?.user || {};
      if (!Array.isArray(user.permissionCodes)) {
        return false;
      }
      return user.permissionCodes.includes(permissionCode);
    },
    canAccessView(view) {
      if (!views[view]) return false;
      if (this.workspaceReady && !this.workspacePages.some((page) => page.id === view))
        return false;
      const contains = (items) =>
        (Array.isArray(items) ? items : []).some(
          (item) => item?.id === view || contains(item?.children)
        );
      return this.navItems.some((group) => contains(group?.items));
    },
    firstAccessibleView() {
      const firstView = (items) => {
        for (const item of Array.isArray(items) ? items : []) {
          if (item?.id && views[item.id]) return item.id;
          const child = firstView(item?.children);
          if (child) return child;
        }
        return "";
      };
      for (const group of this.navItems) {
        const view = firstView(group?.items);
        if (view) return view;
      }
      return "";
    },
    async refreshAuthSession() {
      if (this.openPageCode || this.portalProviderCode || !isAuthenticatedSession(this.authSession)) return;
      const requestedSession = this.authSession;
      try {
        const user = await fetchCurrentEnterpriseUser();
        if (this.authSession?.token !== requestedSession.token) return;
        if (!user?.id) return;
        const session = { ...this.authSession, user };
        this.authSession = session;
        this.tenantId = resolveSessionTenantId(session, this.userId);
        this.tenantName = user.tenantName || user.tenant_name || "";
        storeAuthSession(session);
        await this.loadWorkspaces(this.workspaceReady ? { background: true } : undefined);
        if (!this.canAccessView(this.activeView)) {
          const fallback = this.firstAccessibleView();
          if (fallback) this.navigateToView(fallback);
        }
      } catch (_) {
        // 认证失效由统一的 AUTH_REQUIRED_EVENT 处理；临时网络错误保留当前会话。
      }
    },
    async connectIframe(renew = false) {
      if (this.iframeBusy) return;
      window.clearTimeout(this.iframeRenewal);
      const previous = this.authSession;
      this.iframeBusy = true;
      this.iframeError = "";
      this.iframeStatus = "正在连接第三方系统";
      const attempt = new AbortController();
      this.iframeAttempt = attempt;
      let transport;
      let nonce;
      let candidate;
      try {
        const openPage = this.openPageCode ? await fetchOpenPage(this.openPageCode) : null;
        const provider = openPage
          ? { ...openPage, embed: { ...openPage.layout, enabled: true } }
          : (await fetchLoginOptions()).providers.find(source => source.code === requestedPortalProvider());
        transport = iframeTransport(provider);
        if (!transport) throw new Error("此认证源未授权 iframe 接入");
        nonce = portalNonce();
        this.iframePending = { origin: transport.origin, code: transport.code, nonce };
        this.iframeStatus = "正在获取登录凭证";
        const credential = await receivePortalToken(provider, attempt.signal, {
          transport, nonce, type: renew ? "lingdong:refresh-required" : "lingdong:login-ready"
        });
        this.iframeStatus = "正在验证身份";
        if (openPage) {
          const session = await openPageSession(credential, attempt.signal);
          if (session.code !== openPage.code || session.workspace !== openPage.workspace || session.page !== openPage.page) {
            throw new Error("访问凭证与当前开放页面不匹配");
          }
          candidate = session;
        } else {
          candidate = await loginExternal({ providerCode: provider.code, credential, mode: "iframe", portalOrigin: transport.origin });
        }
        if (attempt.signal.aborted) return;
        if (!isAuthenticatedSession(candidate) || !Number.isFinite(Date.parse(candidate.expiresAt))) {
          throw new Error("第三方登录未返回有效会话");
        }
        if (previous && (previous.user.id !== candidate.user.id || previous.user.tenantId !== candidate.user.tenantId)) {
          throw new Error("第三方用户已切换，请重新加载此页面");
        }
        this.iframeLayout = provider.embed;
        this.iframeActive = this.iframePending;
        storeAuthSession(candidate);
        const session = candidate;
        candidate = null;
        if (previous) {
          this.authSession = session;
          if (!openPage) logoutExternal(previous.token).catch(() => {});
        } else {
          if (openPage) window.history.replaceState(null, "", "#/w/" + openPage.workspace + "/" + openPage.page);
          this.iframeStatus = "正在初始化 AI 平台";
          await this.handleLoginSuccess(session, openPage?.workspace);
          if (openPage && (!this.workspaceReady || this.activeView !== openPage.page)) {
            throw new Error(this.workspaceError || "当前开放页面无法加载");
          }
        }
        if (attempt.signal.aborted) return;
        this.iframeStatus = "认证成功";
        sendPortalMessage(transport, "lingdong:login-success", nonce);
        this.iframeRenewal = window.setTimeout(() => this.connectIframe(true),
          Math.max(1000, Date.parse(session.expiresAt) - Date.now() - 12_000));
      } catch (error) {
        if (attempt.signal.aborted) return;
        this.iframeError = error.message || "第三方认证失败";
        if (transport && nonce) sendPortalMessage(transport, renew ? "lingdong:session-expired" : "lingdong:login-error", nonce);
        if (previous || this.authSession) await this.handleLogout().catch(() => {});
      } finally {
        if (candidate?.token) (this.openPageCode ? logoutOpenPage : logoutExternal)(candidate.token).catch(() => {});
        if (this.iframeAttempt === attempt) {
          this.iframeAttempt = null;
          this.iframePending = null;
          this.iframeBusy = false;
        }
      }
    },
    async handleIframeMessage(event) {
      const peer = window.parent;
      const match = [this.iframeActive, this.iframePending].find(connection => connection?.nonce
        && matchesPortalMessage({ peer, origin: connection.origin, code: connection.code },
          event, "lingdong:logout", connection.nonce));
      if (!match) return;
      const { origin, code, nonce } = match;
      const transport = { peer, origin, code };
      this.iframeActive = null;
      this.iframePending = null;
      try {
        await this.handleLogout();
        sendPortalMessage(transport, "lingdong:logout-success", nonce);
      } catch {
        sendPortalMessage(transport, "lingdong:login-error", nonce);
      }
    },
    async handleLoginSuccess(session, selectedWorkspaceId = "") {
      if (!isAuthenticatedSession(session)) {
        this.handleUnauthenticated();
        return;
      }
      if (this.portalProviderCode && !this.portalIframe) {
        clearPortalRequest();
        this.portalProviderCode = null;
      }
      this.authSession = session;
      this.menuAuthorizationReady = false;
      const sessionUser = session?.user || {};
      this.userId = sessionUser.username || sessionUser.id || USER_ID;
      this.tenantId = resolveSessionTenantId(session, this.userId);
      this.tenantName = sessionUser.tenantName || sessionUser.tenant_name || "";
      this.loadTrendSemanticConfig();
      const requestedView = this.portalIframe ? viewFromHash() : this.consumeRedirectView() || viewFromHash();
      await this.loadWorkspaces(
        selectedWorkspaceId ? { selectedWorkspaceId, requestedView } : { requestedView }
      );
      if (session?.embedded || this.portalIframe) {
        this.stopIdleLogoutWatcher();
      } else {
        this.startIdleLogoutWatcher();
      }
      this.loadConversationHistory({ suppressError: true });
      this.loadFavoriteConversationIds();
      this.loadRuntimeTodos({ silent: true, suppressError: true });
      this.startTodoRefresh();
    },
    cancelPortalLogin() {
      clearPortalRequest();
      window.location.reload();
    },
    handleLogout() {
      const token = this.authSession?.token;
      if (this.portalIframe) {
        this.iframeAttempt?.abort();
        window.clearTimeout(this.iframeRenewal);
        this.iframeActive = null;
        this.iframeStatus = "会话已退出";
        this.handleUnauthenticated({ rememberView: false });
        return token ? (this.openPageCode ? logoutOpenPage : logoutExternal)(token) : Promise.resolve();
      }
      if (token?.startsWith("ext_")) {
        logoutExternal(token).catch(() => {});
      }
      this.handleUnauthenticated({ rememberView: false });
    },
    handleAuthRequired() {
      if (this.portalIframe) {
        if (!this.iframeBusy) this.connectIframe(true);
        return;
      }
      this.handleUnauthenticated();
    },
    handleUnauthenticated({ rememberView = true } = {}) {
      ++this.workspaceNavigationSerial;
      this.workspaceBootstrapSerial = (this.workspaceBootstrapSerial || 0) + 1;
      setWorkspaceContext(null);
      this.currentWorkspace = null;
      this.workspacePages = [];
      this.workspaceItems = [];
      this.workspacePreference = {};
      this.workspaceNotice = "";
      this.workspaceSaving = false;
      this.workspaceLoading = false;
      this.workspaceContexts = {};
      this.workspaceReady = false;
      this.showWorkspaceSelection = false;
      this.stopIdleLogoutWatcher();
      this.stopTodoRefresh();
      this.stopTodoTimeoutKill();
      clearAuthSession();
      this.authSession = null;
      this.userId = USER_ID;
      this.tenantId = USER_ID;
      this.tenantName = "";
      this.conversationHistory = [];
      this.favoriteConversationIds = [];
      this.favoriteConversationRecordIds = {};
      this.favoriteSavingIds = {};
      this.runtimeTodos = [];
      this.menuAuthorizationReady = false;
      this.todoActionLoadingIds = {};
      this.selectedConversation = null;
      this.activeHistoryId = "";
      if (!this.portalIframe) this.redirectToLogin(rememberView);
    },
    handleHashChange() {
      if (!isAuthenticatedSession(this.authSession)) {
        this.handleUnauthenticated();
        return;
      }
      if (this.openPageCode) {
        const expected = "#/w/" + this.authSession.workspace + "/" + this.authSession.page;
        if (window.location.hash !== expected) window.history.replaceState(null, "", expected);
        return;
      }
      const workspaceRoute = parseWorkspaceRoute(window.location.hash || "");
      if (workspaceRoute.invalid) {
        this.workspaceError = "Workspace address is invalid";
        this.showWorkspaceSelection = true;
        return;
      }
      const route = currentHashRoute();
      if (workspaceRoute.selection) {
        this.showWorkspaceSelection = true;
        return;
      }
      if (
        workspaceRoute.workspaceId &&
        workspaceRoute.workspaceId !== this.currentWorkspace?.workspaceId
      ) {
        this.switchWorkspace(workspaceRoute.workspaceId, workspaceRoute.pageId);
        return;
      }
      if (
        workspaceRoute.legacyView === 'dataExploration' && this.currentWorkspace?.workspaceId !== 'data-exploration'
      ) {
        this.switchWorkspace('data-exploration', 'dataExploration');
        return;
      }
      if (
        ((workspaceRoute.legacyView?.startsWith("dataScience") &&
          workspaceRoute.legacyView !== "dataScienceSkills") ||
          ['sqlStudio'].includes(workspaceRoute.legacyView)) &&
        this.currentWorkspace?.workspaceId !== "data-science"
      ) {
        this.switchWorkspace("data-science", workspaceRoute.legacyView);
        return;
      }
      if (
        workspaceRoute.legacyView &&
        this.currentWorkspace?.workspaceId === "data-science" &&
        !this.canAccessView(workspaceRoute.legacyView)
      ) {
        this.switchWorkspace("zhice", workspaceRoute.legacyView);
        return;
      }
      if (workspaceRoute.invalid) {
        this.workspaceError = "工作空间地址无效";
        this.showWorkspaceSelection = true;
        return;
      }
      this.showWorkspaceSelection = false;
      if (workspaceRoute.workspaceId) {
        if (!this.canAccessView(workspaceRoute.pageId)) {
          this.workspaceError = "Access to this workspace page is denied";
          this.showWorkspaceSelection = true;
          return;
        }
        this.activeView = workspaceRoute.pageId;
        if (workspaceRoute.workspaceId === "permissions" && /^#\/?w\/(?:permissions|zhice)\/(?:systemSkillRoles|permissionTools|system)(?:\?|$)/.test(window.location.hash)) {
          window.history.replaceState(window.history.state, "", `#/w/permissions/${workspaceRoute.pageId}`);
        }
        return;
      }
      if (route === LOGIN_ROUTE) {
        this.navigateToView(DEFAULT_VIEW);
        return;
      }
      const nextView = viewFromHash();
      if (nextView) {
        if (this.canAccessView(nextView)) {
          this.activeView = nextView;
        } else {
          const fallback = this.firstAccessibleView();
          if (fallback) this.navigateToView(fallback);
        }
      }
    },
    ensureAuthenticatedRoute() {
      const route = currentHashRoute();
      if (route === LOGIN_ROUTE || !viewFromHash()) {
        this.navigateToView(this.consumeRedirectView() || this.activeView || DEFAULT_VIEW);
      }
    },
    redirectToLogin(rememberView = true) {
      const targetView = rememberView ? viewFromHash() : "";
      if (!rememberView) sessionStorage.removeItem(REDIRECT_VIEW_KEY);
      if (targetView) {
        sessionStorage.setItem(REDIRECT_VIEW_KEY, targetView);
      }
      this.setHashRoute(LOGIN_ROUTE);
    },
    consumeRedirectView() {
      const value = sessionStorage.getItem(REDIRECT_VIEW_KEY);
      sessionStorage.removeItem(REDIRECT_VIEW_KEY);
      return views[value] ? value : "";
    },
    navigateToView(view) {
      const requested = view === "system" ? "systemUsers" : view === "chat" ? this.chatView : views[view] ? view : DEFAULT_VIEW;
      const nextView = this.canAccessView(requested) ? requested : this.firstAccessibleView();
      if (!nextView) {
        this.activeView = "";
        return;
      }
      this.activeView = nextView;
      this.setHashRoute(
        this.currentWorkspace ? `w/${this.currentWorkspace.workspaceId}/${nextView}` : nextView
      );
    },
    setHashRoute(route) {
      const queryStart = window.location.hash.indexOf('?');
      const explorationSelection = route.endsWith('/dataExploration') && /(^|\/)dataExploration$/.test(currentHashRoute()) && queryStart >= 0
        ? window.location.hash.slice(queryStart) : '';
      const nextHash = `#/${route}${explorationSelection}`;
      if (window.location.hash !== nextHash) {
        window.location.hash = nextHash;
      }
    },
    startIdleLogoutWatcher() {
      if (this.authSession?.embedded) {
        this.stopIdleLogoutWatcher();
        return;
      }
      this.stopIdleLogoutWatcher();
      this.lastActivityAt = Date.now();
      ACTIVITY_EVENTS.forEach((eventName) => {
        window.addEventListener(eventName, this.handleUserActivity, { passive: true });
      });
      this.scheduleIdleLogout();
    },
    stopIdleLogoutWatcher() {
      if (this.idleLogoutTimer) {
        window.clearTimeout(this.idleLogoutTimer);
        this.idleLogoutTimer = null;
      }
      ACTIVITY_EVENTS.forEach((eventName) => {
        window.removeEventListener(eventName, this.handleUserActivity);
      });
    },
    startTodoRefresh() {
      this.stopTodoRefresh();
      this.todoRefreshTimer = window.setInterval(() => {
        this.loadRuntimeTodos({ silent: true, suppressError: true });
      }, TODO_REFRESH_MS);
    },
    stopTodoRefresh() {
      if (this.todoRefreshTimer) {
        window.clearInterval(this.todoRefreshTimer);
        this.todoRefreshTimer = null;
      }
    },
    scheduleTodoTimeoutKill() {
      this.stopTodoTimeoutKill();
      const confirmationTodos = this.runtimeTodos
        .filter((todo) => todo?.todoType === "TOOL_CONFIRMATION" && todo.taskId && todo.expiredAt)
        .map((todo) => ({
          todo,
          expiresAt: new Date(todo.expiredAt).getTime(),
        }))
        .filter((item) => Number.isFinite(item.expiresAt));
      if (confirmationTodos.length === 0) {
        return;
      }
      const next = confirmationTodos.sort((left, right) => left.expiresAt - right.expiresAt)[0];
      const delay = Math.max(0, next.expiresAt - Date.now());
      this.todoKillTimer = window.setTimeout(() => {
        this.killExpiredConfirmationTodos();
      }, delay);
    },
    stopTodoTimeoutKill() {
      if (this.todoKillTimer) {
        window.clearTimeout(this.todoKillTimer);
        this.todoKillTimer = null;
      }
    },
    async killExpiredConfirmationTodos() {
      const expiredTodos = this.runtimeTodos.filter((todo) => {
        if (todo?.todoType !== "TOOL_CONFIRMATION" || !todo.taskId || !todo.expiredAt) {
          return false;
        }
        return new Date(todo.expiredAt).getTime() <= Date.now();
      });
      for (const todo of expiredTodos) {
        try {
          const killedTask = await killRuntimeTask(todo.taskId, todo.tenantId || this.tenantId);
          notifyAgentTaskCancelled({
            ...(killedTask || {}),
            taskId: todo.taskId,
            tenantId: todo.tenantId || this.tenantId,
            message: "该操作超过 3 分钟未确认，任务已自动取消。",
          });
        } catch (error) {
          this.todoError = error.message || "确认超时取消任务失败";
        }
      }
      await this.loadRuntimeTodos({ silent: true });
    },
    handleUserActivity() {
      if (!this.authSession) {
        return;
      }
      const now = Date.now();
      if (now - this.lastActivityAt < ACTIVITY_THROTTLE_MS) {
        return;
      }
      this.lastActivityAt = now;
      this.scheduleIdleLogout();
    },
    scheduleIdleLogout() {
      if (this.idleLogoutTimer) {
        window.clearTimeout(this.idleLogoutTimer);
      }
      this.idleLogoutTimer = window.setTimeout(() => {
        this.handleLogout();
      }, IDLE_LOGOUT_MS);
    },
    async loadConversationHistory(filters = {}) {
      const codes = this.authSession?.user?.permissionCodes;
      const historyPermission = this.currentWorkspace?.workspaceId === "business"
        ? "workspace:chat:conversation" : "capability:data-science:data";
      if (Array.isArray(codes) && !codes.includes(historyPermission) && !codes.includes("system:api:all")) {
        this.historyRequestSerial = (this.historyRequestSerial || 0) + 1;
        this.conversationHistory = [];
        this.historyLoading = false;
        return;
      }
      const { suppressError = false, append = false, ...historyFilters } = filters || {};
      if (append && (!this.historyHasMore || this.historyLoading)) {
        return;
      }
      const requestSerial = this.historyRequestSerial = (this.historyRequestSerial || 0) + 1;
      const scope = historyScope(this);
      const isCurrent = () => requestSerial === this.historyRequestSerial && scope === historyScope(this);
      const previousHistory = this.conversationHistory;
      this.historyLoading = true;
      this.historyError = "";
      try {
        const history = await fetchConversationHistory(this.userId, {
          tenantId: this.tenantId,
          limit: HISTORY_PAGE_SIZE,
          page: append ? this.historyNextPage : 0,
          ...historyFilters,
          ...(this.workspaceContext ? { workspaceContext: this.workspaceContext } : {}),
        });
        if (!isCurrent()) return;
        const page = (Array.isArray(history) ? history : []).map((conversation) =>
          mergeChatRuntimeState(conversation)
        );
        const nextHistory = append
          ? [...previousHistory, ...page].filter((conversation, index, items) => {
              const id = conversation.id || conversation.conversationId;
              return items.findIndex((item) => (item.id || item.conversationId) === id) === index;
            })
          : page;
        this.conversationHistory = nextHistory;
        this.historyNextPage = (append ? this.historyNextPage : 0) + 1;
        this.historyHasMore = page.length === HISTORY_PAGE_SIZE;
        if (!append) {
          this.resetActiveConversationWhenRemoved(previousHistory, nextHistory);
        }
      } catch (error) {
        if (!isCurrent()) return;
        if (!append) {
          this.conversationHistory = [];
          this.historyNextPage = 0;
          this.historyHasMore = true;
        }
        if (suppressError) {
          return;
        }
        this.historyError = error.message || "历史会话加载失败";
      } finally {
        if (isCurrent()) this.historyLoading = false;
      }
    },
    reconcileAuthorizedRoute(preferredView = "") {
      const requested = preferredView || this.activeView || viewFromHash() || DEFAULT_VIEW;
      this.navigateToView(requested);
    },
    loadMoreConversationHistory() {
      return this.loadConversationHistory({ append: true });
    },
    async loadHistoryManager(filters = {}) {
      if (!this.authSession || !this.userId) {
        return;
      }
      const page = Math.max(1, Number(filters.page) || 1);
      const pageSize = Math.max(1, Number(filters.pageSize) || this.historyManagerPageSize);
      const keyword = String(filters.keyword || "").trim();
      const requestSerial = ++this.historyManagerRequestSerial;
      const scope = historyScope(this);
      const isCurrent = () => requestSerial === this.historyManagerRequestSerial && scope === historyScope(this);
      this.historyManagerLoading = true;
      this.historyError = "";
      try {
        const payload = await fetchConversationHistoryPage(this.userId, {
          tenantId: this.tenantId,
          page,
          pageSize,
          keyword,
          ...(this.workspaceContext ? { workspaceContext: this.workspaceContext } : {}),
        });
        if (!isCurrent()) return;
        this.historyManagerItems = Array.isArray(payload?.items) ? payload.items : [];
        this.historyManagerTotal = Number(payload?.total) || 0;
        this.historyManagerPage = Number(payload?.page) || page;
        this.historyManagerPageSize = Number(payload?.pageSize) || pageSize;
        this.historyManagerPageCount = Math.max(1, Number(payload?.totalPages) || 1);
        this.historyManagerKeyword = keyword;
      } catch (error) {
        if (!isCurrent()) return;
        this.historyError = errorMessage(error, "历史记录加载失败，请稍后重试");
      } finally {
        if (isCurrent()) this.historyManagerLoading = false;
      }
    },
    async loadFavoriteConversationIds() {
      const codes = this.authSession?.user?.permissionCodes;
      if (Array.isArray(codes) && !codes.includes("capability:data-science:data") && !codes.includes("system:api:all")) {
        this.favoriteConversationIds = [];
        this.favoriteConversationRecordIds = {};
        return;
      }
      if (!this.authSession || !this.userId) {
        return;
      }
      try {
        const payload = await fetchWorkbenchShortcuts({
          tenantId: this.tenantId,
          userId: this.userId,
          limit: 6,
        });
        const favorites = Array.isArray(payload?.favorites) ? payload.favorites : [];
        this.favoriteConversationIds = favorites
          .map((favorite) => favorite?.targetId)
          .filter(Boolean);
        this.favoriteConversationRecordIds = Object.fromEntries(
          favorites
            .filter((favorite) => favorite?.targetId && favorite?.id)
            .map((favorite) => [favorite.targetId, favorite.id])
        );
      } catch (error) {
        // Favorite badges are best-effort; history loading should stay quiet.
      }
    },
    async loadRuntimeTodos(options = {}) {
      const codes = this.authSession?.user?.permissionCodes;
      if (Array.isArray(codes) && !codes.some(code => ["workspace:chat:interact", "platform:tasks:monitor", "system:api:all"].includes(code))) {
        this.runtimeTodos = [];
        this.stopTodoTimeoutKill();
        return;
      }
      if (!this.authSession || !this.userId) {
        return;
      }
      if (!options.silent) {
        this.todoLoading = true;
      }
      this.todoError = "";
      try {
        const payload = await fetchAgentTodos({
          tenantId: this.tenantId,
          userId: this.userId,
          limit: 20,
        });
        this.runtimeTodos = Array.isArray(payload?.items) ? payload.items : [];
        this.scheduleTodoTimeoutKill();
      } catch (error) {
        this.runtimeTodos = [];
        this.stopTodoTimeoutKill();
        if (options.suppressError) {
          return;
        }
        this.todoError = error.message || "待办任务加载失败";
      } finally {
        if (!options.silent) {
          this.todoLoading = false;
        }
      }
    },
    async handleTodoAction({ todo, action, payload = {} } = {}) {
      if (!todo?.id || !action || this.todoActionLoadingIds[todo.id]) {
        return;
      }
      this.todoActionLoadingIds = {
        ...this.todoActionLoadingIds,
        [todo.id]: true,
      };
      this.todoError = "";
      try {
        await actAgentTodo(todo.id, {
          action,
          userId: this.userId,
          ...payload,
        });
        this.runtimeTodos = this.runtimeTodos.filter((item) => item?.id !== todo.id);
        this.scheduleTodoTimeoutKill();
        await this.loadRuntimeTodos({ silent: true });
        if (action === "reject" || action === "deny" || action === "terminate") {
          await this.loadConversationHistory();
        }
      } catch (error) {
        this.todoError = error.message || "待办任务处理失败";
      } finally {
        const next = { ...this.todoActionLoadingIds };
        delete next[todo.id];
        this.todoActionLoadingIds = next;
      }
    },
    handleTodoDetail(todo) {
      this.navigateToView("tasks");
      if (todo?.taskId) {
        sessionStorage.setItem("chatchat.runtime.selectedTaskId", todo.taskId);
      }
    },
    handleNavigate(view) {
      this.navigateToView(view);
    },

    handleNewConversation() {
      this.businessPanel = "chat";
      this.selectedConversation = null;
      this.activeHistoryId = "";
      this.pendingChatDraft = null;
      this.navigateToView("chat");
      this.$nextTick(() => {
        this.$refs.activeViewComponent?.clearChat?.();
      });
    },
    handleAskAiFromSearch(payload) {
      if (!payload?.prompt) {
        return;
      }
      const newSession = payload.newSession === true;
      if (newSession) {
        this.selectedConversation = null;
        this.activeHistoryId = "";
      }
      this.pendingChatDraft = {
        ...payload,
        id: payload.id || `${Date.now()}`,
        newSession,
      };
      this.navigateToView("chat");
    },
    handleOpenDocumentShortcut(payload) {
      if (!payload?.docId) {
        return;
      }
      this.pendingDocumentShortcut = {
        ...payload,
        id: `${payload.docId}-${Date.now()}`,
      };
      this.navigateToView("search");
    },
    async handleOpenFavoriteShortcut(item = {}) {
      const type = String(item.targetType || "").toUpperCase();
      if (type === "DOCUMENT") {
        this.handleOpenDocumentShortcut({
          docId: item.targetId,
          title: item.title || "",
          summary: item.summary || "",
          source: "favorite",
        });
        return;
      }
      if (type === "SESSION") {
        await this.openFavoriteConversation(item);
        return;
      }
      if (type === "AGENT") {
        this.handleSelectAgentShortcut({
          agentId: item.targetId,
          title: item.title || item.targetId,
        });
        return;
      }
      if (type === "TASK") {
        this.navigateToView("tasks");
      }
    },
    async openFavoriteConversation(item = {}) {
      const targetId = item.targetId || "";
      if (!targetId) {
        return;
      }
      let conversation = this.conversationHistory.find(
        (history) => history.id === targetId || history.conversationId === targetId
      );
      if (!conversation) {
        try {
          const history = await fetchConversationHistory(this.userId, {
            tenantId: this.tenantId,
            limit: 100,
          });
          if (Array.isArray(history)) {
            this.conversationHistory = history;
            conversation = history.find(
              (entry) => entry.id === targetId || entry.conversationId === targetId
            );
          }
        } catch (error) {
          this.historyError = error.message || "收藏会话加载失败";
        }
      }
      if (conversation) {
        this.selectConversation(conversation);
      } else {
        this.historyError = "没有找到这条收藏会话。";
      }
    },
    handleSelectAgentShortcut(payload = {}) {
      if (!payload.agentId) {
        return;
      }
      this.pendingChatDraft = {
        id: `agent-shortcut-${payload.agentId}-${Date.now()}`,
        agentId: payload.agentId,
        title: payload.title || payload.agentId,
        newSession: !!payload.newSession,
      };
      this.navigateToView("chat");
    },
    async selectConversation(conversation) {
      if (!conversation) {
        return;
      }
      this.historyError = "";
      this.navigateToView("chat");
      const conversationId = conversation.id || conversation.conversationId || "";
      const needsDetail =
        !!conversationId &&
        (conversation.missingMessageCount > 0 ||
          (!conversation.detailsLoaded &&
            !(Array.isArray(conversation.messages) && conversation.messages.length > 0)));
      this.activeHistoryId = conversationId;
      this.selectedConversation = {
        ...conversation,
        detailsLoading: needsDetail,
        detailLoadError: "",
        selectedAt: Date.now(),
      };
      if (!needsDetail) {
        return;
      }
      try {
        const detail = await fetchConversationDetail(conversationId, this.tenantId);
        if (!detail || this.activeHistoryId !== conversationId) {
          return;
        }
        const toTimestamp = (value, fallback = Date.now()) => {
          if (typeof value === "number" && Number.isFinite(value)) {
            return value;
          }
          const parsed = Date.parse(value || "");
          return Number.isNaN(parsed) ? fallback : parsed;
        };
        const hydrated = {
          ...conversation,
          ...detail,
          id: detail.id || conversationId,
          conversationId: detail.id || conversationId,
          question: conversation.question || detail.title || "未命名会话",
          timestamp: toTimestamp(detail.updatedAt, conversation.timestamp || Date.now()),
          createdAt: toTimestamp(detail.createdAt, conversation.createdAt || Date.now()),
          analysisTree: detail.analysisTree || conversation.analysisTree || {},
          messages: Array.isArray(detail.messages)
            ? detail.messages.map((message) => ({
                ...message,
                timestamp: toTimestamp(message?.timestamp),
              }))
            : [],
          detailsLoading: false,
          detailLoadError: "",
          detailsLoaded: true,
          selectedAt: Date.now(),
        };
        this.selectedConversation = hydrated;
        this.conversationHistory = this.conversationHistory.map((item) =>
          item.id === conversationId || item.conversationId === conversationId ? hydrated : item
        );
      } catch (error) {
        if (this.activeHistoryId === conversationId) {
          const message = error.message === "Document evidence authorization or version is no longer valid"
            ? "此条历史内容的来源权限或版本已失效，请确认访问权限或重新检索。"
            : error.message || "会话详情加载失败";
          this.selectedConversation = {
            ...conversation,
            detailsLoading: false,
            detailLoadError: message,
            selectedAt: Date.now(),
          };
        }
      }
    },
    async deleteConversation(conversation) {
      if (!conversation?.id) {
        return;
      }
      if (
        ["running", "streaming", "pending"].includes(
          String(conversation.status || "").toLowerCase()
        )
      ) {
        this.historyError = "进行中的会话不能删除";
        return;
      }
      const deletedId = conversation.id;
      const deletedConversationId = conversation.conversationId || "";
      const deletedActiveConversation = this.isActiveConversationId(
        deletedId,
        deletedConversationId
      );
      this.conversationHistory = this.conversationHistory.filter((item) => item.id !== deletedId);
      if (deletedActiveConversation) {
        this.resetCurrentConversationView();
      }
      try {
        await deleteConversationHistory(this.userId, deletedId, this.tenantId);
      } catch (error) {
        this.historyError = error.message || "历史会话删除失败";
        await this.loadConversationHistory();
      }
    },
    async renameConversation(payload) {
      const conversation = payload?.conversation || payload;
      const conversationId = conversation?.conversationId || conversation?.id || "";
      if (!conversationId) return;
      const currentTitle = conversation.title || conversation.question || "";
      const title = String(payload?.title || "").trim();
      if (!title || title === currentTitle) return;
      try {
        const updated = await renameConversationHistory(conversationId, title, this.tenantId);
        const applyTitle = (item) =>
          item?.id === conversationId || item?.conversationId === conversationId
            ? { ...item, ...updated, title, question: title }
            : item;
        this.conversationHistory = this.conversationHistory.map(applyTitle);
        this.historyManagerItems = this.historyManagerItems.map(applyTitle);
        if (
          this.selectedConversation &&
          (this.selectedConversation.id === conversationId ||
            this.selectedConversation.conversationId === conversationId)
        ) {
          this.selectedConversation = applyTitle(this.selectedConversation);
        }
      } catch (error) {
        this.historyError = error.message || "会话重命名失败";
      }
    },
    async deleteConversations(conversations = []) {
      const uniqueConversations = conversations.filter((conversation, index, items) => {
        const id = conversation?.id;
        const inProgress = ["running", "streaming", "pending"].includes(
          String(conversation?.status || "").toLowerCase()
        );
        return id && !inProgress && items.findIndex((item) => item?.id === id) === index;
      });
      if (uniqueConversations.length === 0 || this.historyDeleting) {
        return;
      }

      const deletedIds = new Set(uniqueConversations.map((conversation) => conversation.id));
      const deletedActiveConversation = uniqueConversations.some((conversation) =>
        this.isActiveConversationId(conversation.id, conversation.conversationId || "")
      );
      this.historyDeleting = true;
      this.historyError = "";
      this.conversationHistory = this.conversationHistory.filter(
        (item) => !deletedIds.has(item.id)
      );
      if (deletedActiveConversation) {
        this.resetCurrentConversationView();
      }

      try {
        const results = await Promise.allSettled(
          uniqueConversations.map((conversation) =>
            deleteConversationHistory(this.userId, conversation.id, this.tenantId)
          )
        );
        const failedCount = results.filter((result) => result.status === "rejected").length;
        const succeededCount = uniqueConversations.length - failedCount;
        if (failedCount > 0) {
          await this.loadConversationHistory({ suppressError: true });
          this.historyError =
            succeededCount > 0
              ? `已删除 ${succeededCount} 条，${failedCount} 条删除失败，请重试`
              : "批量删除历史会话失败，请重试";
        }
        await this.loadHistoryManager({
          page: Math.min(
            this.historyManagerPage,
            Math.max(
              1,
              Math.ceil((this.historyManagerTotal - succeededCount) / this.historyManagerPageSize)
            )
          ),
          pageSize: this.historyManagerPageSize,
          keyword: this.historyManagerKeyword,
        });
      } finally {
        this.historyDeleting = false;
      }
    },
    async favoriteConversation(conversation) {
      const targetId = conversation?.conversationId || conversation?.id || "";
      if (!targetId || this.favoriteSavingIds[targetId]) {
        return;
      }
      const favorited = this.favoriteConversationIds.includes(targetId);
      this.favoriteSavingIds = {
        ...this.favoriteSavingIds,
        [targetId]: true,
      };
      this.historyError = "";
      try {
        if (favorited) {
          let favoriteId = this.favoriteConversationRecordIds[targetId];
          if (!favoriteId) {
            await this.loadFavoriteConversationIds();
            favoriteId = this.favoriteConversationRecordIds[targetId];
          }
          if (!favoriteId) {
            throw new Error("未找到收藏记录，请刷新后重试");
          }
          await removeUserFavorite(favoriteId, {
            tenantId: this.tenantId,
            userId: this.userId,
          });
          this.favoriteConversationIds = this.favoriteConversationIds.filter(
            (id) => id !== targetId
          );
          const nextRecordIds = { ...this.favoriteConversationRecordIds };
          delete nextRecordIds[targetId];
          this.favoriteConversationRecordIds = nextRecordIds;
        } else {
          const favorite = await addUserFavorite({
            tenantId: this.tenantId,
            userId: this.userId,
            targetType: "SESSION",
            targetId,
            title: conversation.question || "会话",
            category: "会话",
          });
          this.favoriteConversationIds = [...this.favoriteConversationIds, targetId];
          if (favorite?.id) {
            this.favoriteConversationRecordIds = {
              ...this.favoriteConversationRecordIds,
              [targetId]: favorite.id,
            };
          }
        }
      } catch (error) {
        this.historyError = error.message || (favorited ? "取消收藏失败" : "收藏会话失败");
      } finally {
        const next = { ...this.favoriteSavingIds };
        delete next[targetId];
        this.favoriteSavingIds = next;
      }
    },
    handleConversationActive(conversation) {
      if (
        conversation?.workspaceId &&
        conversation.workspaceId !== this.currentWorkspace?.workspaceId
      )
        return;
      if (conversation?.active !== false) {
        this.activeHistoryId = conversation?.id || "";
      }
      if (conversation?.id && conversation.question) {
        this.upsertLocalConversation(conversation);
      }
    },
    handleHistorySaved(payload) {
      if (payload?.workspaceId && payload.workspaceId !== this.currentWorkspace?.workspaceId)
        return;
      const previousHistory = this.conversationHistory;
      const history = Array.isArray(payload?.history) ? payload.history : payload;
      if (Array.isArray(history)) {
        this.conversationHistory = this.applyActiveConversationStatus(
          history,
          payload?.activeHistoryId,
          payload?.activeStatus
        );
        this.resetActiveConversationWhenRemoved(previousHistory, this.conversationHistory);
      }
      if (payload?.activeHistoryId) {
        this.activeHistoryId = payload.activeHistoryId;
      }
    },
    resetActiveConversationWhenRemoved(previousHistory = [], nextHistory = []) {
      const activeIds = this.activeConversationIds();
      if (activeIds.size === 0) {
        return;
      }
      const existedBefore = this.historyContainsAnyConversationId(previousHistory, activeIds);
      const existsNow = this.historyContainsAnyConversationId(nextHistory, activeIds);
      if (existedBefore && !existsNow) {
        this.resetCurrentConversationView();
      }
    },
    resetCurrentConversationView() {
      this.selectedConversation = null;
      this.activeHistoryId = "";
      this.pendingChatDraft = null;
      this.navigateToView("chat");
      this.$nextTick(() => {
        this.$refs.activeViewComponent?.clearChat?.();
      });
    },
    isActiveConversationId(...ids) {
      const activeIds = this.activeConversationIds();
      return ids.some((id) => id && activeIds.has(id));
    },
    activeConversationIds() {
      return new Set(
        [
          this.activeHistoryId,
          this.selectedConversation?.id,
          this.selectedConversation?.conversationId,
        ].filter(Boolean)
      );
    },
    historyContainsAnyConversationId(history = [], ids = new Set()) {
      if (!Array.isArray(history) || ids.size === 0) {
        return false;
      }
      return history.some(
        (conversation) => ids.has(conversation?.id) || ids.has(conversation?.conversationId)
      );
    },
    applyActiveConversationStatus(history, activeHistoryId, activeStatus) {
      if (!activeHistoryId || !activeStatus) {
        return history.map((item) => this.normalizeHistoryConversationStatus(item));
      }
      return history.map((item) =>
        item.id === activeHistoryId
          ? this.normalizeHistoryConversationStatus({
              ...item,
              status: activeStatus,
            })
          : this.normalizeHistoryConversationStatus(item)
      );
    },
    normalizeHistoryConversationStatus(conversation = {}) {
      const mergedConversation = mergeChatRuntimeState(conversation);
      const status = String(mergedConversation.status || "").toLowerCase();
      if (!["running", "streaming", "pending"].includes(status)) {
        return mergedConversation;
      }
      const messages = Array.isArray(mergedConversation.messages)
        ? mergedConversation.messages
        : [];
      const hasRestorableTask = messages.some(
        (message) => message?.role === "assistant" && message.taskId
      );
      const recentRunning =
        Date.now() - Number(mergedConversation.timestamp || 0) <= 10 * 60 * 1000;
      if (hasRestorableTask || recentRunning) {
        return mergedConversation;
      }
      const hasLiveAssistant = messages.some(
        (message) =>
          message?.role === "assistant" &&
          (message.streaming || message.status === "streaming" || message.status === "running") &&
          (String(message.content || "").trim() ||
            Date.now() - Number(message.timestamp || mergedConversation.timestamp || 0) <= 120000)
      );
      if (hasLiveAssistant) {
        return mergedConversation;
      }
      return {
        ...mergedConversation,
        status: "completed",
        messages: messages.map((message) =>
          message?.role === "assistant" &&
          (message.streaming || message.status === "streaming" || message.status === "running")
            ? {
                ...message,
                streaming: false,
                status: String(message.content || "").trim() ? "completed" : "empty",
              }
            : message
        ),
      };
    },
    handleAgentTaskCancelled(task = {}) {
      const sessionId = task.sessionId || task.conversationId || "";
      if (!sessionId) {
        return;
      }
      clearChatRuntimeState({
        conversationId: sessionId,
        taskId: task.taskId || "",
      });
      const applyCancelled = (item) =>
        item && (item.id === sessionId || item.conversationId === sessionId)
          ? {
              ...item,
              status: "cancelled",
              messages: Array.isArray(item.messages)
                ? item.messages.map((message) => ({
                    ...message,
                    streaming: false,
                    status:
                      message.streaming ||
                      message.status === "streaming" ||
                      message.status === "running" ||
                      message.status === "waiting"
                        ? "cancelled"
                        : message.status,
                  }))
                : item.messages,
            }
          : item;
      this.conversationHistory = this.conversationHistory.map(applyCancelled);
      if (
        this.selectedConversation &&
        (this.selectedConversation.id === sessionId ||
          this.selectedConversation.conversationId === sessionId)
      ) {
        this.selectedConversation = {
          ...applyCancelled(this.selectedConversation),
          selectedAt: Date.now(),
        };
      }
    },
    upsertLocalConversation(conversation) {
      const previous = this.conversationHistory.find((item) => item.id === conversation.id);
      const nextItem = {
        id: conversation.id,
        question: conversation.question,
        timestamp: conversation.timestamp || Date.now(),
        conversationId: conversation.conversationId || "",
        mode: conversation.mode || "llm_chat",
        skillId: conversation.skillId || "",
        modelName: conversation.modelName || "",
        agentName: conversation.agentName || "",
        status: conversation.status || "running",
        missingMessageCount: conversation.missingMessageCount ?? previous?.missingMessageCount ?? 0,
        messages: Array.isArray(conversation.messages)
          ? conversation.messages.map((message) => ({
              ...message,
              streaming: !!message.streaming,
              status: message.status || (message.streaming ? "streaming" : "completed"),
            }))
          : [],
      };
      this.conversationHistory = [
        nextItem,
        ...this.conversationHistory.filter((item) => item.id !== nextItem.id),
      ];
    },
  },
};
