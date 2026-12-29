const { contextBridge, ipcRenderer, webUtils } = require('electron');

contextBridge.exposeInMainWorld('pitlane', {
  setup: () => ipcRenderer.invoke('pitlane:setup'),
  refreshAddresses: () => ipcRenderer.invoke('pitlane:refresh-addresses'),
  cameraPermission: (allowed) => ipcRenderer.invoke('pitlane:camera-permission', allowed),
  openWifiSettings: () => ipcRenderer.invoke('pitlane:open-wifi-settings'),
  joinHotspot: (ssid, password) => ipcRenderer.invoke('pitlane:join-hotspot', ssid, password),
  discover: () => ipcRenderer.invoke('pitlane:discover'),
  pickFile: () => ipcRenderer.invoke('pitlane:pick-file'),
  dropFile: (file) => ipcRenderer.invoke('pitlane:drop-file', webUtils.getPathForFile(file)),
  pickFolder: () => ipcRenderer.invoke('pitlane:pick-folder'),
  send: (invitation) => ipcRenderer.invoke('pitlane:send', invitation),
  receive: (listen) => ipcRenderer.invoke('pitlane:receive', listen),
  cancel: () => ipcRenderer.invoke('pitlane:cancel'),
  copyInvite: () => ipcRenderer.invoke('pitlane:copy-invite'),
  onEvent: (callback) => {
    ipcRenderer.on('pitlane:event', (_event, update) => callback(update));
  },
});
