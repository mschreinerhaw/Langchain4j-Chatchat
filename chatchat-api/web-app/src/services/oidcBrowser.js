import { apiRequest, storeAuthSession } from "./api";

const key = "chatchat.auth.oidc.pending";
const prefix = "#oidc?";
const loginBase = "/enterprise/auth/oidc";
const manageBase = "/enterprise/auth-management";
const testRoute = "#/w/permissions/systemAuth";

function base64url(bytes) {
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

export async function beginOidc(providerCode, revision = null) {
  const proof = base64url(crypto.getRandomValues(new Uint8Array(32)));
  const challenge = base64url(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(proof))));
  const testing = revision !== null;
  const path = testing
    ? manageBase + "/providers/" + encodeURIComponent(providerCode) + "/oidc/start"
    : loginBase + "/start";
  const response = await apiRequest(path, { method: "POST", body: JSON.stringify({ providerCode, revision, challenge }) });
  const destination = new URL(response.authorizationUrl);
  if (destination.protocol !== "https:" || destination.username || destination.password) {
    throw new Error("OIDC 授权地址无效");
  }
  sessionStorage.setItem(key, JSON.stringify({ providerCode, state: response.state, proof, testing }));
  window.location.assign(destination.href);
}

function receiveCallback() {
  if (typeof window === "undefined" || !window.location.hash.startsWith(prefix)) return null;
  const query = new URLSearchParams(window.location.hash.slice(prefix.length));
  let pending = null;
  try {
    pending = JSON.parse(sessionStorage.getItem(key) || "null");
    sessionStorage.removeItem(key);
  } catch {
    pending = null;
  } finally {
    window.history.replaceState(null, "", window.location.pathname + (pending?.testing ? testRoute : ""));
  }
  if (!pending || pending.state !== query.get("state") || pending.providerCode !== query.get("providerCode")) {
    return { testing: !!pending?.testing, error: "OIDC 登录状态无效或已过期" };
  }
  return {
    testing: pending.testing,
    payload: {
      providerCode: pending.providerCode,
      state: pending.state,
      proof: pending.proof,
      code: query.get("code"),
      issuer: query.get("iss"),
      denied: query.get("denied") === "true"
    }
  };
}

let callback = receiveCallback();

export function takeOidcCallback(testing) {
  if (!callback || callback.testing !== testing) return null;
  const pending = callback;
  callback = null;
  return pending;
}

export async function finishOidc(pending) {
  if (pending.error) throw new Error(pending.error);
  const path = pending.testing ? manageBase + "/oidc/finish" : loginBase + "/finish";
  const result = await apiRequest(path, { method: "POST", body: JSON.stringify(pending.payload) });
  if (!pending.testing && result?.token) storeAuthSession(result);
  return result;
}
