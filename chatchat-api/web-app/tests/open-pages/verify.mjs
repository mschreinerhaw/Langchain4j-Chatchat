import assert from "node:assert/strict";
import { createServer } from "node:http";
import { randomBytes } from "node:crypto";
import { chromium, firefox, request } from "playwright-core";

const platform = process.env.OPEN_PAGE_PLATFORM || "https://127.0.0.1:28443";
const password = process.env.OPEN_PAGE_ADMIN_PASSWORD;
assert.ok(password, "OPEN_PAGE_ADMIN_PASSWORD is required for the isolated platform");
const allowedPort = Number(process.env.OPEN_PAGE_PORT || 28550);
const deniedPort = allowedPort + 1;
const portalOrigin = "http://portal.localhost:" + allowedPort;
const api = await request.newContext({ ignoreHTTPSErrors: true });
const code = "open-" + randomBytes(6).toString("hex");
const headers = token => token ? { Authorization: "Bearer " + token } : {};

async function call(path, method = "GET", data, token) {
  const response = await api.fetch(platform + "/api/v1" + path, { method, data, headers: headers(token) });
  assert.match(response.headers()["content-type"] || "", /application\/json/, method + " " + path + " HTTP " + response.status());
  const body = await response.json();
  return { status: response.status(), code: body.code, data: body.data, message: body.message };
}

async function ok(path, method, data, token) {
  const result = await call(path, method, data, token);
  assert.equal(result.code, 200, method + " " + path + " " + (result.message || result.status));
  return result.data;
}

const admin = await ok("/enterprise/auth/login", "POST", { username: "admin", password });
const required = ["workspace:api:access", "workspace:zhice:access", "workspace:chat",
  "workspace:chat:interact", "workspace:chat:conversation", "capability:data-science:images"];
const permissions = await ok("/enterprise/permissions", "GET", undefined, admin.token);
const role = await ok("/enterprise/roles", "POST", {
  tenantId: admin.user.tenantId, roleCode: code, roleName: code,
}, admin.token);
await ok("/enterprise/roles/" + role.id + "/authorization", "PUT", {
  permissionIds: required.map(name => {
    const permission = permissions.find(candidate => candidate.permissionCode === name);
    assert.ok(permission, name);
    return permission.id;
  }), orgScopes: [], agentIds: [],
}, admin.token);
const user = await ok("/enterprise/users", "POST", {
  user: { tenantId: admin.user.tenantId, username: code, displayName: "Open page fixture", passwordHash: randomBytes(18).toString("hex") },
  roleIds: [role.id],
}, admin.token);
const settings = { name: "Open page fixture", workspace: "zhice", page: "chat", tenantId: user.tenantId,
  userId: user.id, roleIds: [role.id], permissionCodes: required, portalOrigin, ttlSeconds: 30,
  layout: { hideNavigation: true, hideSidebar: true, hideLogout: true }, enabled: true };
const managed = await ok("/enterprise/open-pages", "POST", { code, settings }, admin.token);
assert.ok(managed.appSecret);
assert.equal("secretHash" in managed.application, false);
const appId = managed.application.appId;
let secret = managed.appSecret;
const issue = resumeToken => ok("/open-pages/token", "POST", { appId, appSecret: secret, resumeToken });
assert.equal((await call("/open-pages/token", "POST", { appId, appSecret: "invalid" })).status, 401);
const a = await issue();
const b = await issue();
const first = await ok("/open-pages/session", "GET", undefined, a.token);
const second = await ok("/open-pages/session", "GET", undefined, b.token);
assert.notEqual(first.user.id, second.user.id);
assert.notEqual(first.user.id, user.id);
assert.equal(first.user.tenantId, user.tenantId);
const conversation = await ok("/conversations", "POST", { userId: first.user.id, title: "access session A" }, a.token);
assert.ok(conversation.id);
assert.equal((await call("/conversations/" + conversation.id, "GET", undefined, b.token)).status, 403);
assert.equal((await call("/workspaces/permissions/manifest", "GET", undefined, a.token)).status, 403);
assert.equal((await call("/enterprise/users", "GET", undefined, a.token)).status, 403);
assert.equal((await call("/interactions/chat", "POST", {
  conversationId: conversation.id, mode: "tool_direct", toolName: "fixture-denied", query: "fixture",
}, a.token)).code, 403);
if (process.env.OPEN_PAGE_TEST_ASSETS === "1") {
  const bytes = Buffer.from("sample,value\none,1\n");
  const created = await api.post(platform + "/api/v1/interactions/user-assets", {
    headers: headers(a.token), multipart: { file: { name: "fixture.csv", mimeType: "text/csv", buffer: bytes } },
  });
  assert.ok(created.ok(), "isolated asset upload HTTP " + created.status());
  const payload = await created.json();
  assert.equal(payload.code, 200, payload.message);
  const download = platform + "/api/v1/interactions/user-assets/" + payload.data.id + "/content";
  const own = await api.get(download, { headers: headers(a.token) });
  assert.ok(own.ok());
  assert.deepEqual(await own.body(), bytes);
  assert.equal((await api.get(download, { headers: headers(b.token) })).status(), 404);
  console.log("Private upload, download and cross-session denial verified using isolated object storage");
}
const renewal = await issue(a.resumeToken);
assert.equal((await ok("/open-pages/session", "GET", undefined, renewal.token)).user.id, first.user.id);
assert.equal((await call("/open-pages/session", "GET", undefined, a.token)).status, 401);
const entry = platform + "/embed/" + code;
const policy = await api.get(entry);
assert.equal(policy.headers()["content-security-policy"], "frame-ancestors " + portalOrigin);
assert.equal(policy.headers()["x-frame-options"], undefined);
assert.match(policy.headers()["cache-control"], /no-store/);
console.log("Open-page HTTP authentication, API scope, persisted owner and renewal verified");

const portal = `<!doctype html><meta charset="utf-8"><output id="status"></output>
<script type="module">
const frame = document.createElement("iframe");
const platform = ${JSON.stringify(platform)};
const code = ${JSON.stringify(code)};
const state = document.querySelector("#status");
window.addEventListener("message", async ({ origin, source, data }) => {
  if (origin !== platform || source !== frame.contentWindow || data?.providerCode !== code
      || !/^[a-f0-9]{32}$/.test(data.nonce)) return;
  state.value = data.type;
  if (data.type !== "lingdong:login-ready" && data.type !== "lingdong:refresh-required") return;
  const response = await fetch("/lease", { method: "POST" });
  if (!response.ok) return;
  const { token } = await response.json();
  frame.contentWindow.postMessage({ type: "lingdong:session-token", providerCode: code, nonce: data.nonce, token }, platform);
});
frame.title = "AI";
frame.src = ${JSON.stringify(entry)};
document.body.append(frame);
</script>`;

function serve(port) {
  let resume;
  const server = createServer(async (req, res) => {
    res.setHeader("Cache-Control", "no-store");
    if (req.method === "POST" && req.url === "/lease" && port === allowedPort) {
      try {
        const lease = await issue(resume);
        resume = lease.resumeToken;
        res.setHeader("Content-Type", "application/json");
        res.end(JSON.stringify({ token: lease.token }));
      } catch {
        res.writeHead(502).end();
      }
    } else if (req.method === "GET" && req.url === "/") {
      res.setHeader("Content-Type", "text/html;charset=utf-8");
      res.end(portal);
    } else {
      res.writeHead(404).end();
    }
  });
  return new Promise((resolve, reject) => server.once("error", reject).listen(port, "127.0.0.1", () => resolve(server)));
}

const servers = await Promise.all([serve(allowedPort), serve(deniedPort)]);
try {
  for (const [engine, options] of [
    [chromium, { executablePath: process.env.IFRAME_CHROMIUM, args: ["--no-proxy-server",
      "--test-third-party-cookie-phaseout", "--host-resolver-rules=MAP portal.localhost 127.0.0.1"] }],
    [firefox, { executablePath: process.env.IFRAME_FIREFOX, firefoxUserPrefs: {
      "network.proxy.type": 0, "network.cookie.cookieBehavior": 1, "network.dns.localDomains": "portal.localhost",
    } }],
  ]) {
    const browser = await engine.launch(options);
    try {
      const context = await browser.newContext({ ignoreHTTPSErrors: true });
      const page = await context.newPage();
      const errors = [];
      page.on("pageerror", error => errors.push(error.message));
      await page.goto("http://portal.localhost:" + deniedPort);
      assert.equal(page.frames().some(frame => frame.url().startsWith(entry)), false);
      await page.goto(portalOrigin);
      await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
      assert.equal(context.pages().length, 1);
      const frame = page.frames().find(candidate => candidate.url().startsWith(entry));
      assert.ok(frame);
      await frame.waitForURL(url => url.hash === "#/w/zhice/chat");
      await frame.locator(".chat-view").waitFor({ state: "visible" });
      await frame.evaluate(() => { location.hash = "#/w/permissions/systemAuth"; });
      await frame.waitForURL(url => url.hash === "#/w/zhice/chat");
      await page.waitForResponse(response => response.url().endsWith("/open-pages/session") && response.ok(),
        { timeout: 35_000 });
      await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
      assert.deepEqual(errors, []);
      console.log(engine.name() + " open page framing, route scope and browser renewal verified");
    } finally {
      await browser.close();
    }
  }
} finally {
  await Promise.all(servers.map(server => new Promise(resolve => server.close(resolve))));
}

if (process.env.OPEN_PAGE_REAL_MODEL) {
  const session = await issue();
  const modelName = process.env.OPEN_PAGE_REAL_MODEL;
  const reply = await call("/interactions/chat", "POST", {
    mode: "llm_chat", modelName, query: "Reply with exactly OPEN_PAGE_OK and nothing else.",
  }, session.token);
  assert.equal(reply.code, 200, "Real model response status " + reply.status);
  const chat = reply.data;
  assert.match(chat.answer, /OPEN_PAGE_OK/);
  const renewed = await issue(session.resumeToken);
  const stream = await api.post(platform + "/api/v1/interactions/chat/stream", {
    timeout: 45_000,
    headers: headers(renewed.token),
    data: { conversationId: chat.conversationId, modelName, mode: "llm_chat", query: "Reply with exactly STREAM_OK.", stream: true },
  });
  assert.ok(stream.ok());
  assert.match(stream.headers()["content-type"], /text\/event-stream/);
  const events = await stream.text();
  assert.match(events, /event:\s*delta/);
  assert.match(events, /event:\s*done/);
  assert.doesNotMatch(events, /event:\s*error/);
  console.log("Real model conversation and streaming verified under the open-page access token");
}

const beforeReset = await issue();
const reset = await ok("/enterprise/open-pages/" + code + "/reset-secret", "POST", {
  revision: managed.application.revision,
}, admin.token);
assert.equal((await call("/open-pages/session", "GET", undefined, beforeReset.token)).status, 401);
assert.equal((await call("/open-pages/token", "POST", { appId, appSecret: secret })).status, 401);
secret = reset.appSecret;
const last = await issue();
await ok("/enterprise/open-pages/" + code + "/disable", "POST", { revision: reset.application.revision }, admin.token);
assert.equal((await call("/open-pages/session", "GET", undefined, last.token)).status, 401);
assert.equal((await api.get(entry)).status(), 404);
console.log("Open-page secret reset and disable verified");
await api.dispose();
