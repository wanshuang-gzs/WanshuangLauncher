/*
 * mobile.js — 安卓端交互补丁
 * 1) 系统返回键：先关弹窗，再回首页，最后交还系统（退出）
 * 2) 为 PC 专属页面（AI 队友）与安卓设置插入说明卡，避免用户以为是坏的
 */
(function () {
  'use strict';

  var NOTE_BOT =
    '<div class="dot"></div><div><b>安卓版说明</b>：AI 队友的 Minecraft 控制依赖桌面端的 Node.js + mineflayer 进程，' +
    '安卓端暂未内置该运行时，连接/召唤/对话会提示不可用；下方界面保留用于后续接入远端机器人服务。</div>';

  var NOTE_SETTINGS =
    '<div class="dot"></div><div><b>安卓版说明</b>：游戏目录在 <code>Android/data/com.movtery.zalithlauncher.v2/files/.minecraft</code>；' +
    'Java 运行时（8/17/21/25）已内置，首次启动对应版本会自动解压。性能与操控可在下方自定义渲染器、渲染分辨率、' +
    '摇杆大小、前进锁定距离与死区。陶瓦联机、自建中继联机、CurseForge 资源、翻译与皮肤模组预装已支持；' +
    'AI 队友、音乐、IM 仍为 PC 版功能。</div>';

  function insertNote(pageId, html) {
    var page = document.getElementById(pageId);
    if (!page || page.querySelector('.android-note')) return;
    var inner = page.querySelector('.page-inner');
    if (!inner) return;
    var div = document.createElement('div');
    div.className = 'android-note';
    div.innerHTML = html;
    inner.insertBefore(div, inner.firstChild);
  }

  function patchNotes() {
    insertNote('page-bot', NOTE_BOT);
    insertNote('page-settings', NOTE_SETTINGS);
  }

  /* 更新：把「前往下载」从跳浏览器改成应用内直接装 APK（拿不到直链时仍跳浏览器） */
  function patchUpdate() {
    if (!window.wsl || typeof window.wsl.openUrl !== 'function') return;
    var orig = window.wsl.openUrl;
    window.wsl.openUrl = function (url) {
      if (url && /\.apk(\?|$)/i.test(url) && typeof window.wsl.installUpdate === 'function') {
        toast('正在下载更新包...');
        var asset = window.__wslUpdateAsset;
        var size = (asset && asset.url === url) ? (asset.size || 0) : 0;
        window.wsl.installUpdate({ url: url, size: size }).then(function (r) {
          if (!r || !r.success) toast('更新包安装失败: ' + ((r && r.error) || '未知错误'), 'error');
        }).catch(function (e) {
          orig(url);
        });
        return Promise.resolve();
      }
      return orig(url);
    };
  }

  /* 系统返回键：native 调用，返回 'true' 表示已消费 */
  window.__wslBack = function () {
    var openModal = document.querySelector('.modal.active');
    if (openModal) {
      openModal.classList.remove('active');
      return true;
    }
    var active = document.querySelector('.page.active');
    if (active && active.id !== 'page-home') {
      if (active.id === 'page-verdetail' && typeof showVersionList === 'function') { showVersionList(); return true; }
      if (active.id === 'page-resdetail' && typeof showResourceList === 'function') { showResourceList(); return true; }
      switchPage('home');
      return true;
    }
    return false;
  };

  function patchAll() {
    patchNotes();
    patchUpdate();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', patchAll);
  } else {
    patchAll();
  }
  setTimeout(patchAll, 1200);
})();