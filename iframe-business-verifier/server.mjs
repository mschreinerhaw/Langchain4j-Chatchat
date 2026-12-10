import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { connectionStore, parseOrigin } from "./connections.mjs";

const required = name => {
  const value = process.env[name];
  if (!value) throw new Error(name + " is required");
  return value;
};
const platform = parseOrigin(required("PLATFORM_ORIGIN")).origin;
const portal = parseOrigin(required("PORTAL_ORIGIN")).origin;
const code = required("APP_CODE");
if (!/^[a-z][a-z0-9-]{0,62}$/.test(code)) throw new Error("Invalid APP_CODE");
const connections = await connectionStore({
  id: "default", name: "默认验证环境", platform, code, revision: "default",
  appId: required("APP_ID"), appSecret: required("APP_SECRET"),
});
const digest = value => createHash("sha256").update(value).digest();
const accessKey = digest(required("PORTAL_ACCESS_KEY"));
const cookieName = "iframe_verifier";
const maxAge = 8 * 60 * 60;
const sessions = new Map();
const assets = new Map(await Promise.all([
  ["/", "index.html", "text/html; charset=utf-8"],
  ["/portal.js", "portal.js", "text/javascript; charset=utf-8"],
  ["/portal.css", "portal.css", "text/css; charset=utf-8"],
].map(async ([route, file, type]) => [route, [type, await readFile(new URL("./public/" + file, import.meta.url))]])));

function json(res, status, payload) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" }).end(JSON.stringify(payload));
}

async function body(req) {
  let size = 0;
  const chunks = [];
  for await (const chunk of req) {
    size += chunk.length;
    if (size > 4096) throw new Error("Request too large");
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function sessionId(req) {
  return (req.headers.cookie || "").split(/;\s*/).find(part => part.startsWith(cookieName + "="))?.slice(cookieName.length + 1);
}

function cookie(res, value, age) {
  const secure = portal.startsWith("https:") ? "; Secure" : "";
  res.setHeader("Set-Cookie", cookieName + "=" + value + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + age + secure);
}

async function issueToken(connection, resumeToken) {
  const response = await fetch(connection.platform + "/api/v1/open-pages/token", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ appId: connection.appId, appSecret: connection.appSecret, resumeToken }),
    signal: AbortSignal.timeout(12000), redirect: "error",
  });
  const envelope = await response.json();
  const data = envelope.data;
  if (response.ok && envelope.code === 200 && data?.token && data?.resumeToken) return data;
  if (resumeToken && (response.status === 401 || envelope.code === 401)) return issueToken(connection);
  throw new Error("Platform rejected token request");
}

async function lease(session, tab, connection) {
  const key = [tab, connection.id, connection.revision].join(":");
  const previous = session.tabs.get(key);
  if (previous?.pending) return previous.pending;
  if (!previous && session.tabs.size >= 40) throw new Error("Too many open verification tabs");
  const slot = { platform: connection.platform, resumeToken: previous?.resumeToken, token: previous?.token };
  slot.pending = (async () => {
    const data = await issueToken(connection, slot.resumeToken);
    slot.resumeToken = data.resumeToken;
    slot.token = data.token;
    return data.token;
  })();
  session.tabs.set(key, slot);
  try {
    return await slot.pending;
  } catch (error) {
    if (!slot.resumeToken) session.tabs.delete(key);
    throw error;
  } finally {
    slot.pending = null;
  }
}

async function revokeToken(platform, token, preserveHistory) {
  const suffix = preserveHistory ? "?preserveHistory=true" : "";
  const response = await fetch(platform + "/api/v1/open-pages/logout" + suffix, {
    method: "POST", headers: { Authorization: "Bearer " + token },
    signal: AbortSignal.timeout(6000), redirect: "error",
  });
  if (response.status !== 401 && (!response.ok || (await response.json()).code !== 200))
    throw new Error("Platform rejected logout");
}

async function testConnection(input) {
  const connection = connections.draft(input);
  const response = await fetch(connection.platform + "/api/v1/open-pages/options/" + connection.code, {
    signal: AbortSignal.timeout(6000), redirect: "error",
  });
  const options = await response.json();
  if (!response.ok || options.code !== 200) throw new Error("平台未找到已启用的开放应用，请检查平台地址和应用编码");
  if (options.data?.portalOrigin !== portal) throw new Error("开放应用的允许嵌入来源与本验证门户地址不一致");
  let issued;
  try {
    issued = await issueToken(connection);
  } catch {
    throw new Error("开放应用凭证申请失败，请检查 App ID、App Secret 和绑定权限");
  }
  await revokeToken(connection.platform, issued.token, false);
}

async function signOut(session) {
  session.authenticated = false;
  session.closing = Promise.allSettled(Array.from(session.tabs.values(), async slot => {
    if (slot.pending) await slot.pending.catch(() => {});
    if (!slot.token) return;
    await revokeToken(slot.platform, slot.token, true);
    delete slot.token;
  }));
  return session.closing;
}

const server = createServer(async (req, res) => {
  res.setHeader("Cache-Control", "no-store");
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
  const frameOrigins = [...new Set(connections.list().map(connection => connection.platform))].join(" ");
  res.setHeader("Content-Security-Policy", "default-src 'self'; frame-src " + frameOrigins + "; frame-ancestors 'none'; form-action 'self'; base-uri 'none'");
  const path = req.url?.split("?")[0];
  if (req.method === "GET" && assets.has(path)) {
    const [type, content] = assets.get(path);
    return res.writeHead(200, { "Content-Type": type }).end(content);
  }
  if (req.method === "GET" && path === "/health") return json(res, 200, { ok: true });
  const id = sessionId(req);
  const session = sessions.get(id);
  const remembered = session && session.until > Date.now();
  const active = remembered && session.authenticated;
  if (req.method === "GET" && path === "/api/config") {
    return json(res, 200, { authenticated: Boolean(active), platform, code,
      portal, connections: active ? connections.list() : [] });
  }
  if (req.method !== "POST" || !["/api/login", "/api/logout", "/api/lease", "/api/connections", "/api/connections/test"].includes(path))
    return json(res, 404, { error: "Not found" });
  if (req.headers.origin !== portal || !req.headers["content-type"]?.startsWith("application/json")) {
    return json(res, 403, { error: "Invalid portal origin" });
  }
  if (path === "/api/login") {
    const data = await body(req).catch(() => null);
    if (typeof data?.key !== "string" || !timingSafeEqual(digest(data.key), accessKey)) return json(res, 401, { error: "验证口令错误" });
    if (remembered && session.closing) await session.closing;
    const previous = remembered && sessions.get(id) === session ? session : null;
    if (previous) sessions.delete(id);
    for (const [key, value] of sessions) if (value.until <= Date.now()) sessions.delete(key);
    if (sessions.size >= 200) return json(res, 429, { error: "验证会话已满" });
    const next = randomBytes(32).toString("hex");
    sessions.set(next, { until: Date.now() + maxAge * 1000, authenticated: true, tabs: previous?.tabs ?? new Map() });
    cookie(res, next, maxAge);
    return json(res, 200, { ok: true });
  }
  if (path === "/api/logout") {
    if (remembered) {
      const outcomes = await (session.closing ?? signOut(session));
      if (outcomes.some(outcome => outcome.status === "rejected")) {
        session.closing = null;
        return json(res, 502, { error: "平台退出请求失败，请重试" });
      }
    }
    return json(res, 200, { ok: true });
  }
  if (!active) return json(res, 401, { error: "请重新登录验证门户" });
  const data = await body(req).catch(() => null);
  if (sessions.get(id) !== session || !session.authenticated) return json(res, 401, { error: "请重新登录验证门户" });
  if (path === "/api/connections" || path === "/api/connections/test") {
    try {
      if (path.endsWith("/test")) {
        await testConnection(data);
        return json(res, 200, { ok: true });
      }
      return json(res, 200, { connection: await connections.save(data) });
    } catch (error) {
      return json(res, 400, { error: !error.code && /^[\u3400-\u9FFF]/.test(error.message)
        ? error.message : "连接配置或平台请求失败，请检查地址和服务状态" });
    }
  }
  if (typeof data?.tab !== "string" || !/^[a-f0-9]{32}$/.test(data.tab)) return json(res, 400, { error: "无效的浏览器会话" });
  const connection = connections.find(data.connectionId ?? connections.defaultConnection.id);
  if (!connection || (data.revision != null && data.revision !== connection.revision))
    return json(res, 409, { error: "连接配置已变更，请刷新门户" });
  try {
    const token = await lease(session, data.tab, connection);
    if (sessions.get(id) !== session || !session.authenticated) return json(res, 401, { error: "请重新登录验证门户" });
    return json(res, 200, { token });
  } catch {
    return json(res, 502, { error: "平台凭证申请失败，请检查开放应用和绑定权限" });
  }
});
server.requestTimeout = 20000;
server.listen(Number(process.env.PORT || 18210), "0.0.0.0", () => console.log("Iframe verification portal ready"));
