import { apiRequest } from "../../services/api.js";

const bindings = new WeakMap();
const maxImageBytes = 8 * 1024 * 1024;

export function reportImagePlaceholder(tokens, index) {
  const token = tokens[index];
  const escape = value => String(value || "").replace(/[&<>"']/g,
    char => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[char]));
  return `<span class="chat-report-image" data-chat-report-image="${escape(token.attrGet("src"))}">${escape(token.content)}</span>`;
}

function outputPath(path) {
  return /^output\/(?:[^/\\\x00-\x1f]+\/)*[^/\\\x00-\x1f]+$/.test(path)
    && !path.split("/").some(part => part.startsWith("."));
}

export function archivePath(file) {
  const match = /^(?:coding-node|coding-node-partial):[^:]+:(output\/.+)$/.exec(file.sourceRef || "");
  return match && outputPath(match[1]) ? match[1] : "";
}

export function imagePath(source, entry, files) {
  try {
    const path = decodeURIComponent(source);
    if (/[:?#\\\x00-\x1f]/.test(path) || path.startsWith("//")) return;
    const rooted = /^(?:\/workspace\/|\/)?output\//.test(path);
    if (path.startsWith("/") && !rooted) return;
    const base = "https://report.invalid/";
    const absolute = rooted ? path.replace(/^(?:\/workspace\/|\/)/, "") : path;
    const encodePath = value => value.split("/").map(encodeURIComponent).join("/");
    const resolved = new URL(encodePath(absolute), rooted ? base : base + encodePath(entry));
    const local = decodeURIComponent(resolved.pathname.slice(1));
    if (!outputPath(local) || !/\.png$/i.test(local)) return;
    if (files.has(local)) return local;
    if (!rooted && !path.split("/").includes("..")) {
      const alternate = "output/chart/" + path.replace(/^(\.\/)+/, "");
      if (files.has(alternate)) return alternate;
    }
  } catch { /* A malformed path stays as its alternative text. */ }
}

export function chatReportImageScope(result, target, workspaceContext, entryPath) {
  if (!target || result?.taskId !== target.taskId || result.runId !== target.runId) return null;
  const files = new Map();
  let reportEntry = "";
  for (const file of result.archivedFiles || []) {
    if (file.taskId !== target.taskId || file.runId !== target.runId || file.kind !== "ARTIFACT"
        || file.state !== "AVAILABLE" || !/^[a-f0-9]{64}$/.test(file.id || "")) continue;
    const path = archivePath(file);
    if (!path) continue;
    if (/\.md$/i.test(path) && (!reportEntry || /\/report\.md$/i.test(path))) reportEntry = path;
    if (/\.png$/i.test(path) && file.size <= maxImageBytes) files.set(path, file);
  }
  for (const file of result.files || []) {
    if (file.kind === "png" && outputPath(file.path) && !files.has(file.path)
        && /^[A-Za-z0-9+/]+={0,2}$/.test(file.content || "")) files.set(file.path, file);
  }
  return { files, entry: entryPath || reportEntry || "output/report/report.md", target, workspaceContext };
}

export async function archivedPngUrl(blob) {
  if (blob.size < 24 || blob.size > maxImageBytes) throw new Error("Invalid archived PNG size");
  const header = new DataView(await blob.slice(0, 24).arrayBuffer());
  const pixels = header.getUint32(16) * header.getUint32(20);
  if (header.getUint32(0) !== 0x89504e47 || header.getUint32(4) !== 0x0d0a1a0a
      || header.getUint32(8) !== 13 || header.getUint32(12) !== 0x49484452
      || !pixels || pixels > 16_000_000) throw new Error("Invalid archived PNG preview");
  return URL.createObjectURL(new Blob([blob], { type: "image/png" }));
}

function release(item) {
  item.controller?.abort();
  if (item.url?.startsWith("blob:")) URL.revokeObjectURL(item.url);
}

function updateImages(element, { value: scope }) {
  const pending = bindings.get(element) || new Map();
  bindings.set(element, pending);
  const required = new Map();
  for (const placeholder of element.querySelectorAll("[data-chat-report-image]")) {
    const path = scope && imagePath(placeholder.dataset.chatReportImage, scope.entry, scope.files);
    const file = path && scope.files.get(path);
    const key = file && `${scope.target.runId}/${scope.target.taskId}/${file.id || path + "/" + file.sha256}`;
    const image = placeholder.firstElementChild;
    if (image && (!key || image.getAttribute("src") !== pending.get(key)?.url))
      placeholder.textContent = image.alt;
    if (!key) continue;
    if (!required.has(key)) required.set(key, { file, elements: [] });
    required.get(key).elements.push(placeholder);
  }
  for (const [key, item] of pending) {
    if (required.has(key)) continue;
    release(item);
    pending.delete(key);
  }
  for (const [key, { file, elements }] of required) {
    function display(item) {
      for (const placeholder of item.elements) {
        const previous = placeholder.firstElementChild;
        const alt = previous?.alt ?? placeholder.textContent;
        if (previous?.getAttribute("src") === item.url) continue;
        const image = element.ownerDocument.createElement("img");
        image.alt = alt;
        image.src = item.url;
        image.loading = "lazy";
        placeholder.replaceChildren(image);
      }
    }
    const current = pending.get(key);
    if (current) {
      current.elements = elements;
      if (current.url) display(current);
      continue;
    }
    const item = { elements };
    pending.set(key, item);
    if (!file.id) {
      item.url = "data:image/png;base64," + file.content;
      display(item);
      continue;
    }
    const controller = new AbortController();
    item.controller = controller;
    apiRequest(`/coding/tasks/runs/${file.runId}/${file.taskId}/delivery/${file.id}/content?preview=true`, {
      responseType: "reportPreview", workspaceContext: scope.workspaceContext, cache: "no-store", signal: controller.signal
    }).then(archivedPngUrl).then(url => {
      if (controller.signal.aborted) URL.revokeObjectURL(url);
      else {
        item.url = url;
        display(item);
      }
    }).catch(() => { /* Keep the report readable when an image cannot be opened. */ });
  }
}

export const nativeReportImages = {
  mounted: updateImages,
  updated: updateImages,
  beforeUnmount(element) {
    for (const item of bindings.get(element)?.values() || []) release(item);
    bindings.delete(element);
  }
};
