// @vitest-environment jsdom
import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import DataScienceView from "../../views/DataScienceView.vue";
import { fetchMcpPythonEnvironments } from "../../services/api";

vi.mock("../../services/api", () => ({ fetchMcpPythonEnvironments: vi.fn() }));
vi.mock("monaco-editor/esm/vs/editor/editor.api", () => ({}));
vi.mock("monaco-editor/esm/vs/editor/editor.all", () => ({}));
vi.mock("monaco-editor/esm/vs/basic-languages/python/python.contribution", () => ({}));

it("shows only the selected environment failure and preserves selection on recheck", async () => {
  const root = document.createElement("div");
  const app = createApp({ ...DataScienceView, mounted() {}, beforeUnmount() {} });
  const vm = app.mount(root);
  const catalog = ["a", "b", "ready"].map(id => ({
    id, name: id, status: "PUBLISHED", availability: id === "ready" ? "READY" : "UNAVAILABLE",
    availabilityMessage: "failure-" + id
  }));
  fetchMcpPythonEnvironments.mockResolvedValue(catalog);
  try {
    vm.environmentCatalog = catalog;
    vm.openAssetDialog();
    vm.assetForm.name = "test";
    await nextTick();
    await nextTick();
    const select = root.querySelector(".ds-modal select");
    const messages = () => Array.from(root.querySelectorAll(".ds-modal .ds-alert.error"), p => p.textContent.trim());
    expect(select.value).toBe("ready");
    expect(messages()).toEqual([]);
    for (const id of ["a", "b", "", "ready"]) {
      select.value = id;
      select.dispatchEvent(new Event("change"));
      await nextTick();
      await vm.refreshCatalog();
      expect(select.value).toBe(id);
      expect(messages()).toEqual(id === "a" || id === "b" ? ["failure-" + id] : []);
      expect(vm.canBindEnvironment).toBe(id === "ready");
    }
  } finally {
    app.unmount();
  }
});
