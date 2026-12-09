// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { clearPortalRequest, iframeTransport, portalNonce, receivePortalToken, requestedPortalProvider } from "./portalLogin.js";

const provider = { code: "fixture", portalOrigin: "https://portal.fixture.test" };
let post;

beforeEach(() => {
  vi.stubGlobal("opener", window);
  post = vi.spyOn(window, "postMessage").mockImplementation(() => {});
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/index.html");
});

function callback(origin, data, source = window) {
  window.dispatchEvent(new MessageEvent("message", { origin, source, data }));
}

describe("portal session handoff", () => {
  it("accepts only a matching opener, configured HTTPS origin, source and challenge", async () => {
    const controller = new AbortController();
    const receive = receivePortalToken(provider, controller.signal);
    const [ready, origin] = post.mock.calls[0];
    expect(origin).toBe(provider.portalOrigin);
    expect(ready).toMatchObject({ type: "lingdong:login-ready", providerCode: provider.code });
    const payload = { ...ready, type: "lingdong:session-token", token: "token-from-trusted-portal" };
    callback("https://other.fixture.test", { ...payload, token: "wrong-origin" });
    callback(origin, { ...payload, nonce: "wrong-nonce" });
    callback(origin, { ...payload, providerCode: "wrong-source" });
    callback(origin, { ...payload, token: "wrong-window" }, null);
    callback(origin, payload);
    await expect(receive).resolves.toBe("token-from-trusted-portal");
  });

  it("clears the login source from the URL while preserving other application route parameters", () => {
    window.history.replaceState(null, "", "/index.html?externalProvider=fixture&example=one#/login");
    expect(requestedPortalProvider()).toBe("fixture");
    clearPortalRequest();
    expect(window.location.search).toBe("?example=one");
    expect(window.location.hash).toBe("#/login");
  });

  it("uses a random challenge on an HTTP origin without randomUUID", async () => {
    const crypto = window.crypto;
    vi.stubGlobal("crypto", { getRandomValues: crypto.getRandomValues.bind(crypto) });
    const source = { ...provider, portalOrigin: "http://192.0.2.75:18080" };
    const receive = receivePortalToken(source, new AbortController().signal);
    const [ready, origin] = post.mock.calls[0];
    expect(ready.nonce).toMatch(/^[a-f0-9]{32}$/);
    expect(origin).toBe(source.portalOrigin);
    callback(origin, { ...ready, type: "lingdong:session-token", token: "opaque-fixture-token" });
    await expect(receive).resolves.toBe("opaque-fixture-token");
  });

  it("stops accepting the token when canceled", async () => {
    const controller = new AbortController();
    const receive = receivePortalToken(provider, controller.signal);
    controller.abort();
    await expect(receive).rejects.toMatchObject({ name: "AbortError" });
  });

  it("requires an enabled iframe configuration and handshakes with the parent during renewal", async () => {
    const parent = document.createElement("iframe");
    document.body.append(parent);
    const peer = parent.contentWindow;
    vi.stubGlobal("parent", peer);
    expect(iframeTransport(provider)).toBeNull();
    const transport = iframeTransport({ ...provider, embed: { enabled: true } });
    const send = vi.spyOn(peer, "postMessage").mockImplementation(() => {});
    const nonce = portalNonce();
    const receive = receivePortalToken(provider, new AbortController().signal, {
      transport, nonce, type: "lingdong:refresh-required"
    });
    expect(nonce).toMatch(/^[a-f0-9]{32}$/);
    expect(send).toHaveBeenCalledWith({ type: "lingdong:refresh-required", providerCode: provider.code, nonce },
      provider.portalOrigin);
    const credential = { type: "lingdong:session-token", providerCode: provider.code, nonce };
    callback(provider.portalOrigin, { ...credential, token: "unrelated" });
    callback(provider.portalOrigin, { ...credential, token: "parent-token" }, peer);
    callback(provider.portalOrigin, { ...credential, token: "late-token" }, peer);
    await expect(receive).resolves.toBe("parent-token");
    parent.remove();
  });
});
