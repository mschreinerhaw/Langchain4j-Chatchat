const desktop = window.desktopLogin;
const field = id => document.getElementById(id);
const [server, username, provider, key, captcha, challenge, status] =
  ['server', 'username', 'provider', 'key', 'captcha', 'challenge', 'status'].map(field);

let profiles = [];
let verifiedOrigin = '';
let requestedChallenge;
const message = (text = '', ok = false) => {
  status.textContent = text;
  status.toggleAttribute('data-success', ok);
};
const invalidateChallenge = () => {
  requestedChallenge = undefined;
  challenge.hidden = true;
  challenge.removeAttribute('src');
  captcha.value = '';
};

function selectProfile() {
  const profile = profiles.find(item => item.origin === server.value.trim());
  username.value = profile?.username || '';
  verifiedOrigin = '';
  provider.replaceChildren(new Option('请先测试连接', ''));
  provider.disabled = true;
  key.value = '';
  field('fingerprint').value = '';
  invalidateChallenge();
}

async function run(button, operation) {
  button.disabled = true;
  message();
  try { await operation(); }
  catch (error) { message(String(error.message).replace(/^Error invoking remote method '[^']+': Error: /, '')); }
  finally { button.disabled = false; }
}

function identity() {
  return { providerCode: provider.value, username: username.value.trim() };
}

field('connect').onclick = event => run(event.currentTarget, async () => {
  const input = server.value.trim();
  const fingerprint = field('fingerprint').value.trim();
  if (fingerprint) await desktop.trust(input, fingerprint);
  const connection = await desktop.options(input);
  if (input !== server.value.trim()) return;
  verifiedOrigin = connection.origin;
  server.value = connection.origin;
  provider.replaceChildren(...connection.providers.map(item => new Option(item.name, item.code)));
  provider.disabled = connection.providers.length === 0;
  const known = profiles.find(item => item.origin === connection.origin);
  if (known && connection.providers.some(item => item.code === known.provider)) provider.value = known.provider;
  const status = !connection.enabled ? '服务已连接。此环境尚未启用桌面登录。'
    : provider.disabled ? '服务已连接。请联系管理员配置桌面认证来源。' : '已连接服务，请获取验证码。';
  message(status, true);
});
field('refresh').onclick = event => run(event.currentTarget, async () => {
  if (!verifiedOrigin || server.value.trim() !== verifiedOrigin || !username.value.trim() || !provider.value) {
    return message('请先测试连接并填写用户名。');
  }
  invalidateChallenge();
  const scope = identity();
  const origin = verifiedOrigin;
  const result = await desktop.challenge(origin, scope);
  if (origin !== verifiedOrigin || JSON.stringify(scope) !== JSON.stringify(identity())) return;
  requestedChallenge = result.id;
  challenge.src = 'data:image/png;base64,' + result.png;
  challenge.hidden = false;
  captcha.focus();
});
server.oninput = selectProfile;
provider.onchange = invalidateChallenge;
username.oninput = invalidateChallenge;
field('visibility').onclick = event => {
  const visible = key.type === 'password';
  key.type = visible ? 'text' : 'password';
  event.currentTarget.textContent = visible ? '隐藏' : '显示';
  event.currentTarget.setAttribute('aria-pressed', String(visible));
};
field('login').onsubmit = event => {
  event.preventDefault();
  void run(field('submit'), async () => {
    if (!verifiedOrigin || !requestedChallenge) return message('请先获取验证码。');
    const credentials = { ...identity(), challengeId: requestedChallenge, captcha: captcha.value, accessKey: key.value };
    const origin = verifiedOrigin;
    key.value = '';
    invalidateChallenge();
    const session = await desktop.login(origin, credentials, field('remember').checked);
    localStorage.setItem('chatchat.auth.session', JSON.stringify(session));
    location.href = '/index.html#/w/business/businessHome';
  });
};
localStorage.removeItem('chatchat.auth.session');
if (desktop) {
  profiles = await desktop.profiles();
  field('recent').replaceChildren(...profiles.map(item => new Option(item.origin, item.origin)));
  if (profiles.length) {
    server.value = profiles[0].origin;
    selectProfile();
  }
} else message('请使用国都智策桌面应用打开此页面。');
