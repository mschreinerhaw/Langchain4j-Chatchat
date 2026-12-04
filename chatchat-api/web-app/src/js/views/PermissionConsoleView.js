import AppConfirmDialog from "../../components/AppConfirmDialog.vue";
import TokenQuotaEditor from "../../components/TokenQuotaEditor.vue";
import { useAppConfirmation } from "../utils/useAppConfirmation.js";
import { computed, ref, onMounted, onActivated, watch, onBeforeUnmount } from "vue";
import PermissionResourceEditor from "../../components/PermissionResourceEditor.vue";
import { saveResourceAuthorization } from "../utils/permissionWrites.js";
import { useTransientNotice } from "../utils/useTransientNotice.js";
import { identityScheduleChanges, localIdentitySchedule } from "../utils/identityValidity.js";
import {
  apiRequest,
  fetchResearchLibrary,
  fetchDomainSkills,
  fetchMcpRegisteredTools,
  fetchAgentOptions,
  fetchOrgs,
  fetchRoleAuthorization,
  saveRoleAuthorization,
  changeRolePermissions,
  createRole,
  updateRole,
  deleteRole,
  getStoredAuthSession,
} from "../../services/api.js";
import {
  resourceGroups,
  resourceCatalog,
  roleResourceState,
  permissionSelectionChanges,
} from "../utils/permissionWorkspace.js";
import "../../styles/pages/permission-workspace.css";
import "../../styles/pages/permission-resource-catalog.css";

export default {
  name: "PermissionConsoleView",
  components: { AppConfirmDialog, PermissionResourceEditor, TokenQuotaEditor },
  props: { mode: { type: String, default: "roles" } },
  setup(props) {
    const { confirmation, confirmAction, settleConfirmation } = useAppConfirmation();
    const catalog = ref({
        roles: [],
        users: [],
        roleAuthorizations: [],
        resourceGrants: [],
        grants: [],
        permissions: [],
        tools: [],
      }),
      extras = ref({ services: [], documents: [], categories: [], skills: [], tools: [] });
    const ready = ref(false),
      busy = ref(false),
      notice = ref(""),
      failed = ref(false),
      roleId = ref(""),
      resourceKey = ref("");
    useTransientNotice(notice, failed);
    const masterQuery = ref(""),
      rowQuery = ref(""),
      resourceGroup = ref(""),
      roleGroup = ref("workspace"),
      stateFilter = ref(""),
      masterPageNumber = ref(1),
      rowPage = ref(1),
      pageSize = ref(20);
    const isRolePermissionGroup = computed(() => ["workspace", "function"].includes(roleGroup.value));
    const originalPermissions = ref([]),
      permissionDraft = ref([]),
      roleForm = ref(null),
      formError = ref(""),
      memberDraft = ref([]),
      serviceDraft = ref([]),
      scopeDraft = ref([]),
      orgs = ref([]);
    const codes = getStoredAuthSession()?.user?.permissionCodes || [];
    const has = (code) => codes.includes(code);
    const canManageRoles = has("system:role");
    const bulkSelected = ref([]);
    watch([roleId, roleGroup], () => { bulkSelected.value = []; }, { flush: "sync" });
    const canEditResource = (row) =>
      row.backend === "tool"
        ? has("system:permission-center:manage")
        : has("system:resource-grants:manage");
    const canAuthorizeRoles = has("system:role:authorize");
    const resources = computed(() => resourceCatalog(catalog.value, extras.value));
    const selectedRole = computed(() => catalog.value.roles.find((r) => r.id === roleId.value));
    const selectedAuthorization = computed(
      () =>
        catalog.value.roleAuthorizations.find((a) => a.role.id === roleId.value) || {
          permissionIds: [],
          userIds: [],
          agentIds: [],
          orgScopes: [],
        }
    );
    const selectedResource = computed(() =>
      resources.value.find((r) => r.key === resourceKey.value)
    );
    const canEdit = computed(() =>
      selectedResource.value?.backend === "tool"
        ? has("system:permission-center:manage")
        : selectedResource.value?.backend === "resource"
          ? has("system:resource-grants:manage")
          : has("system:role:authorize")
    );
    const groupLabel = (id) => resourceGroups.find((g) => g.id === id)?.label || "其他资源";
    const masterItems = computed(() => {
      const query = masterQuery.value.trim().toLowerCase();
      return (
        props.mode === "roles"
          ? catalog.value.roles
          : resources.value.filter(
              (r) =>
                resourceGroup.value === "all" ||
                (resourceGroup.value
                  ? r.group === resourceGroup.value
                  : query || r.group !== "template")
            )
      ).filter((r) =>
        [r.roleName, r.name, r.code, r.roleCode]
          .filter(Boolean)
          .join(" ")
          .toLowerCase()
          .includes(query)
      );
    });
    const masterPageSize = computed(() => (props.mode === "resources" ? 6 : 20));
    const masterPages = computed(() =>
      Math.max(1, Math.ceil(masterItems.value.length / masterPageSize.value))
    );
    const masterPage = computed(() =>
      masterItems.value.slice(
        (masterPageNumber.value - 1) * masterPageSize.value,
        masterPageNumber.value * masterPageSize.value
      )
    );
    const masterRange = computed(() =>
      masterItems.value.length
        ? `${(masterPageNumber.value - 1) * masterPageSize.value + 1}–${Math.min(masterPageNumber.value * masterPageSize.value, masterItems.value.length)} / ${masterItems.value.length}`
        : "0 项"
    );
    watch([masterPage, () => props.mode], () => {
      if (
        props.mode === "resources" &&
        !masterPage.value.some((row) => row.key === resourceKey.value)
      )
        resourceKey.value = masterPage.value[0]?.key || "";
    });
    watch(masterPages, (count) => {
      masterPageNumber.value = Math.min(masterPageNumber.value, count);
    });
    const stateFor = (row) => roleResourceState(row, catalog.value, roleId.value);
    const roleRows = computed(() =>
      resources.value.filter((row) => {
        if (
          row.group !== roleGroup.value ||
          !row.name.toLowerCase().includes(rowQuery.value.toLowerCase())
        )
          return false;
        const state = stateFor(row);
        return (
          !stateFilter.value ||
          (stateFilter.value === "direct" && state.direct.length) ||
          (stateFilter.value === "inherited" && state.inherited.length) ||
          (stateFilter.value === "none" && !state.rules.length)
        );
      })
    );
    const rowPages = computed(() => Math.max(1, Math.ceil(roleRows.value.length / pageSize.value)));
    const visibleRoleRows = computed(() =>
      roleRows.value.slice((rowPage.value - 1) * pageSize.value, rowPage.value * pageSize.value)
    );
    const permissionDirty = computed(
      () =>
        [...permissionDraft.value].sort().join("|") !==
        [...originalPermissions.value].sort().join("|")
    );
    const allVisibleSelected = computed(
      () =>
        roleRows.value.length > 0 &&
        roleRows.value.every((r) => permissionDraft.value.includes(r.id))
    );
    const selectableResourceRows = computed(() =>
      roleRows.value.filter((row) => row.backend !== "permission" && canEditResource(row))
    );
    const allResourceRowsSelected = computed(
      () =>
        selectableResourceRows.value.length > 0 &&
        selectableResourceRows.value.every((row) => bulkSelected.value.includes(row.key))
    );
    function selectResourceRows(selected) {
      const keys = new Set(selectableResourceRows.value.map((row) => row.key));
      bulkSelected.value = selected
        ? [...new Set([...bulkSelected.value, ...keys])]
        : bulkSelected.value.filter((key) => !keys.has(key));
    }
    async function allowSelectedResources() {
      const role = selectedRole.value;
      if (!role || busy.value || confirmation.value) return;
      const rows = resources.value.filter((row) =>
        row.backend !== "permission" && canEditResource(row) && bulkSelected.value.includes(row.key)
      );
      if (!rows.length) return;
      if (rows.some((row) => stateFor(row).direct.some((g) => g.scopeExpression || g.agentId))) {
        notice.value =
          "所选资源包含已有数据范围或查询服务限定。请逐项管理，批量操作不会扩大这些范围。";
        failed.value = true;
        return;
      }
      if (
        !await confirmAction(
          `为“${role.roleName}”保存 ${rows.length} 项资源的允许授权？现有拒绝、继承及资源原有约束仍生效。`,
          { title: "批量保存授权", confirmLabel: "确认保存" }
        ) || roleId.value !== role.id
      )
        return;
      busy.value = true;
      failed.value = false;
      let saved = 0;
      try {
        for (const row of rows) {
          await saveResourceAuthorization(row, catalog.value, {
            targetType: "ROLE",
            targetId: role.id,
            effect: "allow",
            scopeExpression: "",
          });
          saved++;
          bulkSelected.value = bulkSelected.value.filter((key) => key !== row.key);
        }
        await loadCatalog();
        notice.value = `已保存 ${saved} 项允许规则，并已记录审计`;
      } catch (e) {
        failed.value = true;
        if (saved === rows.length) {
          notice.value = "授权已保存，目录刷新失败：" + e.message;
        } else {
          notice.value = `已保存 ${saved}/${rows.length} 项，其余保留选中。保存失败：${e.message}`;
          if (saved) await loadCatalog().catch(() => { notice.value += "。授权目录刷新失败。"; });
        }
      } finally {
        busy.value = false;
      }
    }
    function syncSelection() {
      originalPermissions.value = [...selectedAuthorization.value.permissionIds];
      permissionDraft.value = [...originalPermissions.value];
    }
    async function discard() {
      return !permissionDirty.value || await confirmAction("有尚未保存的权限变更，确认放弃？");
    }
    async function chooseMaster(item) {
      if (busy.value || confirmation.value || !(await discard())) return;
      resourceKey.value = props.mode === "resources" ? item.key : "";
      if (props.mode === "roles") {
        roleId.value = item.id;
        syncSelection();
      }
      notice.value = "";
    }
    function togglePermission(id, selected) {
      permissionDraft.value = selected
        ? [...new Set([...permissionDraft.value, id])]
        : permissionDraft.value.filter((p) => p !== id);
    }
    function selectVisible(selected) {
      for (const row of roleRows.value) togglePermission(row.id, selected);
    }
    let serial = 0;
    async function loadCatalog() {
      const current = ++serial;
      const data = await apiRequest("/permission-center");
      if (current !== serial) return;
      catalog.value = data;
      if (!data.roles.some((r) => r.id === roleId.value)) roleId.value = data.roles[0]?.id || "";
      if (!permissionDirty.value) syncSelection();
      ready.value = true;
    }
    async function load() {
      if (!(await discard())) return;
      busy.value = true;
      failed.value = false;
      notice.value = "";
      try {
        permissionDraft.value = [...originalPermissions.value];
        await loadCatalog();
        const extraResults = await Promise.allSettled([
          fetchMcpRegisteredTools(),
          fetchResearchLibrary({ tenantId: catalog.value.tenantId, page: 1, pageSize: 100 }),
          fetchDomainSkills({ page: 0, pageSize: 100 }),
          fetchAgentOptions(),
          fetchOrgs(catalog.value.tenantId),
          has("system:resource-grants:manage")
            ? apiRequest("/tool-publications/capabilities/permission-catalog")
            : Promise.resolve([]),
        ]);
        const [tools, library, skills, services, organizations, templates] = extraResults.map(
          (r) => (r.status === "fulfilled" ? r.value : null)
        );
        if (tools) {
          extras.value.tools = Array.isArray(tools) ? tools : [];
          extras.value.toolsLoaded = true;
        }
        if (library) {
          extras.value.documents = library.documents || [];
          extras.value.categories = library.categories || [];
          for (let page = 2; page <= Math.max(1, library.totalPages || 1); page++) {
            const next = await fetchResearchLibrary({
              tenantId: catalog.value.tenantId,
              page,
              pageSize: 100,
            });
            extras.value.documents.push(...(next.documents || []));
          }
        }
        if (skills) {
          extras.value.skills = skills.skills || [];
          for (let page = 1; page < (skills.totalPages || 1); page++) {
            const next = await fetchDomainSkills({ page, pageSize: 100 });
            extras.value.skills.push(...(next.skills || []));
          }
        }
        if (services) extras.value.services = services;
        if (organizations) orgs.value = organizations;
        extras.value.templates = Array.isArray(templates) ? templates : [];
        if (props.mode === "resources" && !selectedResource.value)
          resourceKey.value = masterPage.value[0]?.key || "";
        const missing = ["工具", "知识库", "领域技能", "查询服务", "组织", "业务模板"].filter(
          (_, index) => extraResults[index].status === "rejected"
        );
        notice.value = missing.length
          ? `权限目录已加载。${missing.join("、")}名称目录不可读取，现有规则仍保留，可在详情查看标识。`
          : "";
      } catch (e) {
        failed.value = true;
        notice.value = e.message || "目录加载失败，请重试";
      } finally {
        busy.value = false;
      }
    }
    async function reloadAfterChange() {
      try {
        await loadCatalog();
        notice.value = "授权目录已刷新";
        failed.value = false;
      } catch (e) {
        failed.value = true;
        notice.value = "操作已提交，但刷新失败：" + e.message;
      }
    }
    async function savePermissions() {
      const target = roleId.value;
      const changes = permissionSelectionChanges(originalPermissions.value, permissionDraft.value);
      if (changes.removed.length && !await confirmAction("确认撤销已取消勾选的权限？保存后将影响角色成员的操作。", {title:'撤销角色权限',confirmLabel:'确认撤销',tone:'danger'}))
        return;
      busy.value = true;
      failed.value = false;
      try {
        const saved = await changeRolePermissions(target, changes);
        if (roleId.value === target) {
          originalPermissions.value = [...saved.permissionIds];
          permissionDraft.value = [...saved.permissionIds];
        }
        await loadCatalog();
        notice.value = "角色权限已保存，并已记录审计";
      } catch (e) {
        failed.value = true;
        notice.value = e.message || "保存失败，变更未丢弃";
      } finally {
        busy.value = false;
      }
    }
    function openRole(role) {
      roleForm.value = role
        ? { ...role }
        : {
            id: "",
            roleName: "",
            roleCode: "",
            roleType: "business",
            description: "",
            status: "enabled",
          };
      const schedule = localIdentitySchedule(role || undefined);
      Object.assign(roleForm.value, schedule, { originalSchedule: schedule });
      const auth = role
        ? catalog.value.roleAuthorizations.find((a) => a.role.id === role.id)
        : null;
      memberDraft.value = [...(auth?.userIds || [])];
      serviceDraft.value = [...(auth?.agentIds || [])];
      scopeDraft.value = (auth?.orgScopes || []).map(({ scopeType, orgId }) => ({
        scopeType: String(scopeType || "org_and_children").toLowerCase(),
        orgId,
      }));
      formError.value = "";
    }
    function closeRole() {
      if (!busy.value) roleForm.value = null;
    }
    async function saveRole() {
      if (canAuthorizeRoles && scopeDraft.value.some(scope => scope.scopeType !== "all" && !scope.orgId?.trim())) {
        formError.value = "请为组织范围选择组织，或移除未填写的范围。";
        return;
      }
      busy.value = true;
      formError.value = "";
      try {
        const { originalSchedule, effectiveAt, expiresAt, ...draft } = roleForm.value;
        const payload = { ...draft, tenantId: catalog.value.tenantId,
          ...identityScheduleChanges({ effectiveAt, expiresAt }, originalSchedule) };
        const saved = payload.id
          ? await updateRole(payload.id, payload)
          : await createRole(payload);
        const id = saved.id;
        roleForm.value.id = id;
        if (canAuthorizeRoles) {
          const latest = await fetchRoleAuthorization(id);
          await saveRoleAuthorization(id, {
            permissionIds: latest.permissionIds,
            userIds: memberDraft.value,
            agentIds: serviceDraft.value,
            orgScopes: scopeDraft.value.map((s) => ({
              scopeType: s.scopeType,
              orgId: s.scopeType === "all" ? null : s.orgId,
            })),
          });
        }
        roleId.value = id;
        roleForm.value = null;
        await loadCatalog();
        syncSelection();
        notice.value = "角色与成员已保存";
        failed.value = false;
      } catch (e) {
        formError.value = e.message || "保存失败，请检查角色信息";
      } finally {
        busy.value = false;
      }
    }
    async function removeRole() {
      if (
        !await confirmAction(
          `确认删除“${selectedRole.value.roleName}”？角色成员将失去该角色授予的权限。`, {title:'删除角色',confirmLabel:'确认删除',tone:'danger'}
        )
      )
        return;
      busy.value = true;
      try {
        await deleteRole(roleId.value);
        roleId.value = "";
        await loadCatalog();
        syncSelection();
        notice.value = "角色已删除";
        failed.value = false;
      } catch (e) {
        notice.value = e.message;
        failed.value = true;
      } finally {
        busy.value = false;
      }
    }
    watch([masterQuery, resourceGroup], () => (masterPageNumber.value = 1));
    watch([roleGroup, rowQuery, stateFilter, pageSize], () => (rowPage.value = 1));
    watch(
      () => props.mode,
      () => {
        masterQuery.value = "";
        resourceKey.value = "";
        if (props.mode === "resources") resourceKey.value = masterPage.value[0]?.key || "";
      }
    );
    const preventUnload = (e) => {
      if (permissionDirty.value) {
        e.preventDefault();
        e.returnValue = "";
      }
    };
    onMounted(() => {
      load();
      window.addEventListener("beforeunload", preventUnload);
    });
    onActivated(() => {
      if (ready.value) reloadAfterChange();
    });
    onBeforeUnmount(() => {
      serial++;
      window.removeEventListener("beforeunload", preventUnload);
    });
    return {
      confirmation, settleConfirmation,
      resourceGroups,
      catalog,
      extras,
      ready,
      busy,
      notice,
      failed,
      roleId,
      resourceKey,
      masterQuery,
      rowQuery,
      resourceGroup,
      roleGroup,
      isRolePermissionGroup,
      stateFilter,
      masterPageNumber,
      rowPage,
      pageSize,
      originalPermissions,
      permissionDraft,
      roleForm,
      formError,
      memberDraft,
      serviceDraft,
      scopeDraft,
      orgs,
      canManageRoles,
      canManageTokenQuotas: has("system:permission-center:manage"),
      bulkSelected,
      canEditResource,
      selectableResourceRows,
      allResourceRowsSelected,
      selectResourceRows,
      allowSelectedResources,
      canAuthorizeRoles,
      canEdit,
      selectedRole,
      selectedAuthorization,
      selectedResource,
      masterItems,
      masterPage,
      masterPages,
      masterPageSize,
      masterRange,
      roleRows,
      visibleRoleRows,
      rowPages,
      permissionDirty,
      allVisibleSelected,
      groupLabel,
      stateFor,
      chooseMaster,
      togglePermission,
      selectVisible,
      load,
      savePermissions,
      reloadAfterChange,
      openRole,
      closeRole,
      saveRole,
      removeRole,
    };
  },
};
