/*
 * 小窗口（about.html / welcome.html / card.html）的 Electron 垫片。
 * 这些原版页面都是 Electron 独立 BrowserWindow，用 require('electron').ipcRenderer，
 * 数据由主进程经 about-state / groups-state 喂进来。安卓没有主进程，
 * 这里把「主进程那半边」搬进页面：ipcRenderer 的 invoke/send/on 全部走 XHNative
 * （由 PetService.SetWinBridge 提供），OTA 状态变化由原生推 __pageEmit('about', ...)。
 * 页面本身一行不用改，只在 <script> 前引这一个文件。
 */
(function () {
  'use strict';

  function bridge() {
    try { return (typeof XHNative !== 'undefined') ? XHNative : null; } catch (e) { return null; }
  }

  var listeners = {};

  var ipcRenderer = {
    invoke: function (ch) {
      var b = bridge();
      if (!b || !b.sendSync) return Promise.resolve(null);
      try {
        var args = Array.prototype.slice.call(arguments, 1);
        var r = b.sendSync(ch, JSON.stringify(args));
        return Promise.resolve(r === 'null' ? null : (r ? JSON.parse(r) : null));
      } catch (e) { return Promise.resolve(null); }
    },
    send: function (ch) {
      var b = bridge();
      if (!b || !b.send) return;
      try {
        var args = Array.prototype.slice.call(arguments, 1);
        b.send(ch, JSON.stringify(args));
      } catch (e) { console.log('pageshim send ' + ch + ' ' + e); }
    },
    on: function (ch, fn) { (listeners[ch] = listeners[ch] || []).push(fn); return ipcRenderer; },
    once: function (ch, fn) { return ipcRenderer.on(ch, fn); },
    removeListener: function (ch, fn) {
      var l = listeners[ch] || [];
      var i = l.indexOf(fn); if (i >= 0) l.splice(i, 1); return ipcRenderer;
    },
    removeAllListeners: function (ch) { delete listeners[ch]; return ipcRenderer; }
  };

  window.__pageEmit = function (ch, payload) {
    var l = listeners[ch] || [];
    for (var i = 0; i < l.length; i++) {
      try { l[i]({}, payload); } catch (e) { console.log('pageshim handler ' + e); }
    }
  };

  window.require = function (name) {
    if (name === 'electron') {
      return {
        ipcRenderer: ipcRenderer,
        contextBridge: null,
        shell: { openExternal: function (u) {
          var b = bridge(); if (b && b.openUrl) { try { b.openUrl(String(u)); } catch (e) {} }
        } }
      };
    }
    return {};
  };

  // 关窗口按钮 / Escape 等由页面自己发 about-do close，桥接过去关掉悬浮窗
  window.__pageClose = function () {
    var b = bridge(); if (b && b.close) { try { b.close(); } catch (e) {} }
  };

  if (!bridge()) console.log('pageshim: running without XHNative bridge');
})();
