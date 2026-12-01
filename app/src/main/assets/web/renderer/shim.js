/* Electron -> Android WebView 兼容层（为 Mac 版 1.0.45 渲染脚本提供 Node/Electron API）
 * 所有桌宠内容均来自 Mac 版本身；这里只做平台 API 映射。 */
(function () {
  'use strict';

  /* ---- 渲染分辨率补偿（电视）--------------------------------------------------
   * 原生用 setInitialScale(150) 把整页放大 1.5 倍再合成到 1280x800 的物理屏上，
   * 但 WebView 的 devicePixelRatio 仍是 1 —— canvas 位图只按 CSS 尺寸(853x534)分配，
   * 于是每一帧都要把整张位图拉伸 1.5 倍，桌宠素材先被压小再被放大，细节全糊掉。
   * 这里按 URL 上的 #z=（原生传 PET_ZOOM）把 dpr 报大，canvas 直接按物理像素绘制，
   * CSS→物理像素刚好 1:1，素材只经过一次重采样。 */
  (function () {
    var z = 1;
    try {
      var m = /(?:^#|&)z=([0-9.]+)/.exec(location.hash || '');
      if (m) { var v = parseFloat(m[1]); if (v > 1) z = v; }
    } catch (e) {}
    if (z <= 1.001) return;
    try {
      var base = window.devicePixelRatio || 1;
      Object.defineProperty(window, 'devicePixelRatio', {
        configurable: true,
        get: function () { return base * z; }
      });
    } catch (e) {}
  })();

  var NATIVE = (typeof XHNative !== 'undefined') ? XHNative : null;
  function log(m) { try { if (NATIVE) NATIVE.log('[shim] ' + m); } catch (e) {} console.log('[shim] ' + m); }
  // 详细日志仅在开发模式（assets/dev/trace.on 存在）时输出
  var DEV = false;
  try { var _devf = NATIVE && NATIVE.readFile ? NATIVE.readFile('dev/trace.on') : null; DEV = !!(_devf && _devf.length); } catch (e) {}
  function vlog(m) { if (DEV) log(m); }

  // ---- 同步读取 assets 文件 ----
  function b64ToBytes(b64) {
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  function bytesToB64(bytes) {
    var CH = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    var out = [], i;
    for (i = 0; i + 2 < bytes.length; i += 3) {
      var n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
      out.push(CH[(n >> 18) & 63] + CH[(n >> 12) & 63] + CH[(n >> 6) & 63] + CH[n & 63]);
    }
    var rem = bytes.length - i;
    if (rem === 1) {
      var a = bytes[i] << 16;
      out.push(CH[(a >> 18) & 63] + CH[(a >> 12) & 63] + '==');
    } else if (rem === 2) {
      var b = (bytes[i] << 16) | (bytes[i + 1] << 8);
      out.push(CH[(b >> 18) & 63] + CH[(b >> 12) & 63] + CH[(b >> 6) & 63] + '=');
    }
    return out.join('');
  }

  function readFileSync(p, enc) {
    // Android WebView 的同步 XHR 不支持 file://，统一走原生 AssetManager 同步读
    var isText = enc === 'utf8' || enc === 'utf-8' || !!enc;
    if (/sound|\\.ogg|\\.wav/.test(String(p))) vlog('readFileSync ' + p + ' enc=' + (typeof enc) + ':' + (enc && enc.encoding ? enc.encoding : enc));
    if (NATIVE) {
      try {
        if (isText) {
          var text = NATIVE.readFile(String(p));
          vlog('readFile ' + p + ' -> ' + (text === null || typeof text === 'undefined' ? 'miss' : (text.length + 'B')));
          return (text === null || typeof text === 'undefined') ? '' : text;
        }
        // Android WebView 的 WebAudio 不支持 OGG，优先读同名的 WAV（由 Mac 版 OGG 转码而来）
        var readPath = String(p);
        var b64 = null;
        if (/\.ogg$/i.test(readPath)) {
          b64 = NATIVE.readBytes(readPath.replace(/\.ogg$/i, '.wav'));
        }
        if (!b64) b64 = NATIVE.readBytes(readPath);
        if (b64) {
          var bytes = b64ToBytes(b64);
          vlog('readBytes ' + p + ' -> ' + bytes.length + ' bytes');
          // 返回真正的 Uint8Array（这样 Buffer.from / instanceof 判断都正常），
          // 并补上 Node Buffer 的 toString 编码行为
          bytes.toString = function (e) {
            if (e === 'base64') return bytesToB64(bytes);
            if (e === 'hex') { var h = []; for (var k = 0; k < bytes.length; k++) h.push(('0' + bytes[k].toString(16)).slice(-2)); return h.join(''); }
            var txt = '';
            for (var j = 0; j < bytes.length; j++) txt += String.fromCharCode(bytes[j]);
            return txt;
          };
          bytes.__isBuf = true;
          return bytes;
        }
      } catch (e) { log('native read fail ' + p + ' : ' + e.message); }
    }
    return isText ? '' : { byteLength: 0, length: 0, buffer: new ArrayBuffer(0), slice: function(){return new Uint8Array(0);} };
  }
  function existsSync(p) {
    var s = readFileSync(p, 'utf8');
    return s !== '' && s !== null && typeof s !== 'undefined';
  }
  var fs = {
    readFileSync: readFileSync,
    existsSync: existsSync,
    readdirSync: function () { return []; },
    statSync: function () { return { size: 0, isDirectory: function(){return false;} }; },
    writeFileSync: function (p, data) {
      log('writeFile ' + p + ' ' + (data && data.length));
      try { if (NATIVE && NATIVE.writeFile) NATIVE.writeFile(String(p), String(data)); } catch (e) {}
    },
    appendFileSync: function () {},
    mkdirSync: function () {},
    unlinkSync: function () {}
  };

  // ---- path 模块 ----
  function normalize(p) {
    var parts = String(p).split('/');
    var out = [];
    for (var i = 0; i < parts.length; i++) {
      var s = parts[i];
      if (s === '' || s === '.') continue;
      if (s === '..') { out.pop(); continue; }
      out.push(s);
    }
    return out.join('/');
  }
  var path = {
    join: function () {
      var a = [];
      for (var i = 0; i < arguments.length; i++) a.push(arguments[i]);
      return normalize(a.join('/'));
    },
    resolve: function () {
      var a = [''];
      for (var i = 0; i < arguments.length; i++) a.push(arguments[i]);
      return normalize(a.join('/'));
    },
    dirname: function (p) { var s = String(p).split('/'); s.pop(); return s.join('/') || '.'; },
    basename: function (p, ext) { var s = String(p).split('/').pop(); if (ext && s.endsWith(ext)) s = s.slice(0, -ext.length); return s; },
    extname: function (p) { var s = String(p).split('/').pop(); var i = s.lastIndexOf('.'); return i < 0 ? '' : s.slice(i); },
    isAbsolute: function (p) { return String(p).charAt(0) === '/'; },
    sep: '/', delimiter: ':'
  };

  // ---- Mac 版 Actions.menuCmds() 的 id -> 命令 映射（取自主进程同源数据） ----
  var MENU_CMDS = {
    morph: 'toggleForm', bracelet: 'bracelet', compact: 'compact', expand: 'expand',
    sleep: 'sleep', wake: 'wake', hand: 'hand',
    hxout: 'heixiu out', hxback: 'recall', hxguard: 'heixiu guard',
    jump: 'jump', walk: 'walkdemo', meal: 'meal', tea: 'tea', smile: 'smile',
    meowc: 'meowc', tilt: 'tilt', hum: 'hum', sing: 'sing', yawn: 'yawn',
    daze: 'daze', wind: 'wind', hxhead: 'hxhead', lookback: 'lookback',
    fly: 'fly', flydown: 'flydown', punch: 'play breath', stretch: 'play sidestretch',
    ironball: 'play ironball', eat: 'play eat', ballstroll: 'ball stroll',
    ballsay: 'ball say', ballnap: 'ball nap', balldizzy: 'ball dizzy',
    place: 'place ground', hxbackone: 'heixiu backone',
    // Mac 版「敲键盘」(typedemo) 靠真实键盘事件驱动，电视没有键盘 → 命令无分支、点了没反应。
    // 改发 typepad demo：TypePad.startDemo(null) 播放一次敲键盘动画，正是要的「只要动画效果」。
    typedemo: 'typepad demo'
  };
  // 这些 id 是菜单内部导航/占位，不产生动作
  var MENU_NAV = { more: 1, act: 1, hx: 1, full: 1, sep: 1 };

  function closeMenu() {
    try {
      if (window.Menu2 && window.Menu2.isOpen && window.Menu2.isOpen()) {
        window.__xhipc('menu2', '{"t":"close"}');
      }
    } catch (e) {}
  }

  // 复刻 Mac 主进程 ipcMain.on('menu2-pick') 的分派逻辑
  function handlePick(id) {
    if (!id || MENU_NAV[id]) return;
    closeMenu();
    if (id === 'expand') expandAllowAt = Date.now() + 6000;   // 用户主动展开：放行
    if (MENU_CMDS[id]) { emitCmd(MENU_CMDS[id]); return; }
    switch (id) {
      case 'set': if (NATIVE) NATIVE.openSettings(); return;
      // 「躲起来」= Mac 版收起成嘿咻（app.js 的 hideaway → Compact.enter），
      // 不是退出服务。否则菜单里根本没有进入嘿咻形态的入口。
      case 'hide': compactPet(); return;
      case 'quit': if (NATIVE) NATIVE.quitApp(); return;
      case 'about': if (NATIVE) NATIVE.openPage('about.html'); return;
      case 'howto': case 'group': if (NATIVE) NATIVE.openPage('welcome.html'); return;
      case 'home': if (NATIVE) NATIVE.goHome(); return;
      case 'find': if (NATIVE) NATIVE.toast('电视版暂不支持「找文件」'); return;
      case 'wish': if (NATIVE) NATIVE.toast('许愿墙需要在电脑上使用'); return;
      case 'update': if (NATIVE) NATIVE.openPage('about.html'); return;   // 关于页打开即检查 OTA 更新
      default:
        // typedemo / earflick / perchtry / rundemo 等：命令名与 id 等价
        emitCmd(id);
    }
  }

  function emitCmd(c) {
    vlog('cmd -> ' + c);
    try { window.__xhipc('cmd', JSON.stringify(c)); } catch (e) { log('cmd fail ' + e.message); }
  }

  /* 「躲起来 / 收起成嘿咻」的电视适配：
   * 洞挖在 Pet.y（地面）上，收起完成后由 dock 抬升逻辑把整只洞挪到 dock 上沿
   * （见 holeRiseTick）——先从地面收起来、再"钻"到 dock 上，读起来更自然。
   * 唯一要清的是 perch：TvJump 的栖息还把猫钉在伪窗口上沿，不清掉洞会挖在半空。 */
  var compactHold = 0;
  function compactPet() {
    try {
      if (typeof Pet !== 'undefined' && Pet.perch && Pet.perch.id === DOCK_ID) {
        compactHold = Date.now() + 2000;
        Pet.perch = null;
        Pet._pl = null;
        Pet.vx = 0; Pet.vy = 0;
        Pet.y = (typeof World !== 'undefined' && World.ground) ? World.ground() : Pet.y;
        if (Pet.set) Pet.set('idle');
        log('compact: perch cleared, y=' + Math.round(Pet.y));
      }
    } catch (e) {}
    emitCmd('hideaway');
  }

  // ---- ipcRenderer ----
  var listeners = {};
  var ipcRenderer = {
    send: function (ch) {
      var a = Array.prototype.slice.call(arguments, 1);
      // 缓存渲染层上报的状态（等同 Mac 主进程保存 status，供菜单构建用）
      if (ch === 'status' && a.length) { try { window.__lastStatus = a[0]; } catch (e) {} }
      // 桌宠包围盒：原生靠它摆放"触摸接收层"，桌宠不动时渲染层只报 [null]
      if (ch === 'pet-box') {
        try {
          if (a.length && a[0] && a[0].w) { lastBox = a[0]; boxKnown = true; }
        } catch (e) {}
        // 排障用：前几次包围盒连带桌宠真实坐标/地面，方便核对"贴底"是否正确
        try {
          window.__boxLogN = (window.__boxLogN || 0) + 1;
          if (window.__boxLogN <= 3) {
            var _pj = '';
            try {
              _pj = ' pet=' + Math.round(Pet.x) + ',' + Math.round(Pet.y)
                + ' g=' + Math.round(Pet.ground()) + ' H=' + World.H + ' st=' + Pet.state;
            } catch (e2) {}
            log('pet-box ' + JSON.stringify(a[0]) + _pj);
          }
        } catch (e) {}
      }
      // 渲染层「右键桌宠」：Mac 主进程正是在这里拿到完整状态（形态/发型/睡/球/嘿咻…）
      // 再由主进程构建菜单回发 menu2。电视上长按转成一次右键，就能拿到同一份状态。
      if (ch === 'menu') {
        menuFromRenderer = true;
        try { window.__lastStatus = a[0] || {}; } catch (e) {}
        vlog('menu state from renderer ' + JSON.stringify(a[0]).slice(0, 160));
        openMenu();
        return;
      }
      vlog('send ' + ch + ' ' + JSON.stringify(a).slice(0, 200));
      // 菜单项点击：Mac 版由主进程执行动作，这里在 JS 侧等价实现
      if (ch === 'menu2-pick') { handlePick(a[0]); return; }
      if (NATIVE) {
        try { NATIVE.send(String(ch), JSON.stringify(a)); } catch (e) {}
      }
    },
    sendSync: function (ch) {
      var a = Array.prototype.slice.call(arguments, 1);
      if (NATIVE) {
        try {
          var r = NATIVE.sendSync(String(ch), JSON.stringify(a));
          return r === 'null' ? null : (r ? JSON.parse(r) : null);
        } catch (e) {}
      }
      return null;
    },
    invoke: function (ch) {
      var a = Array.prototype.slice.call(arguments, 1);
      vlog('invoke ' + ch + ' ' + JSON.stringify(a).slice(0, 120));
      if (NATIVE) {
        try {
          var r = NATIVE.sendSync(String(ch), JSON.stringify(a));
          return Promise.resolve(r === 'null' ? null : (r ? JSON.parse(r) : null));
        } catch (e) {}
      }
      return Promise.resolve(null);
    },
    on: function (ch, cb) {
      (listeners[ch] = listeners[ch] || []).push(cb);
      vlog('on ' + ch);
      return ipcRenderer;
    },
    once: function (ch, cb) {
      return ipcRenderer.on(ch, function () { cb.apply(null, arguments); });
    },
    removeListener: function (ch, cb) {
      var l = listeners[ch] || [];
      var i = l.indexOf(cb);
      if (i >= 0) l.splice(i, 1);
      return ipcRenderer;
    },
    removeAllListeners: function (ch) { delete listeners[ch]; return ipcRenderer; }
  };

  window.__xhipc = function (ch, payload) {
    var data;
    try { data = JSON.parse(payload); } catch (e) { data = payload; }
    var l = listeners[ch] || [];
    vlog('emit ' + ch + ' -> ' + l.length + ' listeners');
    for (var i = 0; i < l.length; i++) {
      try { l[i]({}, data); } catch (e) { log('listener error ' + ch + ': ' + e.message); }
    }
    // 原生触摸事件映射到 Mac 版渲染层的鼠标语义
    if (ch === 'pet-click') {
      // 若菜单已打开则关闭（Mac 版点击空白关菜单）
      try { if (window.Menu2 && window.Menu2.isOpen && window.Menu2.isOpen()) { window.__xhipc('menu2', '{"t":"close"}'); return; } } catch (e2) {}
      dispatchMouse('mousedown', 0, 0);
      dispatchMouse('mouseup', 0, 0);
      dispatchMouse('click', 0, 0);
    } else if (ch === 'pet-longpress') {
      // Mac 版右键流程：MenuModel.build(st, opt) 构建菜单数据，
      // 再经 'menu2' channel 发 {t:'open', data} 给渲染层（app.js -> Menu2.onMsg）。
      // 电视上先合成一次鼠标右键，让渲染层自己把真实状态（形态/发型/球/嘿咻）报上来；
      // 拿不到状态时再退回用缓存状态直接构建。
      requestMenu();
    }
  };

  /* ---- 遥控器菜单导航 ----
   * 电视遥控器没有鼠标：长按 OK 出菜单后，用方向键环形高亮菜单项，OK 确认，返回键关闭。
   * 原生 KeyWatchService 把按键转发到 window.__xhnav(dir)。 */
  var navCur = '';
  function isMenuNode(k, r) {
    if (!k.dataset || !k.dataset.id) return false;
    if (r.width < 12 || r.height < 12) return false;
    // 注意：菜单项的 pointer-events 可能是 none（点击由上层委托处理），不能据此过滤
    try {
      var cs = getComputedStyle(k);
      if (cs && (cs.visibility === 'hidden' || cs.display === 'none')) return false;
    } catch (e) {}
    return true;
  }
  function collectNavItems() {
    var out = [];
    function walk(root) {
      if (!root || !root.querySelectorAll) return;
      var kids = root.querySelectorAll('*');
      for (var i = 0; i < kids.length; i++) {
        var k = kids[i];
        if (k.shadowRoot) walk(k.shadowRoot);
        var r = k.getBoundingClientRect();
        if (isMenuNode(k, r)) out.push({ el: k, id: k.dataset.id, r: r });
      }
    }
    walk(document);
    if (out.length) {
      var cx = 0, cy = 0, j;
      for (j = 0; j < out.length; j++) { cx += out[j].r.left + out[j].r.width / 2; cy += out[j].r.top + out[j].r.height / 2; }
      cx /= out.length; cy /= out.length;
      for (j = 0; j < out.length; j++) {
        out[j].a = Math.atan2(out[j].r.top + out[j].r.height / 2 - cy, out[j].r.left + out[j].r.width / 2 - cx);
      }
      out.sort(function (p, q) { return p.a - q.a; });   // 顺时针成环
    }
    return out;
  }
  function clearNavMark() {
    var all = [];
    function walk(root) {
      if (!root || !root.querySelectorAll) return;
      var kids = root.querySelectorAll('*');
      for (var i = 0; i < kids.length; i++) {
        if (kids[i].shadowRoot) walk(kids[i].shadowRoot);
        all.push(kids[i]);
      }
    }
    walk(document);
    for (var i = 0; i < all.length; i++) {
      var e = all[i];
      if (e.dataset && e.dataset.id) {
        e.style.outline = '';
        e.style.outlineOffset = '';
        e.style.filter = '';
      }
    }
  }
  function markNav(sel) {
    clearNavMark();
    if (!sel) return;
    sel.el.style.outline = '5px solid #2ee6ff';
    sel.el.style.outlineOffset = '3px';
    sel.el.style.borderRadius = '16px';
    sel.el.style.filter = 'drop-shadow(0 0 14px rgba(46,230,255,.95)) brightness(1.12)';
  }
  function navStep(prev) {
    var items = collectNavItems();
    if (!items.length) return false;
    var cur = -1;
    for (var i = 0; i < items.length; i++) if (items[i].id === navCur) cur = i;
    var next = cur < 0 ? (prev ? items.length - 1 : 0)
      : (cur + (prev ? -1 : 1) + items.length) % items.length;
    navCur = items[next].id;
    markNav(items[next]);
    log('nav -> ' + navCur + ' (' + (next + 1) + '/' + items.length + ')');
    return true;
  }
  function navOk() {
    var items = collectNavItems();
    if (!items.length) return false;
    var sel = null;
    for (var i = 0; i < items.length; i++) if (items[i].id === navCur) sel = items[i];
    if (!sel) { navCur = items[0].id; markNav(items[0]); return true; }  // 先高亮，再按一次确认
    log('nav ok ' + sel.id);
    navCur = '';
    try { sel.el.click(); }
    catch (e) { try { handlePick(sel.id); } catch (e2) { log('nav click fail ' + e.message); } }
    return true;
  }
  function menuIsOpen() {
    try { return !!(window.Menu2 && window.Menu2.isOpen && window.Menu2.isOpen()); } catch (e) { return false; }
  }
  window.__xhnav = function (dir) {
    if (!menuIsOpen()) { navCur = ''; return false; }
    if (dir === 'back') {
      navCur = '';
      clearNavMark();
      try { window.__xhipc('menu2', '{"t":"close"}'); } catch (e) {}
      return true;
    }
    if (dir === 'ok') return navOk();
    return navStep(dir === 'prev' || dir === 'left' || dir === 'up');
  };

  // 把「菜单是否打开」同步给原生：遥控器方向键只在菜单打开时接管，否则透传给电视
  var lastMenuOpen = null;
  setInterval(function () {
    var o = menuIsOpen();
    if (o === lastMenuOpen) return;
    lastMenuOpen = o;
    if (!o) { navCur = ''; clearNavMark(); }
    try {
      if (NATIVE && NATIVE.send) NATIVE.send('menu-state', o ? '{"open":true}' : '{"open":false}');
    } catch (e) {}
    log('menu state -> ' + o);
  }, 200);

  // 调试：菜单打开后打印每个菜单项的可点击矩形（供真机精确点击 / 触点映射用）
  function dumpMenuRects() {
    try {
      var found = [];
      function walk(root, depth) {
        if (!root || depth > 6) return;
        var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (var i = 0; i < all.length; i++) {
          var n = all[i];
          var txt = (n.textContent || '').trim();
          // 菜单项文字很短，且自身可点击
          if (txt && txt.length <= 6) {
            var r = n.getBoundingClientRect();
            if (r.width > 10 && r.height > 10) {
              found.push((n.getAttribute('data-id') || n.className || n.tagName) + ':"' + txt + '"@' +
                Math.round(r.left + r.width / 2) + ',' + Math.round(r.top + r.height / 2));
            }
          }
          if (n.shadowRoot) walk(n.shadowRoot, depth + 1);
        }
      }
      walk(document, 0);
      vlog('menu nodes: ' + found.slice(0, 40).join(' | '));
    } catch (e) { log('dump rects fail ' + e.message); }
  }

  /* ---- 读取渲染层的实时状态 ----
   * 教训：渲染层的 'status' 通道只发 {sleeping,hole,human}，没有 form / hair，
   * 直接拿它建菜单会永远按"人形态"取 hm_ 图标（猫形态菜单也长人脸）。
   * 这里直接读页面里的全局状态（Forms / Pet / Heixiu…），
   * 与 app.js 的 menuState() 保持一致，再合并到已有状态上。 */
  function liveMenuState(base) {
    var st = {};
    var k;
    if (base) for (k in base) st[k] = base[k];
    try {
      if (typeof Forms !== 'undefined' && Forms && Forms.form) {
        st.form = Forms.form;
        st.hair = Forms.hair;
      }
    } catch (e) {}
    try {
      if (typeof Pet !== 'undefined' && Pet && Pet.state) {
        var ps = Pet.state;
        st.hole = (ps === 'hole');
        st.flying = (ps === 'fly');
        st.placed = !!Pet.placement || ps === 'wincry';
        st.sleeping = (ps === 'sleep' || ps === 'yawn')
          || !!(Pet.sleepAfterFall)
          || !!(Pet.perchSleepHeld && Pet.perchSleepHeld());
      }
    } catch (e) {}
    try {
      if (typeof Heixiu !== 'undefined' && Heixiu) {
        if (typeof Heixiu.freeList === 'function') st.heixiuOut = Heixiu.freeList().length;
        if (typeof Heixiu.attached === 'number' && Heixiu.attached >= 0) st.attached = Heixiu.attached;
        if (typeof Heixiu.available === 'number' && Heixiu.available >= 0) st.canSend = Heixiu.available;
      }
    } catch (e) {}
    try { if (typeof PetHand !== 'undefined' && PetHand) st.hand = !!PetHand.mode; } catch (e) {}
    return st;
  }

  // 用 Mac 版 model.js 构建菜单数据，然后走原生 menu2 协议打开菜单
  function openMenu() {
    var data = null;
    var st = {};
    try {
      st = liveMenuState(window.__lastStatus);
      if (window.MenuModel && window.MenuModel.build) {
        var opt = { dev: false, keys: {}, dblCtrl: true, finderOn: true, update: null, wish: false, trash: [] };
        var built = window.MenuModel.build(st, opt);
        data = built && built.data;
        log('menu built main=' + (data && data.main ? data.main.length : 'n/a')
          + ' form=' + st.form + ' hair=' + st.hair + ' hole=' + st.hole + ' sleeping=' + st.sleeping);
        try {
          log('menu icons ' + data.main.map(function (it) {
            return (it.id || 'sep') + ':' + (it.icon || '-');
          }).join(' '));
        } catch (e2) {}
      } else {
        log('MenuModel missing');
      }
    } catch (e) { log('menu build fail: ' + e.message); }
    if (!data) {
      // 兜底：至少发 open 让渲染层用默认数据
      window.__xhipc('menu2', '{"t":"open"}');
      return;
    }
    data = tidyMenu(data);
    try { window.__xhipc('menu2', JSON.stringify({ t: 'open', data: data })); }
    catch (e) { log('menu open fail: ' + e.message); }
    if (DEV) {
      var _dn = 0;
      var _dt = setInterval(function () { dumpMenuRects(); if (++_dn >= 12) clearInterval(_dt); }, 700);
    }
  }

  /* ---- 电视版菜单微调 ----
   * 1) 去掉 Mac 的键位/手势提示（双击 / 按住 1 秒 / Ctrl…）：电视既没中键也没键盘
   * 2) 「变成猫 / 变成人」以渲染层真实形态为准
   * 3) 「找文件」→「回主页」（回到电视主页），并与「躲起来」交换位置 */
  function tidyMenu(data) {
    if (!data || !data.main) return data;
    var isCat = false, hairW = false, isHole = false, i;
    try {
      if (typeof Forms !== 'undefined' && Forms) {
        isCat = Forms.form === 'cat';
        hairW = Forms.hair === 'w';
      }
    } catch (e) {}
    for (i = 0; i < data.main.length; i++) {
      if (data.main[i] && data.main[i].id === 'expand') isHole = true;   // 嘿咻球形态的菜单
    }
    function scrub(it) {
      if (!it) return;
      if (it.hint !== undefined) delete it.hint;
      if (it.keys !== undefined) delete it.keys;
    }
    function fix(it) {
      if (!it) return;
      scrub(it);
      if (it.id === 'morph') {
        it.nm = isCat ? '变成人' : '变成猫';
        it.icon = isCat ? 'morph' : 'act';
      } else if (it.id === 'find') {
        it.id = 'home';
        it.nm = '回主页';
        // 与 model.js 的 formIcon() 同一套命名：球形态 hb_、猫形态不带前缀、人形态 hm_/hw_
        it.icon = isHole ? 'hb_place' : (isCat ? 'place' : (hairW ? 'hw_place' : 'hm_place'));
        delete it.off;
      }
    }
    data.main.forEach(fix);
    // 「回主页」与「躲起来」互换位置
    var fi = -1, hi = -1, id;
    for (i = 0; i < data.main.length; i++) {
      id = data.main[i] && data.main[i].id;
      if (id === 'home') fi = i;
      else if (id === 'hide') hi = i;
    }
    if (fi >= 0 && hi >= 0 && fi !== hi) {
      var t = data.main[fi]; data.main[fi] = data.main[hi]; data.main[hi] = t;
    }
    // 子菜单里的提示也一并清掉；并去掉猫形态动作里的「上窗口」(jump)。
    // 电视桌面没有可攀爬的窗口，Mac 版这一项在这里没有意义（dock 跳跃仍由 __xhDock 自动触发，不依赖菜单项）。
    if (data.subs) {
      Object.keys(data.subs).forEach(function (g) {
        var sh = data.subs[g];
        if (sh && sh.groups) sh.groups.forEach(function (grp) {
          if (grp.cells) {
            grp.cells = grp.cells.filter(function (c) { return !(c && c.id === 'jump'); });
            grp.cells.forEach(scrub);
          }
        });
      });
    }
    if (data.crown) scrub(data.crown);
    return data;
  }

  /* ---- 电视长按 -> 渲染层右键 ----
   * app.js 的 openMenu() 只在「桌宠上右键」时被调用，它会把完整 menuState 发给主进程。
   * 这里按渲染层上报的 pet-box 合成一次 button=2 的 mousedown/mouseup，
   * 就能走回原版同一条链路（状态最准，形态/发型/球/嘿咻都对）。 */
  var lastBox = null, menuFromRenderer = false, menuT = 0;
  function rightClickPet() {
    if (!lastBox) return false;
    var x = lastBox.x + lastBox.w / 2, y = lastBox.y + lastBox.h / 2;
    var c = document.getElementById('c') || document.body;
    dispatchMouse('mousemove', x, y);
    var mk = function (type, buttons) {
      var ev;
      try {
        ev = new MouseEvent(type, { bubbles: true, cancelable: true, clientX: x, clientY: y, button: 2, buttons: buttons });
      } catch (e) {
        ev = document.createEvent('MouseEvents');
        ev.initMouseEvent(type, true, true, window, 0, x, y, x, y, false, false, false, false, 2, null);
      }
      c.dispatchEvent(ev);
    };
    try {
      mk('mousedown', 2);
      mk('mouseup', 0);
      log('right-click pet @' + Math.round(x) + ',' + Math.round(y));
      return true;
    } catch (e) { log('right-click fail ' + e.message); return false; }
  }
  function requestMenu() {
    menuFromRenderer = false;
    if (menuIsOpen()) return;           // 已经开着就别重复开
    if (!rightClickPet()) { openMenu(); return; }
    clearTimeout(menuT);
    // 渲染层没接住（比如桌宠正处于不可交互状态）时，退回旧路径
    menuT = setTimeout(function () {
      if (!menuFromRenderer) { log('menu fallback: renderer silent'); openMenu(); }
    }, 280);
  }

  function dispatchMouse(type, x, y) {
    var c = document.getElementById('c');
    if (!c) return;
    var ev;
    try { ev = new MouseEvent(type, { bubbles: true, cancelable: true, clientX: x, clientY: y, button: type === 'contextmenu' ? 2 : 0 }); }
    catch (e) { ev = document.createEvent('MouseEvents'); ev.initMouseEvent(type, true, true, window, 0, x, y, x, y, false, false, false, false, type === 'contextmenu' ? 2 : 0, null); }
    c.dispatchEvent(ev);
  }

  // ---- Electron 模块 ----
  var electron = {
    ipcRenderer: ipcRenderer,
    shell: { openExternal: function (u) { if (NATIVE) { try { NATIVE.openUrl(String(u)); } catch (e) {} } } },
    clipboard: { writeText: function () {}, readText: function () { return ''; } },
    screen: {
      getPrimaryDisplay: function () {
        try {
          if (NATIVE && NATIVE.getScreen) {
            var s = JSON.parse(NATIVE.getScreen());
            if (s && s.width) return { workArea: { x: 0, y: 0, width: s.width, height: s.height } };
          }
        } catch (e) {}
        return { workArea: { x: 0, y: 0, width: window.innerWidth, height: window.innerHeight } };
      }
    }
  };

  // ---- require ----
  var origRequire = window.require;
  window.require = function (id) {
    if (id === 'electron') return electron;
    if (id === 'fs' || id === 'node:fs') return fs;
    if (id === 'path' || id === 'node:path') return path;
    if (id === 'crypto' || id === 'node:crypto') return window.crypto || {};
    if (id === '../package.json' || id === './package.json') return { name: 'xiaohei-pet', version: '1.0.45', main: 'main.js' };
    if (id === './num' || id === 'num') return window.Num || {};
    // menu2/model.js 依赖的兄弟模块（页面里以顶层 const 存在）
    if (/\/keymap$/.test(id) || id === 'keymap') { try { return Keymap; } catch (e) { return {}; } }
    if (/\/actions$/.test(id) || id === 'actions') { try { return Actions; } catch (e) { return {}; } }
    if (/\/model$/.test(id) || id === 'model') return window.MenuModel || {};
    return origRequire ? origRequire(id) : undefined;
  };

  // ---- Node 全局 ----
  var screenInfo = { width: 1280, height: 800, scale: 1 };
  try { if (NATIVE) screenInfo = JSON.parse(NATIVE.getScreen()); } catch (e) {}
  window.process = {
    platform: 'linux', arch: 'arm', argv: [], env: {}, versions: { electron: '28.0.0', node: '18.0.0' },
    resourcesPath: '/android_asset', type: 'renderer'
  };
  window.__dirname = 'renderer';
  window.__filename = 'renderer/app.js';
  window.Buffer = window.Buffer || {
    from: function (x) {
      if (x instanceof Uint8Array) return x;
      if (x instanceof ArrayBuffer) return new Uint8Array(x);
      if (x && x.buffer instanceof ArrayBuffer) return new Uint8Array(x.buffer, x.byteOffset || 0, x.byteLength || x.length || 0);
      return new Uint8Array(0);
    },
    isBuffer: function (x) { return !!(x && x.__isBuf); },
    isArrayBufferView: function (x) { return !!(x && x.buffer instanceof ArrayBuffer); }
  };

  // ---- 菜单打开后的点击抑制：长按抬起(ACTION_UP)会穿透到 WebView 形成一次 click，
  //      若此时菜单刚弹出，会误点中菜单项。这里在 capture 阶段吞掉那一次 click。 ----
  var menuOpenedAt = 0;
  var origEmit = window.__xhipc;
  window.__xhipc = function (ch, payload) {
    if (ch === 'menu2') {
      var m = null; try { m = JSON.parse(payload); } catch (e) {}
      if (m && m.t === 'open') menuOpenedAt = Date.now();
    }
    return origEmit.apply(this, arguments);
  };
  document.addEventListener('click', function (ev) {
    if (menuOpenedAt && Date.now() - menuOpenedAt < 500) {
      menuOpenedAt = 0;
      try { ev.stopPropagation(); ev.preventDefault(); } catch (e) {}
      log('suppressed post-open click');
    }
  }, true);

  // 鼠标用户：右键等价 Mac 的「右键桌宠开菜单」（电视支持无线鼠标/飞鼠）
  document.addEventListener('contextmenu', function (ev) {
    try { ev.preventDefault(); } catch (e) {}
    openMenu();
  }, false);

  // 调试：记录 decodeAudioData 实际收到的字节（确认 WAV 头与长度）
  try {
    var AC = window.AudioContext || window.webkitAudioContext;
    if (AC && AC.prototype && AC.prototype.decodeAudioData) {
      var origDecode = AC.prototype.decodeAudioData;
      AC.prototype.decodeAudioData = function (buf) {
        try {
          var len = buf && buf.byteLength;
          var head = [];
          if (buf && len) { var u = new Uint8Array(buf, 0, Math.min(16, len)); for (var i = 0; i < u.length; i++) head.push(u[i]); }
          vlog('decodeAudioData len=' + len + ' head=' + head.join(','));
        } catch (e) { log('decodeAudioData probe fail ' + e.message); }
        return origDecode.apply(this, arguments);
      };
    } else { log('AudioContext missing'); }
  } catch (e) { log('decode patch fail ' + e.message); }

  /* ---- 唤醒桌宠包围盒上报 ----
   * 原生用 pet-box 摆放"触摸接收层"（一个只会盖住桌宠的小窗口，其余触摸透给电视）。
   * 但渲染层首次只上报 [null]，而且桌宠站着不动就不再上报 —— 触摸层会一直拿不到位置。
   * 这里在启动后主动点一下地面：桌宠走过去 → 位置变化 → 上报真实包围盒。 */
  var boxKnown = false;
  var kickN = 0;
  var kickTimer = setInterval(function () {
    if (boxKnown) { clearInterval(kickTimer); return; }
    if (++kickN > 5) { clearInterval(kickTimer); return; }
    try {
      var cx = Math.round(innerWidth * (0.4 + 0.12 * (kickN % 3)));
      var cy = Math.round(innerHeight * 0.6);
      dispatchMouse('mousemove', cx, cy);
      dispatchMouse('mousedown', cx, cy);
      dispatchMouse('mouseup', cx, cy);
      dispatchMouse('click', cx, cy);
      log('kick box #' + kickN + ' @' + cx + ',' + cy);
    } catch (e) {}
  }, 2600);

  /* ---- aerial 主页 dock：走渲染层原生 TvJump 跳跃栖息 -------------------------
   * 原生 DockWatchService 扫到 dock 上沿后，PetService 调 window.__xhDock(topCss, active)。
   *
   * 关键机制（已核对 source/renderer 解码源码）：
   *  - TvJump.go(pet, kind, {winId,x}) 没有 isCat 闸门，只要求 pet.ready()||state==='perch'；
   *    用 winId 指定目标时走 TvJump.nearest，不经过 World.sittable 的 ground-160 限制，
   *    所以 dock 这种贴近地面的窗口也能跳。
   *  - kind==='ball' 走球跳参数；其它（null）走猫跳参数。精灵帧只对猫/球正确。
   *  - 落地由 TvJump.finish → Pet.sitOn(win,dx) 完成，钉住字段是 Pet.perch（不是 placement）。
   *  - World.wins 会被原生 wins IPC 整体替换，伪窗口需用固定 id 持续守护。
   *
   * 三形态策略：猫/球 → TvJump 真跳跃；人形态 → 精灵帧不适用，改原生平移窗口兜底。
   * dock 消失 → 清 perch / cancelTrip，让猫自然掉回地面。 */
  var DOCK_ID = '__tv_dock__';
  var dockActive = false;
  var dockTopCss = -1;
  var dockLastTry = -9999;
  var dockSeated = false;      // 是否已成功落在 dock 上
  /** 嘿咻形态是否正在用"原生窗口平移"站在 dock 上 */
  var holeTranslate = false;
  /** 嘿咻形态当前请求的窗口偏移（物理像素），避免每轮重复请求 */
  var holeWantPx = -1;
  /** 整页放大倍数（URL #z=，原生传 PET_ZOOM）：CSS → 物理像素 */
  var ZOOM = 1;
  try {
    var _zm = /(?:^#|&)z=([0-9.]+)/.exec(location.hash || '');
    if (_zm) { var _zv = parseFloat(_zm[1]); if (_zv > 1) ZOOM = _zv; }
  } catch (e) {}
  /**
   * 猫/球坐姿的垫子与尾巴会画到落脚点（Pet.y）以下，直接站到 dock 图标上沿
   * 会把面板压住一块。往上抬 13 CSS px（=19.5 物理像素），与旧版窗口平移 20px
   * 后用户认可的高度一致。人形态是直立站姿，脚底就在落脚点，不抬。
   */
  var DOCK_LIFT_CSS = 13;
  /**
   * 嘿咻（洞）站 dock：洞画在地面线上、只有一对眼睛露在地面之上（约 6~24 物理像素），
   * dock 图标框上沿 = 面板可见上沿再往下 ~21 物理像素。把洞的地面定在图标上沿往上
   * 10 CSS px，露出的眼睛正好压在面板上沿。
   */
  var HOLE_DOCK_LIFT = 10;

  /** 嘿咻形态 = 渲染层 Pet.state==='hole'（菜单「收起成嘿咻」后的球/洞形态） */
  function isHoleForm() {
    try { return typeof Pet !== 'undefined' && Pet.state === 'hole'; } catch (e) { return false; }
  }

  function dockWin() {
    try { return (typeof World !== 'undefined') ? World.win(DOCK_ID) : null; } catch (e) { return null; }
  }

  /* 关键补丁：World.sittable 硬编码要求 win.y < ground-160（窗口离地至少 160px），
   * 而 dock 上沿离地只有 ~147px，会被判定"不可坐"，TvJump.nearest/go 全部返回 null。
   * 这里包一层：dock 伪窗口跳过"离地 160"的限制，其余窗口沿用原逻辑。
   * 注意 shim 早于 world.js 加载，必须在运行时（World 就绪后）再打补丁。 */
  function patchSittable() {
    if (typeof World === 'undefined') return false;
    if (!World.sittable) return false;
    if (World.__dockPatched) return true;
    var orig = World.sittable;
    World.sittable = function (win, x, room, edge) {
      try {
        if (win && win.id === DOCK_ID) {
          var W = World.W || 853, g = World.ground ? World.ground() : ((World.H || 534) - 2);
          var e = (edge != null) ? edge : 30;
          if (!(win.y > 0 && win.y < g - 6)) return false;
          if (!(x > win.x + e && x < win.x + win.w - e && x > 30 && x < W - 30)) return false;
          var front = World.wins.slice(0, World.wins.indexOf(win));
          var covered = function (yy) {
            return front.some(function (w) {
              return x >= w.x && x < w.x + w.w && yy >= w.y && yy < w.y + w.h;
            });
          };
          return !covered(win.y + 3) && !covered(win.y - 10);
        }
      } catch (e2) {}
      return orig.apply(World, arguments);
    };
    World.__dockPatched = true;
    log('sittable patched for dock');
    return true;
  }

  /* 嘿咻（洞）站 dock 的落地补丁：
   * 洞没有跳/弹动作，只有一个"地面 y"。把 World.ground() 在「洞 + dock 生效」时
   * 返回抬高后的地面，Compact 就会自己把整只洞挪上去。
   *
   * 为什么不再用「整窗平移」：窗口一旦部分移出屏幕，Chromium 只合成画布顶部区域，
   * 画在下方的桌宠会整个消失（实测 offset 250 后屏幕上找不到眼睛）。 */
  var holeGroundCur = -1;    // 洞当前被抬到的地面（CSS）；-1 = 没抬
  function patchGround() {
    if (typeof World === 'undefined' || !World.ground || World.__dockGroundPatched) return;
    var origG = World.ground;
    World.ground = function () {
      var base = origG.apply(World, arguments);
      try {
        if (holeGroundCur > 0 && holeGroundCur < base) return holeGroundCur;
      } catch (e) {}
      return base;
    };
    World.__dockGroundPatched = true;
    log('ground patched for hole-dock');
  }

  /* 嘿咻（洞）形态的「存活」补丁：
   * app.js 的 tick 里有一条：`Compact.gone && !World.off()` 持续 6 秒就自动
   * `Compact.expand()` 把猫展开回来（trace: "gone but shown: come out"）。
   * 电视上没有窗口遮挡信息，World.off() 恒 false，所以躲起来的嘿咻在某些路径下
   * 撑 6 秒就弹回猫。
   *
   * ⚠ 不能把 World.off() 打桩成 true：drawFrame 里 off() 为真会
   *   `clearRect(); return;` —— 整块画布被清空、什么都不画，宠物直接消失
   *   （这就是"嘿咻站上 dock 后看不见"的元凶）。
   * 所以只拦"自动展开"这一次调用：用户在菜单里点「展开成猫」时放行。 */
  var expandAllowAt = 0;
  function patchCompactExpand() {
    if (typeof Compact === 'undefined' || !Compact.expand || Compact.__xhExpandPatched) return;
    var origExp = Compact.expand;
    Compact.expand = function () {
      try {
        if (dockActive && isHoleForm() && Date.now() > expandAllowAt) {
          log('compact auto-expand blocked (docked hole)');
          return;
        }
      } catch (e) {}
      return origExp.apply(Compact, arguments);
    };
    Compact.__xhExpandPatched = true;
    log('Compact.expand patched');
  }

  /** 旧的 off() 打桩：已废弃（会让画布被清空）。保留空实现便于回档。 */
  function patchWorldOff() {
    return;
  }

  function petForm() {
    try { return (typeof Forms !== 'undefined' && Forms.form) ? Forms.form : (Pet.isCat && Pet.isCat() ? 'cat' : '?'); }
    catch (e) { return '?'; }
  }
  function isCatForm() {
    try { return typeof Pet !== 'undefined' && Pet.isCat && Pet.isCat(); } catch (e) { return false; }
  }
  // 球形态：Compact.humanBall 为真（嘿咻变成球时置真）
  function isBallForm() {
    try { return (typeof Compact !== 'undefined') && !!Compact.humanBall; } catch (e) { return false; }
  }

  // 确保 dock 伪窗口存在且坐标最新（防 wins IPC 冲掉）
  function ensureDockWin(top) {
    var H = (typeof World !== 'undefined' && World.H) ? World.H : 534;
    var W = (typeof World !== 'undefined' && World.W) ? World.W : 853;
    var g = H - 2;
    // 伪窗口顶必须略高于 ground，避免 sitOn 后猫陷进面板；同时给足高度。
    // 猫/球形态再往上抬 DOCK_LIFT_CSS：坐姿的垫子/尾巴画在落脚点以下，不抬会压住 dock。
    var lift = isCatForm() ? DOCK_LIFT_CSS : 0;
    var y = Math.max(40, Math.min(top - lift, g - 8));
    var w = dockWin();
    if (!w) {
      w = { id: DOCK_ID, x: 0, y: y, w: W, h: Math.max(60, g - y), tvDock: true };
      try { World.wins.push(w); } catch (e) {}
    } else {
      w.x = 0; w.y = y; w.w = W; w.h = Math.max(60, g - y);
    }
    return w;
  }

  // 触发一次上 dock：猫/球真跳，人形 sitOn，嘿咻抬地面
  function dockJumpNow() {
    if (typeof Pet === 'undefined' || typeof TvJump === 'undefined') return 'no-mod';

    /* 嘿咻（「收起成嘿咻」后的洞形态）：
     * 它由 Compact 自己管物理，TvJump.go 又要求 idle/walk，直接把状态改成 hop 会把它弄坏；
     * 形态本身也只是"地面上的一个洞 + 露出的眼睛"，没有跳跃姿势。
     * 所以不跳，改成把它的地面抬到 dock 上沿（patchGround + holeRiseTick）。 */
    if (isHoleForm()) {
      try {
        if (Pet.perch && Pet.perch.id === DOCK_ID) { Pet.perch = null; Pet._pl = null; }
      } catch (e) {}
      // 不再整窗平移：洞的"地面"由 patchGround + holeRiseTick 抬到 dock 上沿，
      // 渲染层自己把洞挪上去（平移窗口会让 Chromium 只合成画布顶部 → 宠物消失）。
      if (holeTranslate || holeWantPx >= 0) {
        holeTranslate = false;
        holeWantPx = -1;
        try {
          if (NATIVE && NATIVE.dockOffset) NATIVE.dockOffset(0);
          else if (NATIVE && NATIVE.dockTranslate) NATIVE.dockTranslate(0);
        } catch (e) {}
      }
      dockSeated = true;
      return 'hole-ground';
    }
    // 嘿咻 → 猫/人：先把窗口归位，等下一轮再站 dock（避免平移和跳跃叠在一起）
    if (holeTranslate) {
      holeTranslate = false;
      holeWantPx = -1;
      dockSeated = false;
      if (NATIVE && NATIVE.dockOffset) NATIVE.dockOffset(0);
      else if (NATIVE && NATIVE.dockTranslate) NATIVE.dockTranslate(0);
      log('dock hole: window reset before jump');
      return 'reset-offset';
    }
    if (dockSeated) return 'seated';
    if (typeof Pet.perch !== 'undefined' && Pet.perch && Pet.perch.id === DOCK_ID) { dockSeated = true; return 'seated'; }
    // 跳跃/栖息/出生等过渡态不要重复触发（TvJump.go 也只认 idle/walk）
    var st0 = Pet.state;
    if (st0 !== 'idle' && st0 !== 'walk') return 'busy:' + st0;
    var w = ensureDockWin(dockTopCss);
    if (!w) return 'no-win';
    var seatX = Math.max(w.x + 40, Math.min(Pet.x, w.x + w.w - 40));

    if (!isCatForm() && !isBallForm()) {
      // 人形态：TvJump 的精灵帧只对猫/球正确（人形会用成猫的跳姿），
      // 所以不走跳跃，直接 sitOn 站到 dock 上沿（姿势正确，无跳跃动画）。
      try {
        Pet.sitOn(w, seatX - w.x, { quiet: false });
        dockSeated = true;
        log('dock: human sitOn x=' + Math.round(seatX) + ' y=' + Math.round(w.y));
      } catch (e) { log('dock human sitOn err ' + e.message); }
      return 'human-sit';
    }

    // 猫/球：等素材就绪再跳（jump.json 异步加载）
    if (!TvJump.data) {
      try { TvJump.load(); } catch (e) {}
      return 'loading';
    }
    var now = (typeof Pet.clock === 'number') ? Pet.clock : Date.now() / 1000;
    if (now - dockLastTry < 0.8) return 'throttle';
    dockLastTry = now;
    var kind = isBallForm() ? 'ball' : null;
    var ok = false;
    var diag = '';
    try {
      var readyOk = (typeof Pet.ready === 'function') ? Pet.ready() : -1;
      var w0 = World.win(DOCK_ID);
      var near = (w0 && TvJump.nearest) ? TvJump.nearest(Pet, w0, seatX) : 'n/a';
      var sit = (w0 && World.sittable) ? World.sittable(w0, seatX) : 'n/a';
      diag = ' data=' + (!!TvJump.data) + ' ready=' + readyOk
           + ' st=' + Pet.state + ' px=' + Math.round(Pet.x) + ' py=' + Math.round(Pet.y)
           + ' seat=' + Math.round(seatX) + ' near=' + near + ' sit=' + sit
           + ' patched=' + (!!World.__dockPatched);
      ok = TvJump.go(Pet, kind, { winId: DOCK_ID, x: seatX, noRun: true, autoTrip: null });
    } catch (e) { log('dock jump err ' + e.message); }
    log('dock jump ' + (ok ? 'OK' : 'FAIL') + ' kind=' + (kind || 'cat') + diag);
    return ok ? 'jumping' : 'refused';
  }

  // 原生在 dock 状态/位置变化时调用。topCss 是 dock 上沿的 CSS y 坐标。
  /** 原生推 dock 状态时渲染层可能还没加载完（投影设备上 WebView 初始化慢）。
   *  原生认为"状态没变"就不会重推，所以这里缓存起来，等 World 就绪后补应用。 */
  var pendingDock = null;
  window.__xhDock = function (topCss, active) {
    try {
      if (typeof World === 'undefined' || typeof Pet === 'undefined') {
        pendingDock = { t: Number(topCss) || -1, a: !!active };
        return 'no-world';
      }
      patchSittable();   // World 就绪后打补丁（shim 早于 world.js 加载）
      patchGround();
      patchWorldOff();
      patchCompactExpand();
      topCss = Number(topCss) || -1;
      active = !!active;
      if (active && topCss <= 0) return 'bad-top';
      var changed = (active !== dockActive) || (active && Math.abs(topCss - dockTopCss) >= 2);
      var wasActive = dockActive;
      dockActive = active;
      dockTopCss = topCss;
      if (!active) {
        if (wasActive) {
          // 离开 dock：取消跳跃 + 清栖息，让猫自然掉回地面
          try { if (typeof AutoPerch !== 'undefined') AutoPerch.cancelTrip(Pet); } catch (e) {}
          try {
            if (Pet.perch && Pet.perch.id === DOCK_ID) {
              if (typeof Pet.dropFromWindow === 'function') Pet.dropFromWindow();
              else { Pet.perch = null; Pet._pl = null; Pet.y = World.ground(); Pet.vy = 0; if (Pet.set) Pet.set('fall'); }
            }
          } catch (e) {}
          try {
            var idx = -1;
            for (var i = 0; i < World.wins.length; i++) if (World.wins[i].id === DOCK_ID) { idx = i; break; }
            if (idx >= 0) World.wins.splice(idx, 1);
          } catch (e) {}
          // 人形态/嘿咻形态曾用原生平移：归位
          try {
            if (NATIVE && NATIVE.dockOffset) NATIVE.dockOffset(0);
            else if (NATIVE && NATIVE.dockTranslate) NATIVE.dockTranslate(0);
          } catch (e) {}
          holeTranslate = false;
          holeWantPx = -1;
          holeGroundCur = -1;     // 先撤掉抬地面，下面 World.ground() 才是真地面
          dockSeated = false;
          // 嘿咻是把"洞"挖在 canvas 里的：dock 消失后洞会悬在半空，这里把它挪回地面。
          try {
            if (Pet.state === 'hole') {
              var g0 = (typeof World.ground === 'function') ? World.ground() : (World.H - 2);
              if (typeof Pet.y === 'number' && Pet.y < g0 - 4) { Pet.y = g0; Pet.vy = 0; }
            }
          } catch (e) {}
          log('dock left -> y=' + Math.round(Pet.y));
        }
        return 'ok';
      }
      // active：先造窗口，再尝试跳（失败会在守护定时器里重试）
      if (isHoleForm()) return dockJumpNow();
      ensureDockWin(dockTopCss);
      return dockJumpNow();
    } catch (e) { return 'err:' + e.message; }
  };

  /* dock 守护：① 持续保持伪窗口存在（防 wins IPC 冲掉）
   *           ② 未落座且空闲时重试跳跃（TvJump 素材异步、Pet 可能在忙）
   *           ③ 落座后标记 dockSeated，不再重复跳 */
  var dockGuardN = 0;
  setInterval(function () {
    try {
      if (typeof World === 'undefined' || typeof Pet === 'undefined') return;
      if (pendingDock) {
        var p = pendingDock; pendingDock = null;
        log('dock pending -> apply ' + (p.a ? 'active top=' + p.t : 'inactive'));
        try { window.__xhDock(p.t, p.a); } catch (e) { log('dock pending err ' + e.message); }
        return;
      }
      if (!dockActive) return;
      patchSittable();             // 保证补丁生效（防止被重新赋值覆盖）
      patchGround();
      patchWorldOff();
      patchCompactExpand();
      // 嘿咻形态：抬地面站 dock，不需要伪窗口/栖息，也不受 idle/walk 限制
      if (isHoleForm()) { compactHold = 0; dockJumpNow(); return; }
      if (compactHold && Date.now() < compactHold) return;   // 刚清掉栖息准备收起，别再送上去
      var w = ensureDockWin(dockTopCss);
      if (Pet.perch && Pet.perch.id === DOCK_ID) { dockSeated = true; return; }
      dockSeated = false;
      // 只在空闲态尝试起跳：hop/perch/wake/fall 等过渡态等待，避免打断跳跃
      var st = Pet.state;
      if (st !== 'idle' && st !== 'walk') return;
      if (++dockGuardN <= 6) log('dock guard#' + dockGuardN + ' retry st=' + st);
      dockJumpNow();
    } catch (e) {}
  }, 900);

  /* ---- 嘿咻抬地面：把洞从地面"钻"到 dock 上沿 ----
   * holeGroundCur 是洞当前的地面高度，每 100ms 最多走 24 CSS，
   * World.ground（patchGround）返回它 → Compact 自己会把洞连同眼睛画过去。
   * dock 消失时置 -1，洞自然掉回原来的地面。 */
  var holeRiseN = 0;
  setInterval(function () {
    try {
      if (typeof Pet === 'undefined' || typeof World === 'undefined') return;
      var want = -1;
      if (dockActive && dockTopCss > 0 && isHoleForm()) want = dockTopCss - HOLE_DOCK_LIFT;
      if (want < 0) {
        if (holeGroundCur > 0) { holeGroundCur = -1; log('hole ground released'); }
        return;
      }
      if (holeGroundCur < 0) {
        holeGroundCur = (typeof Pet.y === 'number') ? Pet.y : want;
        log('hole rise start y=' + Math.round(holeGroundCur) + ' -> ' + Math.round(want));
      }
      var d = want - holeGroundCur;
      if (Math.abs(d) <= 3) {
        holeGroundCur = want;
        if (!holeRiseN) { holeRiseN = 1; log('hole docked y=' + Math.round(want)); }
        return;
      }
      holeRiseN = 0;
      holeGroundCur += (d > 0 ? Math.min(24, d) : Math.max(-24, d));
      try { if (Pet.y > holeGroundCur) Pet.y = holeGroundCur; } catch (e) {}
    } catch (e) {}
  }, 100);

  /* ---- 嘿咻（洞）的横向拖动 ----
   * 渲染层的 hitAt → paintedHit() 在 `Pet.state === 'hole'` 时直接 return false，
   * 所以在电视上点/拖洞一点反应都没有（用户的"不能移动"就是这个）。
   * 洞也没有"被拎起来"的姿势，这里在 shim 里自己接管：按在洞口左右拖 → 直接改 Pet.x。
   * 只认横向位移，纵向由 holeGroundCur 钉在 dock 上沿。 */
  var holeDrag = null;
  function holeHitCss(cx, cy) {
    try {
      if (!isHoleForm()) return false;
      return cx >= Pet.x - 26 && cx <= Pet.x + 26
        && cy >= Pet.y - 34 && cy <= Pet.y + 8;
    } catch (e) { return false; }
  }
  function onHoleDown(e) {
    try {
      var t = (e.touches && e.touches[0]) || e;
      if (!t || !holeHitCss(t.clientX, t.clientY)) return;
      holeDrag = { sx: t.clientX, ox: Pet.x, active: false };
    } catch (err) {}
  }
  function onHoleMove(e) {
    try {
      if (!holeDrag) return;
      var t = (e.touches && e.touches[0]) || e;
      if (!t) return;
      var dx = t.clientX - holeDrag.sx;
      if (!holeDrag.active) {
        if (Math.abs(dx) < 10) return;
        holeDrag.active = true;
        log('hole drag start x=' + Math.round(Pet.x));
      }
      var W = (typeof World !== 'undefined' && World.W) ? World.W : 853;
      var nx = Math.max(30, Math.min(W - 30, holeDrag.ox + dx));
      Pet.x = nx;
      // Compact 每帧按自己的锚点回写 Pet.x，只改 Pet.x 会被立刻拉回原位。
      // 洞的锚点是 Compact.anchor = {kind:'ground', x, y}（app.js 的 'place' 命令就是这么挪的）。
      try {
        if (typeof Compact !== 'undefined') {
          if (!Compact.anchor || typeof Compact.anchor !== 'object') {
            Compact.anchor = { kind: 'ground', x: nx, y: ((typeof World !== 'undefined' && World.ground) ? World.ground() : Pet.y) };
          }
          Compact.anchor.x = nx;
        }
      } catch (err) {}
      try { Pet.home = nx; } catch (err) {}
      if (e.preventDefault) e.preventDefault();
      e.stopPropagation();
    } catch (err) {}
  }
  function onHoleUp() {
    try {
      if (holeDrag && holeDrag.active) log('hole drag end x=' + Math.round(Pet.x));
    } catch (err) {}
    holeDrag = null;
  }
  // 捕获阶段先拿事件：洞的命中区很小，不会被别的东西抢走
  document.addEventListener('touchstart', onHoleDown, true);
  document.addEventListener('touchmove', onHoleMove, true);
  document.addEventListener('touchend', onHoleUp, true);
  document.addEventListener('touchcancel', onHoleUp, true);
  document.addEventListener('mousedown', onHoleDown, true);
  document.addEventListener('mousemove', onHoleMove, true);
  document.addEventListener('mouseup', onHoleUp, true);

  /* ---- 嘿咻形态的触摸包围盒 ----
   * app.js 的 shouldBeSeen() 在 Compact 生效时直接返回 false，所以嘿咻形态下
   * 渲染层根本不再上报 pet-box —— 电视的"触摸接收层"就停在猫形态的旧位置，
   * 结果嘿咻点不到、拖不动、长按也不出菜单。
   * 这里按球的实际位置自己补一份包围盒（同时喂给长按判定的 lastBox）。 */
  var holeBoxN = 0;
  var holeBoxLast = null;
  setInterval(function () {
    try {
      if (typeof Pet === 'undefined') return;
      if (!isHoleForm()) { holeBoxLast = null; return; }
      var W = (typeof World !== 'undefined' && World.W) ? World.W : 853;
      var H = (typeof World !== 'undefined' && World.H) ? World.H : 534;
      var bw = 96, bh = 96;
      var bx = Math.round(Pet.x - bw / 2);
      var by = Math.round(Pet.y - 10 - bh / 2);
      if (bx < 0) bx = 0;
      if (by < 0) by = 0;
      if (bx + bw > W) bx = W - bw;
      if (by + bh > H) by = H - bh;
      var box = { x: bx, y: by, w: bw, h: bh };
      // 位置没变就不重复喂给原生（原生自己也有 6px 节流，这里省点 IPC）
      if (holeBoxLast && Math.abs(holeBoxLast.x - bx) < 3 && Math.abs(holeBoxLast.y - by) < 3) return;
      holeBoxLast = box;
      lastBox = box;
      boxKnown = true;
      ipcRenderer.send('pet-box', box);
      if (++holeBoxN <= 5) log('hole box ' + JSON.stringify(box)
        + ' pet=' + Math.round(Pet.x) + ',' + Math.round(Pet.y));
    } catch (e) {}
  }, 260);

  /* ---- 边缘兜底包围盒：猫被拖到屏幕边缘、petSeen() 为 false 时补报 ----
   * 渲染层 shouldBeSeen() 内含 petSeen()（要求 30 < Pet.x < World.W-30 且
   * headTop>0、Pet.y < World.H+20）。猫被拖到边缘稍微出界就停止上报 pet-box
   * （改发 null），原生触摸接收层收不到更新会停在上一处不动 —— 表现就是
   * 「拖到侧面后点不中、长按不出菜单、也拖不回来」。
   * 这里在 shim 侧按渲染层 visBox() 自己算一份 clamp 到屏内的包围盒补报，
   * 让触摸层始终贴着猫（哪怕只剩眼睛露在边缘，也能点中并拖回）。
   * 渲染层正常上报时（petSeen 为 true）本定时器让位，不做重复上报。 */
  var edgeBoxN = 0, edgeBoxLast = null;
  setInterval(function () {
    try {
      if (typeof Pet === 'undefined' || typeof World === 'undefined') return;
      if (typeof visBox !== 'function') return;
      var seen = true;
      try { if (typeof petSeen === 'function') seen = !!petSeen(); } catch (e) {}
      if (seen) { edgeBoxLast = null; return; }  // 渲染层自己在报，交给它
      // 形态守卫：隐藏/变形中/嘿咻都不补（嘿咻有自己的 hole box 定时器）
      try {
        if (Pet.hidden) return;
        if (typeof Compact !== 'undefined' && (Compact.active() || Compact.gone || Compact.job || Compact.wait)) return;
        if (typeof Pet.morphBusy === 'function' && Pet.morphBusy()) return;
      } catch (e) { return; }
      if (isHoleForm()) return;
      var vb = visBox();
      if (!vb || !vb.w || !vb.h) return;
      var W = World.W || 853, H = World.H || 534;
      // 与 app.js 上报算法一致：取 visBox 中心 60%
      var bw = Math.max(40, Math.round(vb.w * 0.6));
      var bh = Math.max(40, Math.round(vb.h * 0.6));
      var cx = vb.x + vb.w / 2, cy = vb.y + vb.h / 2;
      var bx = Math.round(cx - bw / 2), by = Math.round(cy - bh / 2);
      // clamp 到屏内：猫出屏时盒子贴边，露出的那部分仍能点到
      if (bx < 0) bx = 0;
      if (by < 0) by = 0;
      if (bx + bw > W) bx = W - bw;
      if (by + bh > H) by = H - bh;
      if (bx < 0) bx = 0;
      if (by < 0) by = 0;
      var box = { x: bx, y: by, w: bw, h: bh };
      if (edgeBoxLast && Math.abs(edgeBoxLast.x - bx) < 3 && Math.abs(edgeBoxLast.y - by) < 3) return;
      edgeBoxLast = box;
      lastBox = box;
      boxKnown = true;
      ipcRenderer.send('pet-box', box);
      if (++edgeBoxN <= 8) log('edge box ' + JSON.stringify(box)
        + ' pet=' + Math.round(Pet.x) + ',' + Math.round(Pet.y));
    } catch (e) {}
  }, 200);

  /* 清 placement（右键放置的钉住坐标），让电视桌宠始终贴地。
   * 关键：不再无脑清 perch —— dock 跳跃落地靠 perch 钉在伪窗口上沿，
   * 清掉会立刻掉下来。只清非 dock 来源的 perch。 */
  (function () {
    var clearedN = 0;
    setInterval(function () {
      try {
        if (typeof Pet === 'undefined' || typeof World === 'undefined') return;
        var had = false;
        try { if (Pet.placement) { Pet.placement = null; had = true; } } catch (e) {}
        try {
          if (Pet.perch && (!dockActive || Pet.perch.id !== DOCK_ID)) {
            Pet.perch = null; Pet._pl = null; had = true;
          }
        } catch (e) {}
        if (had && !dockActive) {
          try {
            var g = World.ground();
            if (typeof Pet.y === 'number' && Pet.y < g) { Pet.y = g; Pet.vy = 0; }
          } catch (e) {}
          if (++clearedN <= 10) log('placement cleared -> y=' + Math.round(Pet.y));
        }
      } catch (e) {}
    }, 500);
  })();

  log('shim ready, screen=' + JSON.stringify(screenInfo));

  // 启动自检：只在第一次启动时记一行屏幕尺寸，方便核对"贴底"是否正确
  setTimeout(function () {
    try {
      var cv = document.getElementById('c');
      log('boot screen=' + innerWidth + 'x' + innerHeight
        + ' world=' + World.W + 'x' + World.H + ' ground=' + Math.round(Scene.ground())
        + ' dpr=' + (Math.round(devicePixelRatio * 100) / 100)
        + ' canvas=' + (cv ? cv.width + 'x' + cv.height : 'n/a'));
    } catch (e) {}
  }, 2000);
})();
