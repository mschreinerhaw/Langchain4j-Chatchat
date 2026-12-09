// @vitest-environment jsdom
import { createApp } from "vue";
import { expect, it, vi } from "vitest";
import OpenPageManager from "./OpenPageManager.vue";
import { apiRequest } from "../services/api.js";

vi.mock("../services/api.js", () => ({ apiRequest: vi.fn() }));

it("labels tenants using the auth API and loads the current tenant's assigned role groups", async () => {
  const responses = {
    "/enterprise/open-pages": [],
    "/enterprise/open-pages/permissions": ["workspace:access"],
    "/enterprise/auth-management/tenants": [
      { id: "other", tenantName: "其他租户", current: false },
      { id: "current", tenantName: "当前租户", current: true },
    ],
    "/enterprise/users?tenantId=current": [
      { id: "local", username: "member", status: "enabled", roleIds: ["assigned"], permissionCodes: ["workspace:access"] },
      { id: "protected", username: "root", status: "enabled", protectedAccount: true },
    ],
    "/enterprise/roles?tenantId=current": [
      { id: "assigned", roleName: "已关联角色组" },
      { id: "unassigned", roleName: "未关联角色组" },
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
    user.value = "local";
    user.dispatchEvent(new Event("change", { bubbles: true }));
    await vi.waitFor(() => expect(host.textContent).toContain("已关联角色组"));
    expect(host.textContent).not.toContain("未关联角色组");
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
