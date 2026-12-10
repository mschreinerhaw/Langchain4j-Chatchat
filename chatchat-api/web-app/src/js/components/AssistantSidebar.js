import {
  BookOpen,
  Bot,
  Boxes,
  Building2,
  CalendarClock,
  ChevronDown,
  ClipboardList,
  Code2,
  FileText,
  LayoutGrid,
  KeyRound,
  LogOut,
  MessageCircle,
  MessageSquare,
  MoreHorizontal,
  Pencil,
  PanelLeftClose,
  PanelLeftOpen,
  Search,
  Settings,
  ShieldCheck,
  Star,
  Trash2,
  Users,
  Wrench,
  X
} from "@lucide/vue";
import AppPagination from "../../components/AppPagination.vue";
import { formatDateTime } from "../utils/uiFormatters";

export default {
  name: "AssistantSidebar",
  components: {
    AppPagination,
    ChevronDown,
    LogOut,
    MessageCircle,
    MoreHorizontal,
    PanelLeftClose,
    PanelLeftOpen,
    Pencil,
    Search,
    Star,
    Trash2,
    X
  },
  props: {
    activeView: {
      type: String,
      required: true
    },
    activeConversationId: {
      type: String,
      default: ""
    },
    collapsed: {
      type: Boolean,
      default: false
    },
    historyError: {
      type: String,
      default: ""
    },
    historyHasMore: {
      type: Boolean,
      default: false
    },
    historyLoading: {
      type: Boolean,
      default: false
    },
    historyDeleting: {
      type: Boolean,
      default: false
    },
    historyManagerItems: {
      type: Array,
      default: () => []
    },
    historyManagerTotal: {
      type: Number,
      default: 0
    },
    historyManagerPage: {
      type: Number,
      default: 1
    },
    historyManagerPageSize: {
      type: Number,
      default: 10
    },
    historyManagerPageCount: {
      type: Number,
      default: 1
    },
    historyManagerLoading: {
      type: Boolean,
      default: false
    },
    favoriteConversationIds: {
      type: Array,
      default: () => []
    },
    favoriteSavingIds: {
      type: Object,
      default: () => ({})
    },
    navItems: {
      type: Array,
      default: () => []
    },
    recentConversations: {
      type: Array,
      default: () => []
    },
    openPageAccount: Boolean,
    userId: {
      type: String,
      default: ""
    },
    showConversationHistory: {
      type: Boolean,
      default: true
    }
  },
  emits: [
    "delete-conversation",
    "delete-conversations",
    "favorite-conversation",
    "logout",
    "load-more-history",
    "load-history-manager",
    "navigate",
    "refresh-history",
    "rename-conversation",
    "select-conversation",
    "toggle-sidebar"
  ],
  data() {
    return {
      collapsedGroups: {
        platform: true
      },
      collapsedNavItems: {
        dataScience: true,
        system: true
      },
      agentRuntimeLogo: "/lingdong-insight-logo.svg",
      historyKeyword: "",
      historyManagerOpen: false,
      managerKeyword: "",
      managerCurrentPage: 1,
      managerSearchTimer: null,
      deleteConfirmOpen: false,
      deleteConversationCandidate: null,
      renameConversationCandidate: null,
      renameConversationTitle: "",
      conversationMenuKey: "",
      selectedHistoryKeys: [],
      showAllHistory: false
    };
  },
  computed: {
    navGroups() {
      if (this.navItems.some((item) => Array.isArray(item.items))) {
        return this.navItems;
      }
      return [
        {
          id: "main",
          label: "导航",
          items: this.navItems
        }
      ];
    },
    filteredConversations() {
      const keyword = this.historyKeyword.trim().toLowerCase();
      if (!keyword) {
        return this.recentConversations;
      }
      return this.recentConversations.filter((conversation) => {
        const fields = [
          conversation.question,
          conversation.conversationId,
          this.statusLabel(conversation),
          this.resolveStatus(conversation)
        ];
        return fields.some((field) => String(field || "").toLowerCase().includes(keyword));
      });
    },
    visibleConversations() {
      return this.showAllHistory ? this.filteredConversations : this.filteredConversations.slice(0, 5);
    },
    historyCountLabel() {
      return this.recentConversations.length > 99 ? "99+" : String(this.recentConversations.length);
    },
    selectedManagerConversations() {
      const selected = new Set(this.selectedHistoryKeys);
      return this.historyManagerItems.filter((conversation) =>
        selected.has(this.conversationKey(conversation)) && !this.isConversationInProgress(conversation)
      );
    },
    managerPageConversations() {
      return this.historyManagerItems;
    },
    deletableManagerConversations() {
      return this.managerPageConversations.filter((conversation) => !this.isConversationInProgress(conversation));
    },
    allManagerConversationsSelected() {
      return this.deletableManagerConversations.length > 0
        && this.deletableManagerConversations.every((conversation) => this.selectedHistoryKeys.includes(this.conversationKey(conversation)));
    },
    someManagerConversationsSelected() {
      if (this.allManagerConversationsSelected) {
        return false;
      }
      return this.deletableManagerConversations.some((conversation) => this.selectedHistoryKeys.includes(this.conversationKey(conversation)));
    },
    displayUserId() {
      return this.userId || "default-user";
    },
    userAvatarLabel() {
      return this.displayUserId.slice(0, 2).toUpperCase();
    }
  },
  watch: {
    managerKeyword() {
      this.managerCurrentPage = 1;
      this.deleteConfirmOpen = false;
      window.clearTimeout(this.managerSearchTimer);
      this.managerSearchTimer = window.setTimeout(() => this.requestHistoryManagerPage(1), 300);
    },
    historyDeleting(deleting) {
      if (!deleting && this.historyManagerOpen && this.selectedManagerConversations.length === 0) {
        this.closeHistoryManager();
      }
    },
    historyManagerItems(conversations) {
      const availableKeys = new Set(conversations.map((conversation) => this.conversationKey(conversation)));
      this.selectedHistoryKeys = this.selectedHistoryKeys.filter((key) => availableKeys.has(key));
      this.$nextTick(() => {
        this.managerCurrentPage = Math.min(this.historyManagerPage, this.historyManagerPageCount);
        if (this.$refs.historyManagerList) this.$refs.historyManagerList.scrollTop = 0;
      });
    }
  },
  beforeUnmount() {
    window.clearTimeout(this.managerSearchTimer);
    document.removeEventListener("click", this.closeConversationMenu);
  },
  mounted() {
    document.addEventListener("click", this.closeConversationMenu);
  },
  methods: {
    iconComponent(icon) {
      return {
        agent: Bot,
        book: BookOpen,
        organization: Building2,
        schedule: CalendarClock,
        chat: MessageSquare,
        code: Code2,
        file: FileText,
        gear: Settings,
        key: KeyRound,
        grid: LayoutGrid,
        hub: Boxes,
        mcp: Wrench,
        runtime: Boxes,
        search: Search,
        shield: ShieldCheck,
        star: Star,
        tasks: ClipboardList,
        users: Users
      }[icon] || LayoutGrid;
    },
    isGroupCollapsed(group) {
      if (this.collapsed) {
        return false;
      }
      return !!this.collapsedGroups[group.id];
    },
    toggleGroup(group) {
      this.collapsedGroups = {
        ...this.collapsedGroups,
        [group.id]: !this.collapsedGroups[group.id]
      };
    },
    isNavItemActive(item) {
      return item.id === this.activeView
        || (Array.isArray(item.children) && item.children.some((child) => child.id === this.activeView));
    },
    isNavItemCollapsed(item) {
      if (this.collapsed) return true;
      return !!this.collapsedNavItems[item.id];
    },
    activateNavItem(item) {
      if (this.collapsed) {
        const target = item.children?.[0]?.id || item.id;
        this.$emit("navigate", target);
        return;
      }
      this.collapsedNavItems = {
        ...this.collapsedNavItems,
        [item.id]: !this.isNavItemCollapsed(item)
      };
    },
    conversationKey(conversation) {
      return conversation.id || conversation.conversationId || conversation.question;
    },
    conversationTitle(conversation) {
      return conversation.question || "未命名会话";
    },
    conversationCreatedAt(conversation) {
      const value = conversation?.createdAt ?? conversation?.timestamp;
      if (value === null || value === undefined || value === "") {
        return null;
      }
      const date = new Date(value);
      return Number.isNaN(date.getTime()) ? null : date;
    },
    formatConversationCreatedAt(conversation) {
      const date = this.conversationCreatedAt(conversation);
      return formatDateTime(date);
    },
    conversationCreatedAtIso(conversation) {
      return this.conversationCreatedAt(conversation)?.toISOString() || "";
    },
    conversationCreatedAtTitle(conversation) {
      const date = this.conversationCreatedAt(conversation);
      return date ? `创建时间：${date.toLocaleString("zh-CN", { hour12: false })}` : "创建时间未知";
    },
    isConversationActive(conversation) {
      return conversation.id && conversation.id === this.activeConversationId;
    },
    conversationFavoriteKey(conversation) {
      return conversation.conversationId || conversation.id || "";
    },
    isConversationFavorited(conversation) {
      const key = this.conversationFavoriteKey(conversation);
      return !!key && this.favoriteConversationIds.includes(key);
    },
    isFavoriteSaving(conversation) {
      const key = this.conversationFavoriteKey(conversation);
      return !!key && !!this.favoriteSavingIds[key];
    },
    isUnfinished(conversation) {
      const status = this.resolveStatus(conversation);
      return status === "running" || status === "pending";
    },
    resolveStatus(conversation) {
      if (conversation.status) {
        return String(conversation.status).toLowerCase();
      }
      const messages = Array.isArray(conversation.messages) ? conversation.messages : [];
      const lastMessage = messages[messages.length - 1];
      return lastMessage?.role === "user" ? "pending" : "completed";
    },
    isConversationInProgress(conversation) {
      return ["running", "streaming", "pending"].includes(this.resolveStatus(conversation));
    },
    statusLabel(conversation) {
      const status = this.resolveStatus(conversation);
      if (status === "running") {
        return "生成中";
      }
      if (status === "pending") {
        return "未完成";
      }
      if (status === "failed") {
        return "失败";
      }
      return "";
    },
    selectConversation(conversation) {
      this.closeConversationMenu();
      this.$emit("select-conversation", conversation);
    },
    favoriteConversation(conversation) {
      if (this.isFavoriteSaving(conversation)) {
        return;
      }
      this.$emit("favorite-conversation", conversation);
    },
    deleteConversation(conversation) {
      if (this.isConversationInProgress(conversation)) {
        return;
      }
      this.$emit("delete-conversation", conversation);
    },
    openDeleteConversationDialog(conversation) {
      if (this.isConversationInProgress(conversation)) {
        return;
      }
      this.closeConversationMenu();
      this.deleteConversationCandidate = conversation;
      this.$nextTick(() => this.$refs.deleteConversationCancel?.focus());
    },
    closeDeleteConversationDialog() {
      this.deleteConversationCandidate = null;
    },
    confirmDeleteConversation() {
      const conversation = this.deleteConversationCandidate;
      if (!conversation) {
        return;
      }
      this.deleteConversationCandidate = null;
      this.deleteConversation(conversation);
    },
    conversationMenuOpen(conversation) {
      return this.conversationMenuKey === this.conversationKey(conversation);
    },
    toggleConversationMenu(conversation) {
      const key = this.conversationKey(conversation);
      this.conversationMenuKey = this.conversationMenuKey === key ? "" : key;
    },
    closeConversationMenu() {
      this.conversationMenuKey = "";
    },
    openRenameConversationDialog(conversation) {
      this.closeConversationMenu();
      this.renameConversationCandidate = conversation;
      this.renameConversationTitle = this.conversationTitle(conversation);
      this.$nextTick(() => {
        this.$refs.renameConversationInput?.focus();
        this.$refs.renameConversationInput?.select();
      });
    },
    closeRenameConversationDialog() {
      this.renameConversationCandidate = null;
      this.renameConversationTitle = "";
    },
    confirmRenameConversation() {
      const conversation = this.renameConversationCandidate;
      const title = this.renameConversationTitle.trim();
      if (!conversation || !title || title === this.conversationTitle(conversation)) {
        return;
      }
      this.closeRenameConversationDialog();
      this.$emit("rename-conversation", { conversation, title });
    },
    openHistoryManager() {
      this.managerKeyword = "";
      this.managerCurrentPage = 1;
      this.selectedHistoryKeys = [];
      this.deleteConfirmOpen = false;
      this.historyManagerOpen = true;
      this.requestHistoryManagerPage(1);
      this.$nextTick(() => this.$refs.historyManagerSearch?.focus());
    },
    closeHistoryManager() {
      if (this.historyDeleting) {
        return;
      }
      this.historyManagerOpen = false;
      this.selectedHistoryKeys = [];
      this.deleteConfirmOpen = false;
    },
    toggleAllManagerConversations(event) {
      const visibleKeys = this.deletableManagerConversations.map((conversation) => this.conversationKey(conversation));
      const selected = new Set(this.selectedHistoryKeys);
      if (event.target.checked) {
        visibleKeys.forEach((key) => selected.add(key));
      } else {
        visibleKeys.forEach((key) => selected.delete(key));
      }
      this.selectedHistoryKeys = [...selected];
    },
    changeManagerPage(page) {
      this.managerCurrentPage = Math.max(1, Math.min(this.historyManagerPageCount, page));
      this.selectedHistoryKeys = [];
      this.deleteConfirmOpen = false;
      this.requestHistoryManagerPage(this.managerCurrentPage);
    },
    requestHistoryManagerPage(page = this.managerCurrentPage) {
      this.$emit("load-history-manager", {
        page,
        pageSize: this.historyManagerPageSize,
        keyword: this.managerKeyword.trim()
      });
    },
    deleteSelectedHistory() {
      if (this.selectedManagerConversations.length === 0 || this.historyDeleting) {
        return;
      }
      this.deleteConfirmOpen = true;
      this.$nextTick(() => this.$refs.deleteSelectedHistoryCancel?.focus());
    },
    closeSelectedHistoryDeleteDialog() {
      if (!this.historyDeleting) {
        this.deleteConfirmOpen = false;
      }
    },
    confirmDeleteSelectedHistory() {
      if (this.selectedManagerConversations.length === 0 || this.historyDeleting) {
        return;
      }
      this.deleteConfirmOpen = false;
      this.$emit("delete-conversations", [...this.selectedManagerConversations]);
    }
  }
};
