/*
 * bridge.js — 安卓端 window.wsl 实现
 * 与 PC 版 preload.js 暴露的 API 保持 1:1，渲染层 renderer.js 无需改动。
 * 所有调用统一走 WslBridge.invoke(id, channel, argsJson)，
 * 原生侧处理完成后回调 window.__wslResolve(id, ok, payload)。
 */
(function () {
  const pending = new Map();
  const listeners = {};
  let seq = 0;

  const native = window.WslBridge || null;

  function call(channel, args) {
    if (!native) return Promise.reject(new Error('bridge unavailable'));
    return new Promise(function (resolve, reject) {
      const id = 'r' + (++seq);
      pending.set(id, { resolve: resolve, reject: reject });
      try {
        native.invoke(id, channel, JSON.stringify(args || []));
      } catch (e) {
        pending.delete(id);
        reject(e);
      }
      // 兜底：60 分钟未返回则超时（整合包首次补全原版/资源可能很久）
      setTimeout(function () {
        if (pending.has(id)) { pending.delete(id); reject(new Error('bridge timeout: ' + channel)); }
      }, 3600000);
    });
  }

  function on(channel) {
    return function (cb) {
      if (typeof cb !== 'function') return;
      (listeners[channel] = listeners[channel] || []).push(cb);
    };
  }

  window.__wslResolve = function (id, ok, payload) {
    const p = pending.get(id);
    if (!p) return;
    pending.delete(id);
    if (ok) p.resolve(payload);
    else p.reject(new Error(payload || 'native error'));
  };

  window.__wslEmit = function (channel, payload) {
    const arr = listeners[channel];
    if (!arr) return;
    for (let i = 0; i < arr.length; i++) {
      try { arr[i](payload); } catch (e) { console.error('[wsl] listener error', channel, e); }
    }
  };

  window.wsl = {
    // window
    minimize: () => call('win:minimize'),
    maximize: () => call('win:maximize'),
    close: () => call('win:close'),

    // 应用更新（安卓）：直接下载 APK 并拉起系统安装器
    checkUpdate: () => call('app:checkUpdate'),
    installUpdate: (o) => call('app:installUpdate', [o]),

    // auth
    loginMicrosoft: (refreshToken) => refreshToken ? call('auth:microsoftRefresh', [refreshToken]) : call('auth:microsoft'),
    logoutMicrosoft: () => call('auth:logout'),

    // java
    browseJava: () => call('java:browse'),
    detectJava: (v) => call('java:detect', [v]),
    detectBestJava: (v) => call('java:detectBest', [v]),
    detectAllJava: () => call('java:detectAll'),
    downloadJava: (opts) => call('mc:downloadJava', [opts]),
    onJavaDlProgress: on('mc:javaDlProgress'),

    // versions
    getVersions: (mirror) => call('mc:fetchVersions', [mirror]),
    getLocalVersions: () => call('mc:getLocalVersions'),
    getVersionMeta: (id) => call('mc:getVersionMeta', [id]),
    installVersion: (id) => call('mc:installVersion', [id]),
    onInstallProgress: on('mc:installProgress'),

    // launch
    launchGame: (config) => call('mc:launch', [config]),

    // mirror
    getMirrors: () => call('mc:getMirrors'),
    getCurrentMirror: () => call('mc:getCurrentMirror'),
    setMirror: (v) => call('mc:setMirror', [v]),
    onMirrorProbed: on('mc:mirrorProbed'),
    speedTest: () => call('mc:speedTest'),

    // loaders / resources
    getLoaders: (id) => call('mc:getLoaders', [id]),
    installLoader: (o) => call('mc:installLoader', [o]),
    searchResources: (o) => call('mc:searchResources', [o]),
    getResourceDetail: (id) => call('mc:getResourceDetail', [id]),
    getResourceVersions: (p, v) => call('mc:getResourceVersions', [p, v]),
    translateText: (t, l) => call('mc:translateText', [t, l]),
    cfSearch: (o) => call('mc:cfSearch', [o]),
    cfDetail: (id) => call('mc:cfDetail', [id]),
    cfVersions: (p, v) => call('mc:cfVersions', [p, v]),

    // downloads
    queueDownload: (items) => call('mc:queueDownload', [items]),
    cancelQueue: (id) => call('mc:cancelQueue', [id]),
    importModpack: (p, o) => call('mc:importModpack', [p, o]),
    parseModpack: (p) => call('mc:parseModpack', [p]),
    onImportProgress: on('mc:importProgress'),
    onQueueProgress: on('mc:queueProgress'),
    onDownloadProgress: on('mc:downloadProgress'),
    getDownloadCenter: () => call('mc:downloadCenter'),
    setDownloadThreads: (n) => call('mc:setDownloadThreads', [n]),
    cancelDownload: (id) => call('mc:cancelDownload', [id]),
    retryDownload: (id) => call('mc:retryDownload', [id]),
    clearFinishedDownloads: () => call('mc:clearFinishedDownloads'),
    onDownloadCenter: on('mc:downloadCenter'),

    // fs
    minecraftDir: () => call('mc:minecraftDir'),
    fileExists: (p) => call('mc:fileExists', [p]),
    readFile: (p) => call('mc:readFile', [p]),
    ensureDir: (p) => call('mc:ensureDir', [p]),
    readDir: (p) => call('mc:readDir', [p]),
    downloadFile: (u, d) => call('mc:downloadFile', [u, d]),
    openDir: (p) => call('mc:openDir', [p]),
    openUrl: (u) => call('mc:openUrl', [u]),
    deleteFile: (p) => call('mc:deleteFile', [p]),

    // mods
    listMods: (v) => call('mc:listMods', [v]),
    toggleMod: (f) => call('mc:toggleMod', [f]),
    preinstallMods: (v) => call('mods:preinstall', [v]),

    // app
    getLogo: () => call('app:logo'),
    getAppVersion: () => call('app:version'),
    checkUpdate: () => call('app:checkUpdate'),

    // events
    onLog: on('mc:log'),
    onExit: on('mc:exit'),
    onProgress: on('mc:progress'),
    onStatus: on('mc:status'),

    // skins
    listSkins: (after) => call('skins:list', [{ after: after }]),
    applySkin: (payload) => call('skins:apply', [payload]),

    // AI bot (PC only)
    botConnect: (o) => call('bot:connect', [o]),
    botDisconnect: () => call('bot:disconnect'),
    botStatus: () => call('bot:status'),
    botExec: (a) => call('bot:exec', [a]),
    botChat: (m) => call('bot:chat', [m]),
    onBotStatus: on('bot:status'),
    onBotProgress: on('bot:progress'),
    botConfigGet: () => call('bot:config:get'),
    botConfigSet: (kv) => call('bot:config:set', [kv]),
    botConfigReset: () => call('bot:config:reset'),
    botModeSet: (m) => call('bot:mode:set', [m]),
    botApiGet: () => call('bot:api:get'),
    botApiPresets: () => call('bot:api:presets'),
    botApiSave: (c) => call('bot:api:save', [c]),
    botApiTest: (p) => call('bot:api:test', [p]),
    botApiChat: (m) => call('bot:api:chat', [m]),
    onBotChatStream: on('bot:chat:stream'),
    onBotDebug: on('bot:debug'),
    botChatClear: () => call('bot:chat:clear'),
    botChatHistory: () => call('bot:chat:history'),
    botPersonality: () => call('bot:personality:get'),
    botPersonalitySet: (n) => call('bot:personality:set', [n]),
    botSummon: (o) => call('bot:summon', [o]),
    botDismiss: () => call('bot:dismiss'),
    botSaveState: () => call('bot:state:save'),
    botLoadState: () => call('bot:state:load'),

    // EasyTier 联机 (PC only)
    etStart: () => call('et:start'),
    etHost: (n) => call('et:host', [n]),
    etJoin: (c, n) => call('et:join', [c, n]),
    etStop: () => call('et:stop'),
    etStatus: () => call('et:status'),
    etQR: (t) => call('et:qr', [t]),
    onEtStatus: on('et:status'),

    // 自建中继 (PC only)
    mpServersList: () => call('mp:servers:list'),
    mpServersStartPolling: () => call('mp:servers:startPolling'),
    mpServersSendCode: (o) => call('mp:servers:sendCode', [o]),
    mpServersAdd: (o) => call('mp:servers:add', [o]),
    mpServersRemove: (id) => call('mp:servers:remove', [id]),
    accountMe: () => call('account:me'),
    accountLogout: () => call('account:logout'),
    onMpServersStatus: on('mp:serversStatus'),
    mpRelayHost: (o) => call('mp:relay:host', [o]),
    mpRelayJoin: (o) => call('mp:relay:join', [o]),
    mpRelayStop: () => call('mp:relay:stop'),
    onMpRelayStatus: on('mp:relayStatus'),

    // music (PC only)
    musicStart: () => call('music:start'),
    musicStop: () => call('music:stop'),
    musicControl: (a) => call('music:control', [a]),
    musicSearch: (o) => call('music:search', [o]),
    onMusicInfo: on('music:info'),

    // IM (PC only)
    imRegister: (o) => call('im:register', [o]),
    imLogin: (o) => call('im:login', [o]),
    imLogout: () => call('im:logout'),
    imConnect: () => call('im:connect'),
    imDisconnect: () => call('im:disconnect'),
    imMe: () => call('im:me'),
    imFriendList: () => call('im:friends:list'),
    imFriendSearch: (u) => call('im:friends:search', [u]),
    imFriendAdd: (u) => call('im:friends:add', [u]),
    imFriendRemove: (id) => call('im:friends:remove', [id]),
    imChatSend: (to, text) => call('im:chat:send', [{ to: to, text: text }]),
    imChatHistory: (id) => call('im:chat:history', [id]),
    imChatRead: (id) => call('im:chat:read', [id]),
    imChatUnread: () => call('im:chat:unread'),
    onImEvent: function (cb) {
      ['connected', 'disconnected', 'error', 'kicked', 'friends:status', 'friend:status',
        'friend:new', 'friend:removed', 'chat:message', 'chat:unread'].forEach(function (ev) {
        on('im:' + ev)(function (d) { cb(ev, d); });
      });
    }
  };
})();