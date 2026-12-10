const status = document.querySelector("#status");
const login = document.querySelector("#login");
const form = login.querySelector("form");
const input = document.querySelector("#access-key");
const frame = document.querySelector("#workspace");
const logout = document.querySelector("#logout");
const configure = document.querySelector("#configure");
const dialog = document.querySelector("#connections");
const picker = document.querySelector("#saved-connection");
const connectionForm = document.querySelector("#connection-form");
const test = document.querySelector("#test-connection");
const save = document.querySelector("#save-connection");
const open = document.querySelector("#open-connection");
const connectionStatus = document.querySelector("#connection-status");
const connectionName = document.querySelector("#connection-name");
const tabStorageKey = "iframe-business-verifier-tab";
const newTabId = () => Array.from(crypto.getRandomValues(new Uint8Array(16)),
  n => n.toString(16).padStart(2, "0")).join("");

function portalTabId() {
  try {
    // A newly opened tab can inherit sessionStorage from its opener. Only a reload resumes it.
    const navigation = performance.getEntriesByType("navigation")[0];
    const previous = navigation?.type === "reload" ? sessionStorage.getItem(tabStorageKey) : null;
    if (previous && /^[a-f0-9]{32}$/.test(previous)) return previous;
    const id = newTabId();
    sessionStorage.setItem(tabStorageKey, id);
    return id;
  } catch {
    return newTabId();
  }
}

const tab = portalTabId();
let config;
let available = [];
let pending;
let timeout;

function state(message, value = "") {
  status.textContent = message;
  status.dataset.state = value;
}

async function post(path, body) {
  const response = await fetch(path, {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  });
  if (response.status >= 500 && !response.headers.get("content-type")?.includes("application/json")) throw new Error("验证服务暂不可用");
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || "请求失败");
  return data;
}

function start() {
  login.hidden = true;
  frame.hidden = false;
  logout.hidden = false;
  configure.hidden = false;
  connectionName.hidden = false;
  connectionName.textContent = config.name;
  connectionName.title = config.platform;
  state("正在连接平台");
  timeout = setTimeout(() => state("平台未完成握手，请检查嵌入来源或网络", "error"), 25000);
  frame.src = config.platform + "/embed/" + config.code;
}

window.addEventListener("message", async ({ source, origin, data }) => {
  if (!config || origin !== config.platform || source !== frame.contentWindow ||
      data?.providerCode !== config.code || typeof data.nonce !== "string" || !/^[a-f0-9]{32}$/.test(data.nonce)) return;
  if (data.type === "lingdong:login-success" && data.nonce === pending) {
    clearTimeout(timeout);
    pending = null;
    state("工作空间已连接", "ready");
  }
  if (data.type === "lingdong:login-error" && data.nonce === pending) {
    clearTimeout(timeout);
    pending = null;
    state("平台未能初始化工作空间", "error");
  }
  if (!["lingdong:login-ready", "lingdong:refresh-required"].includes(data.type) || pending) return;
  pending = data.nonce;
  state(data.type === "lingdong:refresh-required" ? "正在续期" : "正在认证");
  try {
    const { token } = await post("/api/lease", { tab, connectionId: config.id, revision: config.revision });
    if (pending !== data.nonce) return;
    frame.contentWindow.postMessage({ type: "lingdong:session-token", providerCode: config.code, nonce: data.nonce, token }, config.platform);
  } catch (error) {
    if (pending !== data.nonce) return;
    clearTimeout(timeout);
    pending = null;
    state(error.message, "error");
  }
});

form.addEventListener("submit", async event => {
  event.preventDefault();
  try {
    await post("/api/login", { key: input.value });
    input.value = "";
    await initialize();
  } catch (error) {
    state(error.message, "error");
  }
});

logout.addEventListener("click", async () => {
  try {
    await post("/api/logout", {});
    window.location.reload();
  } catch (error) {
    state(error.message, "error");
  }
});

function selectedConnection() {
  return available.find(connection => connection.id === picker.value);
}

function fillConnectionForm() {
  const current = selectedConnection();
  for (const name of ["name", "platform", "code", "appId", "appSecret"]) {
    const field = connectionForm.elements.namedItem(name);
    field.value = name === "appSecret" ? "" : current?.[name] ?? "";
    field.readOnly = current?.id === "default";
  }
  open.disabled = !current;
  save.disabled = current?.id === "default";
  connectionStatus.textContent = "";
}

function useConnection(id) {
  const url = new URL(window.location.href);
  if (id === "default") url.searchParams.delete("connection");
  else url.searchParams.set("connection", id);
  // A real reload lets the server send the updated frame-src policy and resumes this tab.
  history.replaceState(null, "", url);
  window.location.reload();
}

function connectionInput() {
  return { id: selectedConnection()?.id, ...Object.fromEntries(new FormData(connectionForm)) };
}

async function configureAction(action) {
  if (!connectionForm.reportValidity()) return;
  picker.disabled = test.disabled = save.disabled = open.disabled = true;
  connectionStatus.textContent = "正在处理…";
  connectionStatus.dataset.state = "";
  try {
    if (action === "test") {
      await post("/api/connections/test", connectionInput());
      connectionStatus.textContent = "平台、嵌入来源和应用凭证验证通过";
      connectionStatus.dataset.state = "ready";
    } else {
      const { connection } = await post("/api/connections", connectionInput());
      useConnection(connection.id);
    }
  } catch (error) {
    connectionStatus.textContent = error.message;
    connectionStatus.dataset.state = "error";
  } finally {
    if (action === "save") connectionForm.elements.namedItem("appSecret").value = "";
    picker.disabled = test.disabled = false;
    open.disabled = !selectedConnection();
    save.disabled = selectedConnection()?.id === "default";
  }
}

configure.addEventListener("click", () => {
  picker.replaceChildren(...available.map(connection => new Option(connection.name, connection.id)),
    new Option("新建连接", "new"));
  picker.value = config.id;
  fillConnectionForm();
  dialog.showModal();
});
picker.addEventListener("change", fillConnectionForm);
document.querySelector("#close-config").addEventListener("click", () => dialog.close());
dialog.addEventListener("close", () => { connectionForm.elements.namedItem("appSecret").value = ""; });
open.addEventListener("click", () => { if (selectedConnection()) useConnection(picker.value); });
test.addEventListener("click", () => configureAction("test"));
connectionForm.addEventListener("submit", event => {
  event.preventDefault();
  if (!save.disabled) configureAction("save");
});

async function initialize() {
  const response = await fetch("/api/config");
  if (!response.ok) throw new Error("验证服务暂不可用");
  const settings = await response.json();
  if (!settings.authenticated) {
    login.hidden = false;
    state("等待验证");
    input.focus();
    return;
  }
  available = settings.connections;
  const selected = new URLSearchParams(location.search).get("connection") || "default";
  config = available.find(connection => connection.id === selected) || available[0];
  document.querySelector("#portal-origin").textContent = settings.portal;
  start();
}

try {
  await initialize();
} catch {
  state("验证服务暂不可用", "error");
}
