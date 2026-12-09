const queryKey = "externalProvider";

export function requestedPortalProvider() {
  return typeof window === "undefined" ? null : new URL(window.location.href).searchParams.get(queryKey) || null;
}

export function clearPortalRequest() {
  const url = new URL(window.location.href);
  url.searchParams.delete(queryKey);
  window.history.replaceState(window.history.state, "", url);
}

export function requestedIframe() {
  return typeof window !== "undefined" && (requestedOpenPage() !== null
    || new URL(window.location.href).searchParams.get("embed") === "iframe");
}

export function requestedOpenPage() {
  return typeof window === "undefined" ? null : /^\/embed\/([a-z][a-z0-9-]{0,62})$/.exec(window.location.pathname)?.[1] || null;
}

export function iframeTransport(provider) {
  if (window.parent === window || !provider?.embed?.enabled || !provider.portalOrigin) return null;
  return { peer: window.parent, origin: provider.portalOrigin, code: provider.code };
}

export function sendPortalMessage(transport, type, nonce) {
  transport.peer.postMessage({ type, providerCode: transport.code, nonce }, transport.origin);
}

export function matchesPortalMessage(transport, event, type, nonce) {
  return event.source === transport.peer && event.origin === transport.origin && event.data?.type === type
    && event.data.providerCode === transport.code && event.data.nonce === nonce;
}

export function portalNonce() {
  return Array.from(window.crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, "0")).join("");
}

export function receivePortalToken(provider, signal, options = {}) {
  const transport = options.transport || { peer: window.opener, origin: provider?.portalOrigin, code: provider?.code };
  if (!transport.peer || !transport.origin) {
    return Promise.reject(new Error("请从对接系统门户打开此登录入口"));
  }
  const nonce = options.nonce || window.crypto.randomUUID?.() || portalNonce();
  return new Promise((resolve, reject) => {
    function cleanup() {
      window.clearTimeout(timeout);
      window.removeEventListener("message", onMessage);
      signal.removeEventListener("abort", abort);
    }

    function abort() {
      cleanup();
      reject(new DOMException("Portal login canceled", "AbortError"));
    }

    function onMessage(event) {
      const data = event.data;
      if (!matchesPortalMessage(transport, event, "lingdong:session-token", nonce)) return;
      if (typeof data.token !== "string" || !data.token || data.token.length > 4096) return;
      cleanup();
      resolve(data.token);
    }

    const timeout = window.setTimeout(() => {
      cleanup();
      reject(new Error("未收到对接系统的登录凭证，请从门户重新进入"));
    }, 15_000);
    window.addEventListener("message", onMessage);
    signal.addEventListener("abort", abort, { once: true });
    if (signal.aborted) {
      abort();
      return;
    }
    try {
      sendPortalMessage(transport, options.type || "lingdong:login-ready", nonce);
    } catch (error) {
      cleanup();
      reject(error);
    }
  });
}
