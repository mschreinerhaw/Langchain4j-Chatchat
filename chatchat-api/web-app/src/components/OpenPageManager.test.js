// @vitest-environment jsdom
import { createApp } from "vue";
import { expect, it, vi } from "vitest";
import OpenPageManager from "./OpenPageManager.vue";
import { apiRequest } from "../services/api.js";

vi.mock("../services/api.js", () => ({ apiRequest: vi.fn() }));

it("confirms deletion and keeps the application when the server rejects it", async () => {
  const entry = { code:"demo", appId:"one", revision:3, settings:{ name:"门户", enabled:true } };
  apiRequest.mockImplementation(async path => path === "/enterprise/open-pages" ? [entry] : []);
  const host = document.createElement("div");
  const app = createApp(OpenPageManager);
  const manager = app.mount(host);
  try {
    await vi.waitFor(() => expect(manager.applications).toHaveLength(1));
    const cancel = manager.remove(entry);
    manager.settleConfirmation(false);
    await cancel;
    expect(apiRequest).toHaveBeenCalledTimes(3);
    apiRequest.mockRejectedValueOnce(new Error("已更新"));
    const failed = manager.remove(entry);
    manager.settleConfirmation(true);
    await failed;
    expect(manager.error).toBe("已更新");
    expect(manager.applications).toHaveLength(1);
    const accepted = manager.remove(entry);
    manager.settleConfirmation(true);
    await accepted;
    expect(apiRequest).toHaveBeenLastCalledWith("/enterprise/open-pages/demo?appId=one&revision=3", { method:"DELETE" });
    expect(manager.applications).toHaveLength(0);
  } finally {
    app.unmount();
    vi.resetAllMocks();
  }
});

it("shows all role groups in the selected tenant and allows only the user's assigned active roles", async () => {
  const responses = {
    "/enterprise/open-pages": [],
    "/enterprise/open-pages/permissions": ["workspace:access"],
    "/enterprise/auth-management/tenants": [
      { id: "other", tenantName: "其他租户", current: false },
      { id: "current", tenantName: "当前租户", current: true },
    ],
    "/enterprise/users?tenantId=current": [
      { id: "local", username: "member", status: "enabled", roleIds: ["assigned", "expired"], permissionCodes: ["workspace:access"] },
      { id: "protected", username: "root", status: "enabled", protectedAccount: true },
    ],
    "/enterprise/roles?tenantId=current": [
      { id: "assigned", roleName: "已关联角色组", status: "enabled" },
      { id: "unassigned", roleName: "未关联角色组", status: "enabled" },
      { id: "expired", roleName: "到期角色组", status: "enabled", expiresAt: "2000-01-01T00:00:00Z" },
    ],
    "/enterprise/users?tenantId=other": [],
    "/enterprise/roles?tenantId=other": [],
  };
  apiRequest.mockImplementation(async path => responses[path]);
  const host = document.createElement("div");
  document.body.append(host);
  const app = createApp(OpenPageManager);
  const manager = app.mount(host);
  try {
    await vi.waitFor(() => expect(manager.tenants).toHaveLength(2));
    await manager.edit();
    const select = label => [...host.querySelectorAll("label")].find(node =>
      node.querySelector("span")?.textContent === label)?.querySelector("select");
    await vi.waitFor(() => expect(select("本地用户")?.disabled, host.textContent).toBe(false));
    const tenant = select("本地租户");
    expect(tenant.value).toBe("current");
    expect([...tenant.options].slice(1).map(option => option.textContent)).toEqual(["其他租户", "当前租户"]);
    const user = select("本地用户");
    expect([...user.options].map(option => option.value)).toEqual(["", "local"]);
    const checkbox = id => host.querySelector(`input[type=checkbox][value="${id}"]`);
    expect(checkbox("assigned").disabled).toBe(true);
    expect(checkbox("unassigned")).not.toBeNull();
    user.value = "local";
    user.dispatchEvent(new Event("change", { bubbles: true }));
    await vi.waitFor(() => expect(checkbox("assigned").disabled).toBe(false));
    expect(checkbox("unassigned").disabled).toBe(true);
    expect(checkbox("unassigned").closest("label").textContent).toContain("未分配给当前用户");
    expect(checkbox("expired").disabled).toBe(true);
    tenant.value = "other";
    tenant.dispatchEvent(new Event("change", { bubbles: true }));
    await vi.waitFor(() => expect(select("本地用户").textContent).toContain("暂无可用用户"));
    expect(host.textContent).not.toContain("已关联角色组");
  } finally {
    app.unmount();
    host.remove();
    vi.resetAllMocks();
  }
});
