// @vitest-environment jsdom

import { createApp, h, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import AssetDataPreview from "../../components/AssetDataPreview.vue";
import { apiRequest } from "../../services/api";

vi.mock("../../services/api", () => ({ apiRequest: vi.fn() }));

it("loads one JSONL page at a time and returns to the previous cursor", async () => {
  apiRequest.mockImplementation(async path => path.endsWith("cursor=0") ? {
    table: {columns: ["名称"], rows: [["第一页"]]}, nextCursor: 244
  } : {table: {columns: ["名称"], rows: [["第二页"]]}, nextCursor: null});
  const host = document.createElement("div");
  const app = createApp({render: () => h(AssetDataPreview, {assetId: "data-file", mode: "rows"})});
  const flush = async () => { await Promise.resolve(); await nextTick(); };
  try {
    app.mount(host);
    await flush();
    expect(host.textContent).toContain("第一页");
    expect(apiRequest.mock.calls[0][0]).toBe("/data-science/user-assets/data-file/rows?cursor=0");
    const controls = host.querySelector(".asset-data-preview-controls");
    controls.querySelectorAll("button")[1].click();
    await flush();
    expect(apiRequest.mock.calls[1][0]).toBe("/data-science/user-assets/data-file/rows?cursor=244");
    expect(host.textContent).toContain("第二页");
    expect(host.textContent).not.toContain("第一页");
    expect(controls.querySelectorAll("button")[1].disabled).toBe(true);
    controls.querySelectorAll("button")[0].click();
    await flush();
    expect(host.textContent).toContain("第一页");
  } finally {
    app.unmount();
  }
});
