import assert from "node:assert/strict";
import { chromium, firefox, request } from "playwright-core";

const platform = process.env.IFRAME_PLATFORM || "https://127.0.0.1:18443";
const portal = process.env.IFRAME_PORTAL || "https://portal.localhost:18444";
const otherPortal = process.env.IFRAME_OTHER_PORTAL || "https://portal.localhost:18446";
const endpoint = process.env.IFRAME_VERIFY_URL || "https://portal-iframe.fixture:18444/fixture/verify";
const password = process.env.IFRAME_ADMIN_PASSWORD;
assert.ok(password, "IFRAME_ADMIN_PASSWORD is required for the isolated platform");
const provider = "iframe-" + Date.now().toString(36);
const enterprise = platform + "/api/v1/enterprise";
const management = "/auth-management";
const api = await request.newContext({ ignoreHTTPSErrors: true });
const fixturePrefix = "ld-" + Date.now().toString(36);

async function send(path, method = "GET", data, bearer, expected = 200) {
  const response = await api.fetch(enterprise + path, {
    method, data, headers: bearer ? { Authorization: "Bearer " + bearer } : {}
  });
  assert.match(response.headers()["content-type"] || "", /application\/json/, method + " " + path + " HTTP " + response.status());
  const payload = await response.json();
  const result = response.ok() ? payload.code : response.status();
  assert.equal(result, expected, method + " " + path + " " + (payload.message || payload.error || ""));
  return payload.data;
}

async function fixtureToken(identity, aiAccess = true) {
  const response = await api.post(portal.replace("portal.localhost", "127.0.0.1") + "/fixture/login", {
    data: { identity, aiAccess }
  });
  assert.ok(response.ok());
  return (await response.json()).token;
}

const admin = await send("/auth/login", "POST", { username: "admin", password });
const role = await send("/roles", "POST", {
  tenantId: admin.user.tenantId, roleCode: fixturePrefix, roleName: "iframe fixture " + fixturePrefix
}, admin.token);
const permissions = await send("/permissions", "GET", undefined, admin.token);
const permissionIds = ["account:self:read", "workspace:chat:conversation", "capability:data-science:images"].map(code => {
  const permission = permissions.find(candidate => candidate.permissionCode === code);
  assert.ok(permission, code);
  return permission.id;
});
await send("/roles/" + role.id + "/authorization", "PUT", {
  permissionIds, orgScopes: [], agentIds: []
}, admin.token);
const config = {
  name: "Isolated iframe verification", protocol: "SESSION_TOKEN", identityPath: "identity.id",
  admissionPath: "aiAccess", autoProvision: false, syncProfile: false,
  sessionToken: {
    endpoint, method: "GET", headerName: "Authorization", headerScheme: "Bearer",
    activePath: "active", expiresAtPath: "expiresAt", timeoutMillis: 3000, localSessionSeconds: 30,
    portalOrigin: portal, embed: { enabled: true, hideNavigation: true, hideSidebar: false, hideLogout: true }
  }
};
const source = management + "/providers/" + provider;
const users = {};
for (const identity of ["portal-user-a", "portal-user-b"]) {
  users[identity] = await send("/users", "POST", {
    user: { tenantId: admin.user.tenantId, username: fixturePrefix + "-" + identity.slice(-1),
      displayName: identity, passwordHash: "fixture-local-" + fixturePrefix },
    roleIds: [role.id]
  }, admin.token);
}

const ordinary = await api.get(platform + "/index.html");
assert.equal(ordinary.headers()["x-frame-options"], "SAMEORIGIN");
assert.equal(ordinary.headers()["content-security-policy"], "frame-ancestors 'self'");
const entry = platform + "/index.html?externalProvider=" + provider + "&embed=iframe";
const prePublish = await api.get(entry);
assert.equal(prePublish.headers()["content-security-policy"], "frame-ancestors 'self'");
await send(source + "/draft", "PUT", { tenantId: admin.user.tenantId, config }, admin.token);
const credentials = await fixtureToken("portal-user-a");
const validation = await send(source + "/test", "POST", { revision: 1, credential: credentials }, admin.token);
assert.equal(validation.passed, true, validation.message);
await send(source + "/publish", "POST", { revision: 1 }, admin.token);
await send(management + "/policy", "PUT", { mode: "MIXED", localAllowed: true, landingPath: "/" }, admin.token);
for (const [identity, user] of Object.entries(users)) {
  await send(management + "/users/" + user.id + "/bindings", "PUT", {
    code: provider, externalId: identity, enabled: true
  }, admin.token);
}

const frameHeaders = (await api.get(entry)).headers();
assert.equal(frameHeaders["content-security-policy"], "frame-ancestors 'self' " + portal);
assert.equal(frameHeaders["x-frame-options"], undefined);
assert.match(frameHeaders["cache-control"], /no-store/);
assert.equal((await api.get(entry + "&externalProvider=other")).headers()["x-frame-options"], "SAMEORIGIN");
const payload = { providerCode: provider, credential: credentials, mode: "iframe", portalOrigin: portal };
await send("/auth/external", "POST", { ...payload, portalOrigin: otherPortal }, undefined, 401);
await send("/auth/external", "POST", { ...payload, credential: "expired-fixture" }, undefined, 401);
await send("/auth/external", "POST", { ...payload, credential: await fixtureToken("unbound") }, undefined, 401);
await send("/auth/external", "POST", { ...payload, credential: await fixtureToken("portal-user-a", false) }, undefined, 401);
await send("/auth/me", "GET", undefined, credentials, 401);
const exchange = await send("/auth/external", "POST", payload);
assert.equal((await send("/auth/me", "GET", undefined, exchange.token)).id, users["portal-user-a"].id);
await send(management + "/settings", "GET", undefined, exchange.token, 403);
await send("/auth/external/logout", "POST", undefined, exchange.token);
await send("/auth/me", "GET", undefined, exchange.token, 401);
console.log("Isolated HTTP checks passed");

const engines = {
  chromium: [chromium, { executablePath: process.env.IFRAME_CHROMIUM, args: [
    "--no-proxy-server", "--test-third-party-cookie-phaseout", "--host-resolver-rules=MAP portal.localhost 127.0.0.1"
  ] }],
  firefox: [firefox, { executablePath: process.env.IFRAME_FIREFOX, firefoxUserPrefs: {
    "network.proxy.type": 0, "network.cookie.cookieBehavior": 1, "network.dns.localDomains": "portal.localhost"
  } }]
};
for (const [name, [engine, launchOptions]] of Object.entries(engines)) {
  const browser = await engine.launch(launchOptions);
  try {
    const context = await browser.newContext({ ignoreHTTPSErrors: true });
    const page = await context.newPage();
    const pageErrors = [];
    page.on("pageerror", error => pageErrors.push(error.message));
    const suffix = "?platform=" + encodeURIComponent(platform) + "&provider=" + encodeURIComponent(provider);
    await page.goto(otherPortal + suffix);
    await page.click("#enter");
    await page.waitForTimeout(1400);
    assert.ok(!page.frames().some(frame => frame.url() === entry), name + " must block unauthorized ancestors");
    await page.goto(portal + suffix);
    const exchanged = [];
    page.on("response", async response => {
      if (!response.url().endsWith("/auth/external") || response.request().method() !== "POST") return;
      const payload = await response.json().catch(() => null);
      if (payload?.data?.user) exchanged.push(payload.data);
    });
    const status = page.locator("#status");
    await page.click("#enter");
    await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
    assert.equal(exchanged.at(-1)?.user.id, users["portal-user-a"].id);
    assert.equal(context.pages().length, 1);
    const frame = page.frames().find(candidate => candidate.url().startsWith(entry));
    assert.equal(await frame.evaluate(() => {
      try { return Boolean(localStorage.getItem("chatchat.auth.session")); } catch { return false; }
    }), false);
    const results = await frame.evaluate(async ({ token, user }) => {
      const headers = { Authorization: "Bearer " + token };
      const created = await fetch("/api/v1/conversations", {
        method: "POST", headers: { ...headers, "Content-Type": "application/json" },
        body: JSON.stringify({ userId: user.username, tenantId: user.tenantId, title: "iframe fixture history" })
      }).then(response => response.json());
      const history = await fetch("/api/v1/conversations/user/" + encodeURIComponent(user.username) + "/summaries",
        { headers }).then(response => response.json());
      const png = Uint8Array.from(atob("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+XgowAAAAASUVORK5CYII="),
        character => character.charCodeAt(0));
      const form = new FormData();
      form.set("file", new File([png], "iframe-fixture.png", { type: "image/png" }));
      const upload = await fetch("/api/v1/images/upload", { method: "POST", headers, body: form }).then(response => response.json());
      return {
        created: created.code, listed: history.data?.some(item => item.id === created.data?.id), uploaded: upload.code,
        createMessage: created.message, historyMessage: history.message, uploadMessage: upload.message
      };
    }, exchanged.at(-1));
    assert.equal(results.created, 200, results.createMessage);
    assert.equal(results.listed, true, results.historyMessage);
    assert.equal(results.uploaded, 200, results.uploadMessage);
    await page.waitForResponse(response => response.url().endsWith("/auth/external") && response.ok(), { timeout: 35_000 });
    await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
    assert.equal(exchanged.length, 2);
    await Promise.all([
      page.waitForResponse(response => response.url().endsWith("/auth/external") && response.ok()),
      frame.evaluate(() => location.reload())
    ]);
    await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
    await page.click("#logout");
    await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:logout-success");
    await page.selectOption("#identity", "portal-user-b");
    await page.click("#enter");
    await page.waitForFunction(() => document.querySelector("#status").value === "lingdong:login-success");
    assert.equal(exchanged.at(-1)?.user.id, users["portal-user-b"].id);
    assert.equal(await status.textContent(), "lingdong:login-success");
    const legacyEntry = entry.replace("&embed=iframe", "");
    const popupCredential = await fixtureToken("portal-user-b");
    const [popup] = await Promise.all([
      page.waitForEvent("popup"),
      page.evaluate(({ url, code, origin, token }) => {
        let peer;
        window.addEventListener("message", event => {
          const data = event.data;
          if (event.source !== peer || event.origin !== origin || data?.type !== "lingdong:login-ready"
              || data.providerCode !== code || typeof data.nonce !== "string") return;
          peer.postMessage({ type: "lingdong:session-token", providerCode: code, nonce: data.nonce, token }, origin);
        });
        peer = window.open(url);
      }, { url: legacyEntry, code: provider, origin: platform, token: popupCredential })
    ]);
    await popup.waitForURL(url => !url.searchParams.has("externalProvider") && url.origin === platform);
    await popup.close();
    assert.deepEqual(pageErrors, [], name + " unexpected page errors");
    console.log(name + " authentication, reload, renewal, logout, user switch, popup, history and image upload passed");
  } finally {
    await browser.close();
  }
}

const beforePublish = await send("/auth/external", "POST", payload);
await send(source + "/draft", "PUT", {
  tenantId: admin.user.tenantId, expectedRevision: 1,
  config: { ...config, sessionToken: { ...config.sessionToken, embed: { ...config.sessionToken.embed, enabled: false } } }
}, admin.token);
assert.equal((await send(source + "/test", "POST", { revision: 2, credential: credentials }, admin.token)).passed, true);
await send(source + "/publish", "POST", { revision: 2 }, admin.token);
assert.equal((await api.get(entry)).headers()["x-frame-options"], "SAMEORIGIN");
await send("/auth/me", "GET", undefined, beforePublish.token, 401);
await send("/auth/external", "POST", payload, undefined, 401);
const popupSession = await send("/auth/external", "POST", { providerCode: provider, credential: credentials });
await send(source + "/active", "PUT", { revision: 1, enabled: true }, admin.token);
assert.equal((await api.get(entry)).headers()["content-security-policy"], "frame-ancestors 'self' " + portal);
await send("/auth/me", "GET", undefined, popupSession.token, 401);
await send(source + "/active", "PUT", { revision: 1, enabled: false }, admin.token);
assert.equal((await api.get(entry)).headers()["x-frame-options"], "SAMEORIGIN");
await send("/auth/external", "POST", payload, undefined, 401);
console.log("Published iframe disable, source rollback and session revocation passed");
await api.dispose();
