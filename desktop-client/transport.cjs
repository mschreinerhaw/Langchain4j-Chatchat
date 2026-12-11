const { randomUUID } = require('node:crypto');

const API = '/api/v1';
const AUTH = API + '/enterprise/auth/';
const DESKTOP_HOST = 'desk';

function serverOrigin(value) {
  const url = new URL(String(value).trim());
  if (url.protocol !== 'https:' || url.username || url.password || url.pathname !== '/' || url.search || url.hash)
    throw new Error('请输入 HTTPS 服务地址，例如 https://ai.company.example。');
  return url.origin;
}

function authRoutes(path) {
  return path === AUTH + 'me' || path === AUTH + 'options' || path === AUTH + 'external/logout';
}

function createTransport(fetchRemote, expire) {
  let session;
  async function json(origin, path, input) {
    let response, result;
    try {
      response = await fetchRemote(origin + AUTH + path, {
        method: input === undefined ? 'GET' : 'POST',
        ...(input === undefined ? {} : { headers: { 'content-type': 'application/json' }, body: JSON.stringify(input) }),
        redirect: 'error', cache: 'no-store', credentials: 'omit', signal: AbortSignal.timeout(20000)
      });
      result = await response.json();
    } catch (failure) {
      if (failure.code === 'DESKTOP_CA_MISMATCH') throw failure;
      if (/CERT|SELF_SIGNED|UNABLE_TO_VERIFY|UNABLE_TO_GET_ISSUER/.test(failure.cause?.code ?? ''))
        throw Object.assign(new Error('无法验证服务证书，请检查服务地址和企业 CA。'), { code: 'DESKTOP_CERTIFICATE' });
      throw new Error('无法连接认证服务，请检查服务地址和网络。');
    }
    if (!response.ok || result.code !== 200)
      throw new Error(typeof result.message === 'string' ? result.message.slice(0, 220) : '服务验证失败。');
    return result.data;
  }
  return {
    async options(value) {
      const origin = serverOrigin(value);
      const result = await json(origin, 'desktop/options');
      return { origin, enabled: result.enabled === true, providers: (result.providers ?? [])
        .map(({ code, name, credentialType }) => ({ code, name, credentialType })) };
    },
    challenge(value, { providerCode, username }) {
      return json(serverOrigin(value), 'desktop/challenge', { providerCode, username });
    },
    async login(value, { providerCode, username, challengeId, captcha, accessKey }) {
      if (session) throw new Error('请先退出当前会话。');
      const origin = serverOrigin(value);
      const result = await json(origin, 'desktop/login', { providerCode, username, challengeId, captcha, accessKey });
      const local = providerCode === '@local';
      const token = result?.token;
      if (typeof token !== 'string' || !token || (!local && !token.startsWith('ext_'))
          || result.user?.username !== username) throw new Error('服务器会话身份不匹配。');
      const marker = 'ext_desktop_' + randomUUID();
      session = { origin, token, marker, logoutPath: AUTH + (local ? 'desktop/logout' : 'external/logout') };
      return { token: marker, user: result.user };
    },
    async logout() {
      const current = session;
      session = undefined;
      if (current) await fetchRemote(current.origin + current.logoutPath, {
        method: 'POST', headers: { authorization: 'Bearer ' + current.token }, credentials: 'omit',
        redirect: 'error', signal: AbortSignal.timeout(5000)
      });
    },
    async forward(request, url) {
      const current = session;
      const offered = request.headers.get('authorization');
      const path = url.pathname;
      if (!current || (offered !== 'Bearer ' + current.marker &&
          !(path === AUTH + 'options' || path === API + '/workspaces/catalog'))) return new Response(null, { status: 401 });
      if (!path.startsWith(API + '/') || (path.startsWith(AUTH) && !authRoutes(path)))
        return new Response(null, { status: 403 });
      if (path === AUTH + 'external/logout' && request.method === 'POST') session = undefined;
      const headers = new Headers();
      for (const [key, value] of request.headers) {
        if (['accept', 'content-type', 'last-event-id', 'range'].includes(key) ||
            key.startsWith('x-workspace-') || key === 'x-chatchat-workspace')
          headers.set(key, value);
      }
      if (offered === 'Bearer ' + current.marker) headers.set('authorization', 'Bearer ' + current.token);
      const target = path === AUTH + 'external/logout' ? current.logoutPath : path;
      const response = await fetchRemote(current.origin + target + url.search, {
        method: request.method, headers, body: request.body, duplex: 'half', redirect: 'error',
        credentials: 'omit', cache: 'no-store', signal: request.signal
      });
      if (response.status === 401 && session === current) {
        session = undefined;
        expire();
      }
      if (path === AUTH + 'external/logout') expire();
      const output = new Headers(response.headers);
      for (const key of ['set-cookie', 'content-length', 'content-encoding', 'transfer-encoding', 'location'])
        output.delete(key);
      output.set('cache-control', 'no-store');
      return new Response(response.body, { status: response.status, headers: output });
    }
  };
}
module.exports = { createTransport, serverOrigin, DESKTOP_HOST };
