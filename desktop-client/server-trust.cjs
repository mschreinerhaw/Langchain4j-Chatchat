const { X509Certificate } = require('node:crypto');
const { connect } = require('node:tls');
const { isIP } = require('node:net');
const { Agent, fetch: request } = require('undici');
const { serverOrigin } = require('./transport.cjs');

const fingerprint = text => String(text ?? '').trim().replaceAll(':', '').toUpperCase();
const CA_DOWNLOAD_PATH = '/api/v1/enterprise/auth/desktop/ca.pem';
const MAX_CA_BYTES = 16 * 1024;

function verifiedRoot(bytes, pin) {
  const input = Buffer.from(bytes);
  const text = input.toString('utf8').trim();
  let certificate;
  try {
    if (!input.length || input.length > MAX_CA_BYTES) throw new Error();
    if (text.startsWith('-----')) {
      if (!/^-----BEGIN CERTIFICATE-----\s+[A-Za-z0-9+/=\s]+-----END CERTIFICATE-----$/.test(text)) {
        throw new Error();
      }
      certificate = new X509Certificate(text);
    } else {
      certificate = new X509Certificate(input);
      if (!certificate.raw.equals(input)) throw new Error();
    }
    const now = Date.now();
    if (!certificate.ca || !certificate.checkIssued(certificate) || !certificate.verify(certificate.publicKey)
        || !(Date.parse(certificate.validFrom) <= now && now <= Date.parse(certificate.validTo))) {
      throw new Error();
    }
  } catch {
    throw Object.assign(new Error('请选择管理员提供的单张有效企业根 CA 公开证书。'),
      { code: 'DESKTOP_INVALID_CA' });
  }
  if (pin && fingerprint(certificate.fingerprint256) !== pin) {
    throw Object.assign(new Error('下载的证书与管理员提供的 CA 指纹不符。'), { code: 'DESKTOP_CA_MISMATCH' });
  }
  return certificate.toString();
}

async function downloadCa(address, expected) {
  const pin = fingerprint(expected);
  if (!/^[A-F0-9]{64}$/.test(pin)) throw new Error('请输入管理员提供的 CA SHA-256 指纹。');
  const origin = serverOrigin(address);
  // Only this public download uses an unverified connection; the bytes must match the independent pin.
  const dispatcher = new Agent({ connect: { rejectUnauthorized: false } });
  try {
    const response = await request(origin + CA_DOWNLOAD_PATH, {
      dispatcher, redirect: 'error', credentials: 'omit', cache: 'no-store', signal: AbortSignal.timeout(7000)
    });
    if (response.status === 404 || response.status === 401) return readCa(origin, pin);
    if (!response.ok) throw new Error('企业 CA 下载失败，请联系管理员。');
    const chunks = [];
    let length = 0;
    for await (const chunk of response.body) {
      length += chunk.length;
      if (length > MAX_CA_BYTES) throw new Error('企业 CA 文件超出大小限制。');
      chunks.push(chunk);
    }
    return verifiedRoot(Buffer.concat(chunks, length), pin);
  } finally {
    await dispatcher.destroy();
  }
}

async function readCa(origin, expected, dial = connect) {
  const pin = fingerprint(expected);
  if (!/^[A-F0-9]{64}$/.test(pin)) throw new Error('请输入管理员提供的 CA SHA-256 指纹。');
  const url = new URL(serverOrigin(origin));
  const host = url.hostname.replace(/^\[|\]$/g, '');
  // This handshake only inspects public certificates. Application requests use normal TLS validation.
  return new Promise((resolve, reject) => {
    const socket = dial({ host, port: Number(url.port || 443), ...(isIP(host) ? {} : { servername: host }),
      rejectUnauthorized: false, timeout: 7000 });
    socket.once('timeout', () => socket.destroy(new Error('读取服务器证书超时。')));
    socket.once('error', reject);
    socket.once('secureConnect', () => {
      try {
        for (let peer = socket.getPeerCertificate(true), depth = 0; peer?.raw && depth < 10; depth++) {
          const certificate = new X509Certificate(peer.raw);
          if (fingerprint(certificate.fingerprint256) === pin) {
            resolve(verifiedRoot(peer.raw, pin));
            return;
          }
          peer = peer.issuerCertificate === peer ? null : peer.issuerCertificate;
        }
        reject(Object.assign(new Error('服务器证书链与受信任的企业 CA 指纹不符，请联系管理员。'),
          { code: 'DESKTOP_CA_MISMATCH' }));
      } catch (failure) { reject(failure); }
      finally { socket.destroy(); }
    });
  });
}

function createServerTrust(storage, { read = downloadCa, fetch = request } = {}) {
  const agents = new Map();
  const pending = new Map();

  function stage(origin, lookup) {
    pending.set(origin, lookup);
    return lookup.catch(error => {
      if (pending.get(origin) === lookup) pending.delete(origin);
      throw error;
    });
  }

  return {
    async enroll(origin, pin) {
      const address = serverOrigin(origin);
      await stage(address, read(address, pin));
    },
    importCa(origin, bytes) {
      const address = serverOrigin(origin);
      const certificate = verifiedRoot(bytes);
      pending.set(address, Promise.resolve(certificate));
    },
    pendingCa: origin => pending.get(origin),
    async saveAfterLogin(origin, lookup) {
      if (!lookup || pending.get(origin) !== lookup) return;
      const ca = await lookup;
      if (pending.get(origin) !== lookup) return;
      storage.setCa(origin, ca);
      pending.delete(origin);
    },
    clear() {
      pending.clear();
      for (const { agent } of agents.values()) void agent.close();
      agents.clear();
    },
    async fetch(url, options) {
      const origin = new URL(url).origin;
      const ca = await (pending.get(origin) ?? storage.getCa(origin));
      if (!ca) return fetch(url, options);
      let selected = agents.get(origin);
      if (selected?.ca !== ca) {
        if (selected) void selected.agent.close();
        selected = { ca, agent: new Agent({ connect: { ca } }) };
        agents.set(origin, selected);
      }
      return fetch(url, { ...options, dispatcher: selected.agent });
    }
  };
}

module.exports = { readCa, createServerTrust, MAX_CA_BYTES };
