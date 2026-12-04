// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const { request, saveSession } = vi.hoisted(() => ({ request: vi.fn(), saveSession: vi.fn() }));
vi.mock("./api", () => ({ apiRequest: request, storeAuthSession: saveSession }));

const key = "chatchat.auth.oidc.pending";
const session = { token: "ext_local", user: { id: "local-id" } };

beforeEach(() => {
  vi.resetModules();
  request.mockReset().mockResolvedValue(session);
  saveSession.mockReset();
  sessionStorage.clear();
});

afterEach(() => window.history.replaceState(null, "", "/index.html"));

function callback({ state = "expected", testing = false, error = false } = {}) {
  sessionStorage.setItem(key, JSON.stringify({ providerCode: "provider", state: "expected", proof: "browser-proof", testing }));
  window.history.replaceState(null, "", "/index.html#oidc?providerCode=provider&state=" + state
    + (error ? "&denied=true" : "&code=fixture-code&iss=https%3A%2F%2Fidp.example.test"));
}

describe("OIDC browser handoff", () => {
  it("clears the authorization code from the URL and stores only the local session", async () => {
    callback();
    const browser = await import("./oidcBrowser");
    expect(window.location.hash).toBe("");
    expect(sessionStorage.getItem(key)).toBeNull();
    await expect(browser.finishOidc(browser.takeOidcCallback(false))).resolves.toEqual(session);
    expect(request).toHaveBeenCalledWith("/enterprise/auth/oidc/finish", {
      method: "POST",
      body: JSON.stringify({ providerCode: "provider", state: "expected", proof: "browser-proof",
        code: "fixture-code", issuer: "https://idp.example.test", denied: false })
    });
    expect(saveSession).toHaveBeenCalledWith(session);
    expect(browser.takeOidcCallback(false)).toBeNull();
  });

  it("applies the published landing page from the signed-out route", async () => {
    window.history.replaceState(null, "", "/index.html#/login");
    const { default: login } = await import("../js/views/LoginView");
    const emit = vi.fn();
    login.methods.completeLogin.call({ policy: { landingPath: "/#/w/permissions/systemAuth" }, $emit: emit }, session);
    expect(window.location.hash).toBe("#/w/permissions/systemAuth");
    expect(emit).toHaveBeenCalledWith("login-success", session);
  });

  it("rejects mismatched state before sending any credential", async () => {
    callback({ state: "unexpected" });
    const browser = await import("./oidcBrowser");
    await expect(browser.finishOidc(browser.takeOidcCallback(false))).rejects.toThrow();
    expect(request).not.toHaveBeenCalled();
    expect(saveSession).not.toHaveBeenCalled();
  });

  it("returns draft tests to the management page and leaves its bearer session intact", async () => {
    callback({ testing: true, error: true });
    const browser = await import("./oidcBrowser");
    expect(window.location.hash).toBe("#/w/permissions/systemAuth");
    expect(browser.takeOidcCallback(false)).toBeNull();
    const pending = browser.takeOidcCallback(true);
    expect(pending.payload.denied).toBe(true);
    await browser.finishOidc(pending);
    expect(request.mock.calls[0][0]).toBe("/enterprise/auth-management/oidc/finish");
    expect(saveSession).not.toHaveBeenCalled();
  });
});
