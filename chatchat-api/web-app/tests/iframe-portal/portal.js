const params = new URLSearchParams(location.search);
const platform = new URL(params.get("platform") || "https://localhost:18443");
const providerCode = params.get("provider") || "iframe-fixture";
const frame = document.querySelector("#ai");
const status = document.querySelector("#status");
let portalToken;
let activeNonce;
let pendingNonce;
let logoutWaiter;
let generation = 0;

async function revoke() {
  const previous = portalToken;
  portalToken = undefined;
  ++generation;
  if (previous) {
    await fetch("/fixture/logout", { method: "POST", headers: { Authorization: "Bearer " + previous } });
  }
}

window.addEventListener("message", (event) => {
  const data = event.data;
  if (event.origin !== platform.origin || event.source !== frame.contentWindow || data?.providerCode !== providerCode
      || typeof data.nonce !== "string" || !/^[a-f0-9]{32}$/.test(data.nonce)) return;
  if (data.type === "lingdong:login-ready" || data.type === "lingdong:refresh-required") {
    pendingNonce = data.nonce;
    if (portalToken) frame.contentWindow.postMessage({
      type: "lingdong:session-token", providerCode, nonce: data.nonce, token: portalToken
    }, platform.origin);
  }
  if (data.type === "lingdong:login-success" && data.nonce === pendingNonce) activeNonce = data.nonce;
  if (data.type === "lingdong:logout-success" && data.nonce === activeNonce) {
    activeNonce = undefined;
    logoutWaiter?.();
    status.value = data.type;
  }
  if (data.nonce === pendingNonce || data.nonce === activeNonce) status.value = data.type;
});

async function logoutFrame() {
  if (!activeNonce) return true;
  const nonce = activeNonce;
  return new Promise(resolve => {
    const timer = setTimeout(() => {
      logoutWaiter = undefined;
      status.value = "未收到退出结果";
      resolve(false);
    }, 5000);
    logoutWaiter = () => {
      clearTimeout(timer);
      logoutWaiter = undefined;
      resolve(true);
    };
    frame.contentWindow.postMessage({ type: "lingdong:logout", providerCode, nonce }, platform.origin);
  });
}

document.querySelector("#enter").onclick = async () => {
  await revoke();
  if (!await logoutFrame()) return;
  const attempt = generation;
  const response = await fetch("/fixture/login", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ identity: document.querySelector("#identity").value, aiAccess: document.querySelector("#admission").checked })
  });
  if (!response.ok) {
    status.value = "第三方测试登录失败";
    return;
  }
  const { token } = await response.json();
  if (generation !== attempt) {
    await fetch("/fixture/logout", { method: "POST", headers: { Authorization: "Bearer " + token } });
    return;
  }
  portalToken = token;
  activeNonce = undefined;
  pendingNonce = undefined;
  const target = new URL("/index.html", platform);
  target.searchParams.set("externalProvider", providerCode);
  target.searchParams.set("embed", "iframe");
  frame.hidden = false;
  frame.src = target.href;
};

document.querySelector("#expire").onclick = revoke;
document.querySelector("#logout").onclick = async () => {
  await revoke();
  await logoutFrame();
};
