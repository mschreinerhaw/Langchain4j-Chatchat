const { app, BrowserWindow, Menu, dialog, ipcMain, protocol, screen, shell, session } = require('electron');
const { mkdirSync } = require('node:fs');
const { open, readFile } = require('node:fs/promises');
const { extname, isAbsolute, join, relative, resolve } = require('node:path');
const { getCACertificates, setDefaultCACertificates } = require('node:tls');
const { openStorage } = require('./storage.cjs');
const { createTransport, serverOrigin, DESKTOP_HOST } = require('./transport.cjs');
const { createServerTrust, MAX_CA_BYTES } = require('./server-trust.cjs');
const { copyright, homepage } = require('./package.json');

const ORIGIN = `guodu://${DESKTOP_HOST}`;
const LOGIN = ORIGIN + '/login/index.html';
const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.jpg': 'image/jpeg', '.webp': 'image/webp',
  '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf', '.ico': 'image/x-icon', '.wasm': 'application/wasm' };
protocol.registerSchemesAsPrivileged([{ scheme: 'guodu', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true } }]);

function local(url) {
  try {
    const value = new URL(url);
    return value.protocol === 'guodu:' && value.host === DESKTOP_HOST && !value.username && !value.password;
  } catch { return false; }
}

async function bundled(url) {
  const path = decodeURIComponent(url.pathname === '/' ? '/index.html' : url.pathname);
  const root = resolve(__dirname, path.startsWith('/login/') ? 'login' : 'workspace');
  const file = resolve(root, '.' + (root.endsWith('login') ? path.slice(6) : path));
  const child = relative(root, file);
  if (isAbsolute(child) || child.startsWith('..')) return new Response(null, { status: 404 });
  const headers = { 'content-type': TYPES[extname(file)] ?? 'application/octet-stream',
    'x-content-type-options': 'nosniff', 'referrer-policy': 'no-referrer' };
  if (path.startsWith('/login/')) headers['content-security-policy'] =
    "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; form-action 'none'; frame-ancestors 'none'";
  else headers['content-security-policy'] =
    "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; " +
    "connect-src 'self'; frame-src 'self' blob:; worker-src 'self' blob:; object-src 'none'; base-uri 'none'";
  try { return new Response(await readFile(file), { headers }); }
  catch { return new Response(null, { status: 404 }); }
}

app.whenReady().then(() => {
  setDefaultCACertificates([...getCACertificates('default'), ...getCACertificates('system')]);
  const directory = join(app.getPath('userData'), 'data');
  mkdirSync(directory, { recursive: true });
  const storage = openStorage(join(directory, 'client.db'));
  const desktop = session.fromPartition('desktop-workspace');
  let window;
  const signIn = () => { if (window && !window.isDestroyed()) void window.loadURL(LOGIN); };
  const clearSessionView = async () => {
    await desktop.clearStorageData({ storages: ['localstorage'] });
    lastDownload = undefined;
    signIn();
  };
  const trust = createServerTrust(storage);
  const transport = createTransport(trust.fetch, () => { void clearSessionView(); });
  desktop.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
  desktop.setPermissionCheckHandler(() => false);
  desktop.webRequest.onBeforeRequest((details, callback) => {
    const u = new URL(details.url);
    if (u.protocol === 'guodu:' && u.pathname.startsWith('/api/')) {
      const frame = details.frame;
      const navigation = details.resourceType === 'mainFrame' || details.resourceType === 'subFrame';
      return callback({ cancel: navigation || !frame || frame.parent !== null
        || !local(frame.url) || new URL(frame.url).pathname !== '/index.html' });
    }
    callback({ cancel: !local(details.url) && !['blob:', 'data:', 'about:'].includes(u.protocol) });
  });
  desktop.protocol.handle('guodu', async request => {
    if (!local(request.url)) return new Response(null, { status: 403 });
    try {
      const url = new URL(request.url);
      return url.pathname.startsWith('/api/') ? await transport.forward(request, url) : await bundled(url);
    } catch {
      return Response.json({ code: 503, message: '服务连接中断，请检查网络后重试。' }, { status: 503 });
    }
  });
  for (const [name, handler] of Object.entries({
    profiles: () => storage.profiles(),
    importCa: async (_event, address) => {
      const origin = serverOrigin(address);
      const selection = await dialog.showOpenDialog(window, {
        title: '导入企业根 CA 证书',
        properties: ['openFile'],
        filters: [{ name: '公开根 CA 证书', extensions: ['pem', 'cer', 'crt', 'der'] }]
      });
      if (selection.canceled || selection.filePaths.length !== 1) return false;
      const file = await open(selection.filePaths[0], 'r');
      try {
        const stat = await file.stat();
        if (!stat.isFile() || stat.size < 1 || stat.size > MAX_CA_BYTES) {
          throw new Error('请选择单张企业根 CA 公开证书。');
        }
        const bytes = Buffer.alloc(stat.size + 1);
        const { bytesRead } = await file.read(bytes);
        if (bytesRead !== stat.size) throw new Error('证书文件已变化，请重新选择。');
        trust.importCa(origin, bytes.subarray(0, bytesRead));
        return true;
      } finally {
        await file.close();
      }
    },
    options: async (_event, address, fingerprint) => {
      const origin = serverOrigin(address);
      if (fingerprint) await trust.enroll(origin, fingerprint);
      try { return await transport.options(origin); }
      catch (error) {
        if (error.code === 'DESKTOP_CERTIFICATE') return { certificateRequired: true };
        throw error;
      }
    },
    challenge: (_event, address, identity) => transport.challenge(address, identity),
    login: async (_event, address, credentials, remember) => {
      const origin = serverOrigin(address);
      const ca = trust.pendingCa(origin);
      const result = await transport.login(origin, credentials);
      try {
        await trust.saveAfterLogin(origin, ca);
        if (remember) storage.remember(origin, credentials.username, credentials.providerCode);
      } catch (error) {
        console.error('Could not save desktop connection settings', error.code);
      }
      return result;
    }
  })) ipcMain.handle('desktop:' + name, (event, ...args) => {
    if (!window || event.sender !== window.webContents || event.senderFrame !== event.sender.mainFrame
      || event.senderFrame.url !== LOGIN) throw new Error('桌面登录页面不可用。');
    return handler(event, ...args);
  });

  const saved = storage.bounds();
  const mode = saved && Number.isInteger(saved.width) && Number.isInteger(saved.height)
    && screen.getAllDisplays().some(display => {
      const area = display.workArea;
      return saved.x >= area.x && saved.x < area.x + area.width && saved.y >= area.y && saved.y < area.y + area.height;
    }) ? saved : { width: 1250, height: 850 };
  window = new BrowserWindow({ ...mode, minWidth: 900, minHeight: 620, backgroundColor: '#f4f7fb',
    title: '国都智策 · 业务工作空间', icon: join(__dirname, 'login', 'app.ico'),
    webPreferences: { session: desktop, preload: join(__dirname, 'preload.cjs'),
      contextIsolation: true, nodeIntegration: false, nodeIntegrationInSubFrames: false, sandbox: true } });
  window.webContents.on('will-navigate', (event, url) => { if (!local(url)) event.preventDefault(); });
  window.webContents.on('will-frame-navigate', event => {
    if (!local(event.url) && !['blob:', 'data:', 'about:'].includes(new URL(event.url).protocol)) event.preventDefault();
  });
  window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  window.webContents.on('did-finish-load', () => window.setTitle('国都智策 · 业务工作空间'));
  const downloads = new Set();
  desktop.on('will-download', (event, item, contents) => {
    if (contents !== window.webContents || !['blob:', 'guodu:'].includes(new URL(item.getURL()).protocol)) return event.preventDefault();
    downloads.add(item);
    item.setSaveDialogOptions({ title: '保存分析产物' });
    item.on('updated', () => {
      if (!window.isDestroyed())
        window.setProgressBar(item.getTotalBytes() > 0 ? item.getReceivedBytes() / item.getTotalBytes() : 2);
    });
    item.once('done', (_event, status) => {
      downloads.delete(item);
      if (!downloads.size && !window.isDestroyed()) window.setProgressBar(-1);
      if (status === 'completed') lastDownload = item.getSavePath();
    });
  });
  let lastDownload;
  Menu.setApplicationMenu(Menu.buildFromTemplate([
    { label: '客户端', submenu: [
      { label: '切换服务或退出登录', click: async () => {
        try { await transport.logout(); } finally {
          await clearSessionView();
        }
      } },
      { label: '打开最近下载所在目录', click: () => { if (lastDownload) shell.showItemInFolder(lastDownload); } },
      { label: '清除最近服务记录', click: () => { storage.clearProfiles(); trust.clear(); } },
      { role: 'quit', label: '退出客户端' }
    ] },
    { label: '编辑', submenu: [{ role: 'copy', label: '复制' }, { role: 'paste', label: '粘贴' }, { role: 'selectAll', label: '全选' }] },
    { label: '关于', click: async () => {
      const { response } = await dialog.showMessageBox(window, {
        type: 'info',
        title: '关于国都智策',
        message: `国都智策 ${app.getVersion()}`,
        detail: `${copyright}\nVisit ${homepage}`,
        buttons: ['关闭', '访问官网'],
        defaultId: 0,
        cancelId: 0,
      });
      if (response === 1) await shell.openExternal(homepage);
    } }
  ]));
  window.on('close', () => storage.saveBounds(window.getNormalBounds()));
  app.once('will-quit', () => storage.close());
  signIn();
});
app.on('window-all-closed', () => app.quit());
