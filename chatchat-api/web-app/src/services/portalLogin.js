const queryKey = "externalProvider";

export function requestedPortalProvider() {
  return typeof window === "undefined" ? null : new URL(window.location.href).searchParams.get(queryKey) || null;
}

export function clearPortalRequest() {
  const url = new URL(window.location.href);
  url.searchParams.delete(queryKey);
  window.history.replaceState(window.history.state, "", url);
}

export function receivePortalToken(provider, signal) {
  const opener = window.opener;
  if (!opener || !provider?.portalOrigin) {
    return Promise.reject(new Error("请从对接系统门户打开此登录入口"));
  }
  const nonce = window.crypto.randomUUID();
  const origin = provider.portalOrigin;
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
      if (event.source !== opener || event.origin !== origin || data?.type !== "lingdong:session-token"
        || data.providerCode !== provider.code || data.nonce !== nonce) return;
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
      opener.postMessage({ type: "lingdong:login-ready", providerCode: provider.code, nonce }, origin);
    } catch (error) {
      cleanup();
      reject(error);
    }
  });
}
