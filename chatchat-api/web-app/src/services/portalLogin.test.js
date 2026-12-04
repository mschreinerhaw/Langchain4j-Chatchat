// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { clearPortalRequest, receivePortalToken, requestedPortalProvider } from "./portalLogin.js";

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

  it("stops accepting the token when canceled", async () => {
    const controller = new AbortController();
    const receive = receivePortalToken(provider, controller.signal);
    controller.abort();
    await expect(receive).rejects.toMatchObject({ name: "AbortError" });
  });
});
