const { X509Certificate } = require('node:crypto');
const { connect } = require('node:tls');
const { isIP } = require('node:net');
const { Agent, fetch: request } = require('undici');
const { serverOrigin } = require('./transport.cjs');

// Public root fingerprints delivered with the Windows release, scoped to HTTPS origins.
const managedPins = new Map([
  ['https://192.168.195.221:18100', 'F984474EE7C217B51BDB31512D55CB1CCCCD9EBFECB135CFF1B913FD1F84C594']
]);
const fingerprint = text => String(text ?? '').trim().replaceAll(':', '').toUpperCase();
const CA_DOWNLOAD_PATH = '/api/v1/enterprise/auth/desktop/ca.pem';
const MAX_CA_BYTES = 16 * 1024;

function verifiedRoot(pem, pin) {
  const certificate = new X509Certificate(pem);
  if (certificate.ca && fingerprint(certificate.fingerprint256) === pin
      && certificate.checkIssued(certificate) && certificate.verify(certificate.publicKey)) {
    return certificate.toString();
  }
  throw Object.assign(new Error('服务证书与受信任的企业 CA 指纹不符，请联系管理员。'),
    { code: 'DESKTOP_CA_MISMATCH' });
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
          if (certificate.ca && fingerprint(certificate.fingerprint256) === pin
              && certificate.checkIssued(certificate) && certificate.verify(certificate.publicKey)) {
            resolve(certificate.toString());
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

function createServerTrust(storage, { pins = managedPins, read = downloadCa, fetch = request } = {}) {
  const agents = new Map();
  const pending = new Map();

  function prepare(origin, pin) {
    const lookup = read(origin, pin);
    pending.set(origin, lookup);
    return lookup.catch(error => {
      if (pending.get(origin) === lookup) pending.delete(origin);
      throw error;
    });
  }

  return {
    isManaged: origin => pins.has(origin),
    async enroll(origin, pin) {
      if (pins.has(origin)) throw new Error('此服务的企业证书由安装包管理，请联系管理员。');
      await prepare(origin, pin);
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
      const pin = pins.get(origin);
      let cached = storage.getCa(origin);
      if (pin && cached && fingerprint(new X509Certificate(cached).fingerprint256) !== pin) cached = undefined;
      const ca = await (pending.get(origin) ?? cached ?? (pin && prepare(origin, pin)));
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

module.exports = { readCa, createServerTrust };
