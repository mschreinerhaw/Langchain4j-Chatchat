const { X509Certificate } = require('node:crypto');
const { connect } = require('node:tls');
const { isIP } = require('node:net');
const { Agent, fetch: request } = require('undici');
const { serverOrigin } = require('./transport.cjs');

const fingerprint = text => String(text ?? '').trim().replaceAll(':', '').toUpperCase();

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
        reject(new Error('服务器证书链与管理员提供的 CA 指纹不符。'));
      } catch (failure) { reject(failure); }
      finally { socket.destroy(); }
    });
  });
}

function serverFetch(storage) {
  const agents = new Map();
  return (url, options) => {
    const origin = new URL(url).origin;
    const ca = storage.getCa(origin);
    if (!ca) return request(url, options);
    let selected = agents.get(origin);
    if (selected?.ca !== ca) {
      if (selected) void selected.agent.close();
      selected = { ca, agent: new Agent({ connect: { ca } }) };
      agents.set(origin, selected);
    }
    return request(url, { ...options, dispatcher: selected.agent });
  };
}

module.exports = { readCa, serverFetch };
