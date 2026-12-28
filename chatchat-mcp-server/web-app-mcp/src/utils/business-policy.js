const login = {
  username: 'input[name="username"]',
  password: 'input[type="password"]',
  submit: 'button[type="submit"]'
};

const imageLogin = {
  ...login, code: 'input[placeholder="验证码"]', image: 'button img',
  static: ['/assets/'], timedRead: ['/api/auth/captcha/get'],
  loginPost: '/api/auth/login', read: []
};
const checkedLogin = { ...imageLogin, captchaCheck: '/api/auth/captcha/check' };

function imagePreset(label, policy, hint) {
  return { label, value: JSON.stringify(policy, null, 2), hint, fillMissing: true,
    defaults: { loginMode: 'PASSWORD', captchaType: 'IMAGE' } };
}

export function preparePolicyPreset(current, preset) {
  if (!preset.fillMissing || !current.trim()) return { value: preset.value };
  let existing;
  try { existing = JSON.parse(current); } catch { return { error: '请先修正 JSON 格式或清空策略，再应用模板。' }; }
  if (!existing || typeof existing !== 'object' || Array.isArray(existing) || existing.graphql) {
    return { error: '图片验证码模板适用于普通 POST 登录。请核对现有策略，或清空后重新填写。' };
  }
  const example = JSON.parse(preset.value);
  const added = Object.keys(example).filter(key => !Object.hasOwn(existing, key));
  const value = added.length ? JSON.stringify({ ...example, ...existing }, null, 2) : current;
  return { value, added };
}

export const businessPolicy = {
  preparePreset: preparePolicyPreset,
  placeholder: '可先选下方快速模板，再按实际系统修改。填写 {} 仅允许打开入口页。',
  help: '仅放行同源且已审核的请求。不要填写账号、密码、Cookie 或令牌。修改策略后，账号密码登录需重新填写凭据。',
  guide: [
    ['从哪里获取', '请系统维护人员确认登录页元素和只读接口。可在浏览器 F12 的“元素”中查看输入框属性，在“网络”中核对请求方法和路径。不要复制整个请求。'],
    ['username / password / submit', '分别填账号框、密码框和登录按钮的 CSS 选择器，例如 #loginName。无需登录时省略这三项。'],
    ['code / image', '有验证码时，code 填验证码输入框选择器。图片验证码另填 image，指向验证码图片。'],
    ['static', '静态资源目录数组，例如 ["/assets/"]。目录以 / 开头和结尾，只允许脚本、样式、图片、字体和 Worker 等资源。'],
    ['read', '只读 GET 查询和导出路径数组，例如 ["/api/report?year=2025"]。包含查询参数，逐字匹配。不要填域名、通配符或会修改数据的地址。'],
    ['loginPost', '普通登录时填写专用 POST 接口路径，例如 /api/login。仅登录期间放行。不要填共享的 GraphQL 接口。'],
    ['loginSteps / readPost', '路径数组。前者仅用于登录阶段的辅助接口，后者仅用于已确认所有参数均只读的独立 POST 查询接口。禁止填入共享接口或可写路径。'],
    ['timedRead', '只读 GET 路径数组，限一个数字时间戳参数或 _t 随机数，例如图片验证码。'],
    ['allowXlsxExport', '设为 true 允许当前系统把已下载的无宏、纯数据 XLSX 文件交付给任务所有者。默认关闭，不增加任何接口权限。'],
    ['captchaCheck', '需要单独校验图片验证码时填写专用 GET 接口路径。仅登录期间匹配当前填写的 captcha 参数。'],
    ['graphql / query', 'graphql 填接口路径。query 设为 true 会允许该接口的所有单次查询，请先确认查询无写入副作用。'],
    ['loginHash', '仅 GraphQL 登录 mutation 需要。请维护人员提供登录请求中 query 字符串原文的 SHA-256 小写十六进制摘要，不含 variables。']
  ],
  textPresets: [
    ...[
      ['无需登录 · GET 查询', { static: ['/assets/'], read: ['/api/reports', '/api/reports/export'] }],
      ['账号密码 · GET 查询', { ...login, loginPost: '/api/login', static: ['/assets/'], read: ['/api/reports'] }],
      ['账号密码 · GraphQL', { ...login, static: ['/assets/'], graphql: '/graphql', query: false, loginHash: '请替换为登录操作摘要' }]
    ].map(([label, value]) => ({ label, value: JSON.stringify(value, null, 2) })),
    imagePreset('图片验证码', imageLogin, '验证码随账号密码提交，图片通过带时间戳的 GET 请求获取。'),
    imagePreset('验证码独立校验', checkedLogin, '先通过 captchaCheck 校验图片验证码，再提交登录。'),
    imagePreset('验证码多步登录', { ...checkedLogin, loginSteps: ['/api/auth/logout'] },
      '验证码独立校验后，还需清理旧会话等辅助步骤。loginSteps 只填写已审核的登录阶段 POST 路径。')
  ],
  validateText(text) {
    if (!text?.trim()) return '';
    let p;
    try { p = JSON.parse(text); }
    catch { return 'JSON 格式有误，请检查双引号、逗号和括号。可用下方模板重新填写。'; }
    if (!p || Array.isArray(p) || typeof p !== 'object') return '请填写用 { } 包裹的 JSON 对象。';
    for (const [key, value] of Object.entries(p)) {
      if (['read', 'static','timedRead','loginSteps','readPost'].includes(key)) {
        if (Array.isArray(value) && ['timedRead','loginSteps','readPost'].includes(key)
          && value.some(v => typeof v !== 'string' || v.includes('?') || v === p.graphql)) return key + ' 仅限不含参数的专用接口。';
        if (!Array.isArray(value) || value.some(v => typeof v !== 'string' || !/^\/(?!\/)/.test(v)
          || /[*#]/.test(v) || (key === 'static' && (v.length < 2 || !v.endsWith('/') || v.includes('?'))))) {
          return key === 'static' ? 'static 请填写目录数组，例如 ["/assets/"]。' : 'read 请填写同源路径数组，例如 ["/api/reports"]。';
        }
      } else if (['loginPost', 'graphql','captchaCheck'].includes(key)) {
        if (typeof value !== 'string' || !/^\/(?!\/)[^?#*]*$/.test(value)) return key + ' 请填以 / 开头的接口路径，不含域名和参数。';
      } else if (key === 'allowXlsxExport') {
        if (typeof value !== 'boolean') return 'allowXlsxExport 只能填 true 或 false。';
      } else if (key === 'query') {
        if (typeof value !== 'boolean') return 'query 只能填 true 或 false，不加引号。';
      } else if (key === 'loginHash') {
        if (typeof value !== 'string' || !/^[a-f0-9]{64}$/.test(value)) return '请将 loginHash 替换为 64 位小写十六进制摘要。无需 GraphQL 登录时删除此项。';
      } else if (['username', 'password', 'submit', 'code', 'image'].includes(key)) {
        if (typeof value !== 'string' || !value.trim()) return key + ' 请填页面元素选择器。';
      } else return '存在不支持的字段，请对照填写说明检查字段名。';
    }
    if (p.graphql && p.graphql === p.loginPost) return '请勿把 GraphQL 地址用作 loginPost，请用 loginHash 限定登录操作。';
    if (!p.graphql && (p.query || p.loginHash)) return '请补充 graphql 接口路径。';
    return '';
  }
};
