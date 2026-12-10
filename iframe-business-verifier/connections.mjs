import { randomUUID } from "node:crypto";
import { mkdir, readFile, rename, unlink, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";

export function parseOrigin(value) {
  const url = new URL(value);
  if (!["http:", "https:"].includes(url.protocol) || url.username || url.password
      || url.pathname !== "/" || url.search || url.hash) {
    throw new Error("请填写 HTTP 或 HTTPS 平台地址，地址只包含主机与端口");
  }
  return url;
}

function isPrivateIpv4(host) {
  if (!/^\d+\.\d+\.\d+\.\d+$/.test(host)) return false;
  const [a, b] = host.split(".").map(Number);
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

const summary = ({ id, name, platform, code, appId, revision }) => ({ id, name, platform, code, appId, revision });

export async function connectionStore(defaultConnection) {
  const approved = new Set([
    defaultConnection.platform,
    ...(process.env.PLATFORM_ALLOWED_ORIGINS ?? "").split(",").filter(value => value.trim())
      .map(value => parseOrigin(value.trim()).origin),
  ]);
  const path = process.env.PORTAL_STATE_FILE
    || join(process.env.STATE_DIRECTORY || ".", "connections.json");
  let saved = [];
  try {
    saved = JSON.parse(await readFile(path, "utf8"));
    if (!Array.isArray(saved)) throw new Error("Invalid portal connection store");
  } catch (error) {
    if (error.code !== "ENOENT") throw error;
  }
  let writes = Promise.resolve();

  function draft(input, existing) {
    if (!input || typeof input.platform !== "string") throw new Error("请输入平台地址");
    const url = parseOrigin(input.platform.trim());
    if (!approved.has(url.origin) && !isPrivateIpv4(url.hostname))
      throw new Error("该地址不在验证范围内，请使用内网 IPv4 或由管理员登记平台地址");
    const name = typeof input.name === "string" ? input.name.trim() : "";
    const code = typeof input.code === "string" ? input.code.trim() : "";
    const appId = typeof input.appId === "string" ? input.appId.trim() : "";
    const sameApp = existing?.platform === url.origin && existing.code === code && existing.appId === appId;
    const enteredSecret = typeof input.appSecret === "string" ? input.appSecret.trim() : "";
    const appSecret = enteredSecret || (sameApp ? existing.appSecret : "");
    if (!name || name.length > 60 || !/^[a-z][a-z0-9-]{0,62}$/.test(code)
        || !/^[A-Za-z0-9_-]{1,64}$/.test(appId) || !appSecret || appSecret.length > 256)
      throw new Error("请填写连接名称、有效的开放应用编码、App ID 和 App Secret");
    return {
      id: existing?.id ?? randomUUID(), name, platform: url.origin, code, appId, appSecret,
      revision: sameApp && existing.appSecret === appSecret ? existing.revision : randomUUID(),
    };
  }

  // Validate stored endpoints against the current list before permitting server requests.
  saved = saved.map(item => draft({ ...item, appSecret: item.appSecret }, item));
  const find = id => id === defaultConnection.id ? defaultConnection : saved.find(value => value.id === id);

  function save(input) {
    const result = writes.then(async () => {
      const existing = input?.id ? find(input.id) : undefined;
      if (input?.id && (!existing || existing.id === defaultConnection.id)) throw new Error("请选择可编辑的连接");
      if (!existing && saved.length >= 24) throw new Error("已达到保存连接数量上限");
      const value = draft(input, existing);
      const next = existing ? saved.map(item => item.id === existing.id ? value : item) : [...saved, value];
      const temporary = path + "." + randomUUID() + ".tmp";
      await mkdir(dirname(path), { recursive: true, mode: 0o700 });
      try {
        await writeFile(temporary, JSON.stringify(next), { mode: 0o600, flag: "wx" });
        await rename(temporary, path);
      } finally {
        await unlink(temporary).catch(() => {});
      }
      saved = next;
      return summary(value);
    });
    writes = result.catch(() => {});
    return result;
  }

  return {
    defaultConnection,
    find,
    list: () => [defaultConnection, ...saved].map(summary),
    draft: input => {
      const existing = input?.id ? find(input.id) : undefined;
      if (input?.id && !existing) throw new Error("找不到该连接配置");
      return draft(input, existing);
    },
    save,
  };
}
