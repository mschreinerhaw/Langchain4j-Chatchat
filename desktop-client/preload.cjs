const { contextBridge, ipcRenderer } = require('electron');

if (process.isMainFrame && location.href === 'guodu://desk/login/index.html') {
  contextBridge.exposeInMainWorld('desktopLogin', {
    profiles: () => ipcRenderer.invoke('desktop:profiles'),
    options: address => ipcRenderer.invoke('desktop:options', address),
    challenge: (address, identity) => ipcRenderer.invoke('desktop:challenge', address, identity),
    login: (address, credentials, remember) => ipcRenderer.invoke('desktop:login', address, credentials, remember)
  });
}
