const desktop = window.desktopLogin;
const field = id => document.getElementById(id);
const [server, username, provider, key, captcha, challenge, status] =
  ['server', 'username', 'provider', 'key', 'captcha', 'challenge', 'status'].map(field);

let profiles = [];
let verifiedOrigin = '';
let requestedChallenge;
let sourceOptions = [];
const connectionStatus = field('connection-status');
const certificateSettings = field('certificate-settings');
const caDownloadUrl = field('ca-download-url');
const connectButton = field('connect');
const message = (text = '') => { status.textContent = text; };
const connectionMessage = (state, text) => {
  connectionStatus.textContent = text;
  connectionStatus.dataset.state = state;
};
const invalidateChallenge = () => {
  requestedChallenge = undefined;
  challenge.hidden = true;
  challenge.removeAttribute('src');
  captcha.value = '';
  field('refresh').textContent = '获取验证码';
};

function updateCaDownloadUrl() {
  caDownloadUrl.value = '';
  try {
    const address = new URL(server.value.trim());
    if (address.protocol === 'https:' && !address.username && !address.password
        && address.pathname === '/' && !address.search && !address.hash) {
      caDownloadUrl.value = address.origin + '/api/v1/enterprise/auth/desktop/ca.pem';
    }
  } catch {
    // The user may still be entering the address.
  }
}

function selectProfile() {
  const profile = profiles.find(item => item.origin === server.value.trim());
  username.value = profile?.username || '';
  verifiedOrigin = '';
  provider.replaceChildren(new Option('连接后自动加载', ''));
  provider.disabled = true;
  sourceOptions = [];
  updateCredentialField();
  field('fingerprint').value = '';
  updateCaDownloadUrl();
  invalidateChallenge();
  connectionMessage('idle', '未连接');
  message();
}

async function run(button, operation, onError = message) {
  button.disabled = true;
  button.setAttribute('aria-busy', 'true');
  try { await operation(); }
  catch (error) { onError(String(error.message).replace(/^Error invoking remote method '[^']+': Error: /, '')); }
  finally {
    button.disabled = false;
    button.removeAttribute('aria-busy');
  }
}

function identity() {
  return { providerCode: provider.value, username: username.value.trim() };
}

function updateCredentialField() {
  const source = sourceOptions.find(item => item.code === provider.value);
  const label = source?.credentialType === 'password' ? '密码' : source ? 'AccessKey' : '登录凭据';
  field('credential-label').textContent = label;
  key.placeholder = '输入' + label;
  key.autocomplete = source?.credentialType === 'password' ? 'current-password' : 'off';
  key.value = '';
}

async function connectService() {
  if (connectButton.disabled) return;
  const input = server.value.trim();
  if (!server.reportValidity()) return;
  const fingerprint = field('fingerprint').value.trim();
  verifiedOrigin = '';
  provider.replaceChildren(new Option('连接后自动加载', ''));
  provider.disabled = true;
  invalidateChallenge();
  message();
  connectionMessage('loading', '正在测试连接…');
  await run(connectButton, async () => {
    const connection = await desktop.options(input, fingerprint);
    if (input !== server.value.trim()) return;
    if (connection.certificateRequired) {
      certificateSettings.open = true;
      connectionMessage('error', '无法验证服务证书，请导入管理员提供的 CA 证书，或使用管理员提供的指纹。');
      return;
    }
    certificateSettings.open = false;
    field('fingerprint').value = '';
    server.value = connection.origin;
    updateCaDownloadUrl();
    if (!connection.enabled || !connection.providers.length) {
      provider.replaceChildren(new Option('认证来源不可用', ''));
      connectionMessage('limited', connection.enabled
        ? '服务已连接，请联系管理员配置桌面认证来源。'
        : '服务已连接，此环境尚未启用桌面登录。');
      return;
    }
    verifiedOrigin = connection.origin;
    sourceOptions = connection.providers;
    provider.replaceChildren(...connection.providers.map(item => new Option(item.name, item.code)));
    provider.disabled = false;
    const known = profiles.find(item => item.origin === connection.origin);
    if (known && connection.providers.some(item => item.code === known.provider)) provider.value = known.provider;
    const value = key.value;
    updateCredentialField();
    key.value = value;
    connectionMessage('ready', '已连接服务');
  }, error => {
    if (input === server.value.trim()) connectionMessage('error', error);
  });
}
connectButton.onclick = () => { void connectService(); };
caDownloadUrl.onfocus = () => caDownloadUrl.select();
field('import-ca').onclick = event => run(event.currentTarget, async () => {
  const address = server.value.trim();
  if (!server.reportValidity()) return;
  if (!await desktop.importCa(address) || address !== server.value.trim()) return;
  field('fingerprint').value = '';
  await connectService();
});
field('refresh').onclick = event => run(event.currentTarget, async () => {
  message();
  if (!verifiedOrigin || server.value.trim() !== verifiedOrigin) await connectService();
  if (!verifiedOrigin) return;
  if (!username.value.trim()) return message('请填写用户名。');
  invalidateChallenge();
  const scope = identity();
  const origin = verifiedOrigin;
  const result = await desktop.challenge(origin, scope);
  if (origin !== verifiedOrigin || JSON.stringify(scope) !== JSON.stringify(identity())) return;
  requestedChallenge = result.id;
  challenge.src = 'data:image/png;base64,' + result.png;
  challenge.hidden = false;
  field('refresh').textContent = '换一张';
  captcha.focus();
});
server.oninput = selectProfile;
provider.onchange = () => {
  updateCredentialField();
  invalidateChallenge();
};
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
    message();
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
  if (profiles.length && !server.value) {
    server.value = profiles[0].origin;
    selectProfile();
    void connectService();
  }
} else message('请使用国都智策桌面应用打开此页面。');
