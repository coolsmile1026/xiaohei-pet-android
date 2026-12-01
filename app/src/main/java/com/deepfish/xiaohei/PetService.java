package com.deepfish.xiaohei;

import android.animation.ValueAnimator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * 小黑桌宠悬浮服务：承载 WebView 渲染层，并把 Electron 风格 IPC 转接到原生。
 * 桌宠内容（菜单 / 动画 / 声音）全部来自 Mac 版 1.0.45 的 web 资源。
 * 注意：所有嵌套类必须是 static，避免当前 d8 对隐式外部引用类的处理缺陷。
 */
public class PetService extends Service {
    private static final String TAG = "XHPet";
    private static final String PREFS = "xiaohei_pet";
    /**
     * 悬浮层底部留白。
     * 曾经设成 64（想把桌宠抬到底栏上方），结果窗口少 64px，渲染层算出的"地面"
     * 就比屏幕底边高 64px，桌宠永远悬空——用户明确要求贴底，这里必须为 0。
     */
    static final int BOTTOM_GAP = 0;
    /**
     * 整屏放大倍数：Mac 版按笔记本屏幕（约 900 CSS px 高）设计，直接搬到 800px 的电视上
     * 桌宠显得偏小。这里用 WebView 的 initialScale 把渲染层视口压小、再整体放大回满屏，
     * 桌宠／菜单／特效一起按比例变大。所有上报给渲染层的屏幕尺寸与触摸坐标都要除以该系数。
     */
    static final float PET_ZOOM = 1.5f;
    /**
     * aerial 主页站到 dock 上沿时的额外抬升（物理像素）。
     * 渲染层的"脚底"是 ground 线，但坐姿的猫窝垫子/尾巴会画到 ground 线以下，
     * 直接把脚放到 dock 图标 top 会压住 dock 面板。旧版 DockScan.trim 默认 -26，
     * 电视端桌宠放大 1.5 倍后取 20px，让垫子落在 dock 面板上沿附近（再高会显得悬空）。
     */
    static final int DOCK_STAND_LIFT = 20;
    private static boolean running = false;
    /** 桌宠菜单是否处于打开状态（由渲染层轮询上报，遥控器方向键据此接管） */
    static volatile boolean menuOpen = false;
    static PetService instance = null;

    WindowManager wm;
    WebView web;
    View root;
    WindowManager.LayoutParams lp;
    final Handler ui = new Handler(Looper.getMainLooper());

    /**
     * 触摸层：一个只盖住桌宠附近区域的小窗口。
     * 全屏 WebView 必须 FLAG_NOT_TOUCHABLE（否则整个桌面都被它吃掉，电视无法操作），
     * 由这个小窗口接收触摸后手动转发给 WebView.dispatchTouchEvent。
     */
    View touchView;
    WindowManager.LayoutParams tlp;
    /** 应用自己的页面 / 设置窗口在前台时，触摸层让开 */
    boolean touchDisabled = false;
    /** 上一次同步触摸层的窗口参数，用于节流 */
    private int tX = -9999, tY = -9999, tW = -9999, tH = -9999;
    /** 长按已接管本次手势：后续事件不再转发，避免渲染层当成一次点击 */
    boolean longFired = false;
    ToneGenerator tone;

    float touchX, touchY, startX, startY;
    int petX = -1, petY = -1, petW = 0, petH = 0;
    WebView setWeb;
    View setRoot;
    /** 当前打开的小窗口页面名（about.html / settings.html …），用于把 OTA 状态推给关于页 */
    volatile String pageKind = "";
    boolean dragging = false;
    final Runnable longPress = new LongPressTask(this);

    /* ---- OTA 状态机 ---- */
    private volatile boolean otaBusy = false;
    private volatile String otaNotes = "";
    private volatile OtaUpdater.Info otaInfo = null;

    /**
     * aerial 主页 dock 站立：悬浮窗口整体上移的物理像素数。
     * 由 DockWatchService 识别到的 dock 上沿算出；非主页为 0（贴底）。
     * 平移整个窗口而非改渲染层地面，可让猫/人/嘿咻三形态及栖息(perch)态一起跟随。
     */
    volatile int dockOffset = 0;
    /** 当前动画的目标偏移；动画未结束时目标不变就不打断 */
    private int dockTarget = -1;
    /** 窗口上下移动的平滑动画（旧版同款 ValueAnimator 700ms） */
    private ValueAnimator dockAnim;
    final Runnable dockPoll = new DockPollTask(this);

    public static boolean isRunning() { return running; }

    /** 桌宠在跑时，设置入口走悬浮层窗口（避免普通 Activity 被电视看门狗杀掉） */
    static boolean openSettingsWindowIfRunning() {
        PetService s = instance;
        if (s == null) return false;
        s.showSettingsWindow();
        return true;
    }

    /** 应用自己的页面在前台时调用：触摸层让开，桌宠仍可见 */
    static void setTouchable(boolean touchable) {
        PetService s = instance;
        if (s == null) return;
        s.ui.post(new TouchableTask(s, touchable));
    }

    static class TouchableTask implements Runnable {
        private final PetService svc;
        private final boolean touchable;
        TouchableTask(PetService s, boolean t) { svc = s; touchable = t; }
        @Override public void run() {
            try {
                svc.touchDisabled = !touchable;
                svc.syncTouchWindow();
                // 应用自己的页面在前台时暂停桌宠渲染，降低内存/CPU 占用（智慧屏会清理后台）
                if (svc.web != null) {
                    if (touchable) svc.web.onResume(); else svc.web.onPause();
                }
            } catch (Exception ignored) {}
        }
    }

    static class LongPressTask implements Runnable {
        private final PetService svc;
        LongPressTask(PetService s) { svc = s; }
        @Override public void run() {
            if (svc.dragging || svc.longFired || svc.web == null) return;
            // Mac 版右键菜单只在桌宠身上弹出：用渲染层上报的 pet-box 判定。
            // pet-box 是渲染层 CSS 坐标，触摸是设备坐标，需按 PET_ZOOM 换算到同一坐标系。
            if (svc.petX >= 0) {
                float sx = svc.startX / PET_ZOOM;
                // startY 是屏幕坐标，窗口上移了 dockOffset，换算回渲染层坐标要补回
                float sy = (svc.startY + svc.dockOffset) / PET_ZOOM;
                float m = 40f;
                boolean inside = sx >= svc.petX - m && sx <= svc.petX + svc.petW + m
                        && sy >= svc.petY - m && sy <= svc.petY + svc.petH + m;
                if (!inside) return;
            }
            svc.dragging = true;
            svc.longFired = true;
            // 本次手势已被长按接管：给渲染层发一个 CANCEL，避免它把抬手当成一次点击
            svc.cancelWebGesture();
            svc.beep();
            svc.emit("pet-longpress", "{}");
        }
    }

    /** 长按/遥控器呼出菜单时的提示音 */
    void beep() {
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 88);
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 140);
        } catch (Throwable ignored) {}
    }

    /** 由遥控器按键监听（KeyWatchService）调用：直接弹出桌宠菜单 */
    static boolean triggerMenu() {
        PetService s = instance;
        if (s == null || s.web == null) return false;
        Log.i(TAG, "menu triggered by remote key");
        s.beep();
        s.emit("pet-longpress", "{}");
        return true;
    }

    static boolean isMenuOpen() { return menuOpen && instance != null; }

    /** 遥控器方向键 / 确认 / 返回 -> 渲染层菜单导航 */
    static boolean navMenu(String dir) {
        PetService s = instance;
        if (s == null || s.web == null) return false;
        s.ui.post(new NavTask(s, dir));
        return true;
    }

    static class NavTask implements Runnable {
        private final PetService svc;
        private final String dir;
        NavTask(PetService s, String d) { svc = s; dir = d; }
        @Override public void run() {
            try {
                String js = "(function(){try{var r=(window.__xhnav?window.__xhnav('" + dir
                        + "'):'no-fn');XHNative.log('xhnav " + dir + " -> '+r);}"
                        + "catch(e){XHNative.log('xhnav fail '+e.message);}})()";
                svc.web.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        }
    }

    static class WebClient extends WebViewClient {
        private final PetService svc;
        WebClient(PetService s) { svc = s; }
        @Override public void onPageFinished(WebView view, String url) {
            Log.i(TAG, "page finished: " + url);
            svc.ui.postDelayed(new NotifyReady(svc), 300);
            // 等价 Mac 主进程加载完成后 webContents.send('settings', settings)
            svc.ui.postDelayed(new PushSettings(svc), 900);
        }
    }

    static class PushSettings implements Runnable {
        private final PetService svc;
        PushSettings(PetService s) { svc = s; }
        @Override public void run() {
            try {
                svc.emit("settings", PetSettings.store().merged(svc).toString());
                Log.i(TAG, "settings pushed");
            } catch (Exception e) { Log.e(TAG, "push settings failed", e); }
        }
    }

    static class NotifyReady implements Runnable {
        private final PetService svc;
        NotifyReady(PetService s) { svc = s; }
        @Override public void run() { svc.emit("web-ready", "{}"); }
    }

    /**
     * 小触摸窗口的触摸处理：识别长按/拖拽，其余事件原样转发给不可触摸的 WebView。
     * 因为 WebView 铺满屏幕且位于窗口原点，设备 raw 坐标就是它的本地坐标。
     */
    static class TouchHandler implements View.OnTouchListener {
        private final PetService svc;
        TouchHandler(PetService s) { svc = s; }
        @Override public boolean onTouch(View v, MotionEvent e) {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                svc.startX = e.getRawX(); svc.startY = e.getRawY();
                svc.dragging = false;
                svc.longFired = false;
                svc.ui.removeCallbacks(svc.longPress);
                svc.ui.postDelayed(svc.longPress, 600);
            } else if (act == MotionEvent.ACTION_MOVE) {
                float dx = e.getRawX() - svc.startX, dy = e.getRawY() - svc.startY;
                if (Math.abs(dx) > 16 || Math.abs(dy) > 16) {
                    svc.dragging = true;
                    svc.ui.removeCallbacks(svc.longPress);
                }
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                svc.ui.removeCallbacks(svc.longPress);
                if (act == MotionEvent.ACTION_UP) svc.dragging = false;
                // 拖拽时不动窗口（避免手势坐标基准漂移），抬手后统一对齐一次
                svc.ui.post(new SyncTouchTask(svc));
            }
            // 长按已接管手势：不再转发，等抬手后自然结束
            if (!svc.longFired) svc.forwardTouch(e, false);
            return true;
        }
    }

    /** 把触摸事件转发给渲染层 WebView（窗口本身不可触摸，只能手动派发） */
    void forwardTouch(MotionEvent e, boolean cancel) {
        if (web == null) { Log.w(TAG, "forwardTouch: web null"); return; }
        MotionEvent ev = null;
        try {
            ev = MotionEvent.obtain(e);
            // 窗口被整体上移了 dockOffset：屏幕事件要补回这段偏移才是 WebView 本地坐标
            ev.setLocation(e.getRawX(), e.getRawY() + dockOffset);
            if (cancel) ev.setAction(MotionEvent.ACTION_CANCEL);
            web.dispatchTouchEvent(ev);
        } catch (Throwable t) {
            Log.w(TAG, "forwardTouch fail: " + t);
        } finally {
            if (ev != null) { try { ev.recycle(); } catch (Exception ignored) {} }
        }
    }

    /** 取消渲染层正在进行的点击（长按接管时用） */
    void cancelWebGesture() {
        try {
            if (web == null) return;
            MotionEvent ev = MotionEvent.obtain(android.os.SystemClock.uptimeMillis(),
                    android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL,
                    startX, startY, 0);
            web.dispatchTouchEvent(ev);
            ev.recycle();
        } catch (Throwable ignored) {}
    }

    /** 按桌宠包围盒（或菜单打开时全屏）调整触摸层窗口，位置没变就不动，避免频繁 updateViewLayout */
    void syncTouchWindow() {
        if (touchView == null || tlp == null) return;
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getMetrics(dm);
            int sw = dm.widthPixels;
            int sh = (lp != null && lp.height > 0) ? lp.height : dm.heightPixels;
            boolean disabled = touchDisabled || (petX < 0 && !menuOpen);

            int nx, ny, nw, nh;
            if (menuOpen) {
                // 菜单项沿桌宠四周扇形排开，接管整屏才能点到外围项
                nx = 0; ny = 0; nw = sw; nh = sh;
            } else if (petX >= 0) {
                // 只盖住桌宠本体 + 一点余量：别的地方触摸要能透给电视桌面
                int padX = 26, padTop = 26, padBottom = 26;
                int px = Math.round(petX * PET_ZOOM);
                // 窗口整体上移了 dockOffset，桌宠在屏幕上的 y 也跟着上移
                int py = Math.round(petY * PET_ZOOM) - dockOffset;
                int pw = Math.round(petW * PET_ZOOM);
                int ph = Math.round(petH * PET_ZOOM);
                nx = Math.max(0, px - padX);
                ny = Math.max(0, py - padTop);
                nw = Math.min(sw - nx, pw + padX * 2);
                nh = Math.min(sh - ny, ph + padTop + padBottom);
            } else {
                // 还没拿到桌宠位置：先用小尺寸占位并保持不可触摸
                nx = 0; ny = 0; nw = Math.min(sw, 320); nh = Math.min(sh, 360);
            }
            if (nw < 80) nw = 80;
            if (nh < 80) nh = 80;

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
            if (disabled) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

            boolean same = nx == tX && ny == tY && nw == tW && nh == tH
                    && ((tlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) == disabled;
            if (same) return;

            tX = nx; tY = ny; tW = nw; tH = nh;
            tlp.x = nx; tlp.y = ny; tlp.width = nw; tlp.height = nh; tlp.flags = flags;
            wm.updateViewLayout(touchView, tlp);
        } catch (Exception e) {
            Log.w(TAG, "syncTouchWindow failed: " + e);
        }
    }

    static class SyncTouchTask implements Runnable {
        private final PetService svc;
        SyncTouchTask(PetService s) { svc = s; }
        @Override public void run() { svc.syncTouchWindow(); }
    }

    /**
     * 定时读取 DockWatchService 识别到的 dock 上沿，平移整个悬浮窗口：
     *   - aerial 主页底部单行 dock：窗口上移 (窗口高 - dock上沿 + 抬升)，垫子完整落在 dock 面板上方
     *   - 程序列表(apps)/屏保(none)/其他应用：上移量 0，窗口归位桌宠贴回底边
     * 用窗口平移而不是改渲染层地面，三形态与 perch 栖息态全都自然跟随。
     * 状态变化时走 700ms 平滑动画，不再瞬间跳变。
     */
    static class DockPollTask implements Runnable {
        private final PetService svc;
        DockPollTask(PetService s) { svc = s; }
        @Override public void run() {
            try { svc.applyDockOffset(); } catch (Throwable t) { Log.w(TAG, "dock poll: " + t.getMessage()); }
            svc.ui.postDelayed(svc.dockPoll, 700);
        }
    }

    // 上次推给渲染层的 dock 状态，避免 700ms 轮询重复触发
    private boolean lastDockActive = false;
    private int lastDockTopPx = -1;
    /** 连续"非 dock"的轮询次数：桌面切页/动画期间节点树会瞬断一两帧，不能一次就判定离开 */
    private int dockOffStrikes = 0;

    /**
     * 检测 aerial dock，把上沿坐标推给渲染层，由渲染层的 TvJump 做真跳跃栖息。
     * 不再平移 WebView 窗口（dockOffset 恒 0）——猫/球走 TvJump 抛物线跳跃，
     * 人形态在渲染层 sitOn 直接站上，嘿咻抬地面。触摸层靠 pet-box 包围盒自动跟随。
     */
    void applyDockOffset() {
        int topPx = DockWatchService.dockTop();   // dock 上沿物理 y；非主页为 -1
        boolean active = topPx > 0;
        if (!active && lastDockActive) {
            // 刚起的跳跃最怕这个：切页瞬间扫到一次 none 就会 abort，猫又掉回地面。
            // 连续 2 次（约 0.7~1.4s）都读不到 dock 才算真的离开。
            if (++dockOffStrikes < 2) return;
        } else {
            dockOffStrikes = 0;
        }
        if (active == lastDockActive && (!active || Math.abs(topPx - lastDockTopPx) < 2)) return;
        lastDockActive = active;
        lastDockTopPx = topPx;
        if (web == null) return;

        // 物理 px → CSS px：原生用 setInitialScale(150) 放大，CSS 尺寸 = 物理 / PET_ZOOM
        float topCss = active ? (topPx / PET_ZOOM) : -1f;
        String js = "(function(){try{var r=window.__xhDock?window.__xhDock("
                + (active ? String.format(java.util.Locale.US, "%.1f", topCss) : "-1")
                + "," + (active ? "true" : "false")
                + "):'no-fn';XHNative.log('dock-js -> '+r);}catch(e){XHNative.log('dock-js fail '+e.message);}})()";
        try {
            web.evaluateJavascript(js, null);
            Log.i(TAG, "dock render jump: active=" + active + " topPx=" + topPx
                    + " topCss=" + String.format(java.util.Locale.US, "%.1f", topCss));
        } catch (Throwable t) {
            Log.w(TAG, "dock js push fail: " + t.getMessage());
        }

        // 窗口平移已停用：猫/球由渲染层 TvJump 真跳、人形 sitOn 站上，全部在渲染层完成。
        // requestDockTranslate 仅作极端回退保留（shim 不再主动调用）。
    }

    /** shim 供嘿咻形态（及极端回退）调用：把整个悬浮窗口平移到 dock 上沿 */
    void requestDockTranslate(int topPx) {
        int want = (topPx > 0 && lp != null && lp.height > 0)
                ? Math.max(0, lp.height - topPx + DOCK_STAND_LIFT) : 0;
        requestDockOffset(want);
    }

    /**
     * 直接把窗口上移指定物理像素（嘿咻形态用）。
     * 嘿咻的"洞"是挖在 canvas 里的，落在 dock 上时 y 本来就已经抬高，
     * 只能按"洞的地面还差多少"来算偏移，不能按屏幕底边算。
     */
    void requestDockOffset(int want) {
        if (want < 0) want = 0;
        if (want == dockOffset) return;
        Log.i(TAG, "dock offset " + dockOffset + " -> " + want);
        if (dockAnim != null) { try { dockAnim.cancel(); } catch (Exception ignored) {} dockAnim = null; }
        int from = dockOffset;
        try {
            ValueAnimator a = ValueAnimator.ofInt(from, want);
            if (want > from) {
                // 往上"蹦"上 dock：略微过冲再落稳，读起来是一次跳跃而不是电梯
                a.setDuration(620);
                a.setInterpolator(new OvershootInterpolator(1.15f));
            } else {
                a.setDuration(520);
                a.setInterpolator(new DecelerateInterpolator(1.4f));
            }
            a.addUpdateListener(new DockAnimTask(this));
            a.start();
            dockAnim = a;
            dockTarget = want;
        } catch (Throwable t) {
            Log.w(TAG, "dock translate anim fail: " + t.getMessage());
            setDockOffset(want);
        }
    }

    /** 动画每一帧把窗口挪到指定偏移，并同步触摸层 */
    void setDockOffset(int v) {
        dockOffset = v;
        if (lp == null || root == null || wm == null) return;
        try {
            lp.y = -v;
            wm.updateViewLayout(root, lp);
        } catch (Exception e) {
            Log.w(TAG, "dock updateViewLayout: " + e);
        }
        syncTouchWindow();
    }

    /** 人形态平移请求（静态类，避免 d8 匿名类 NPE）：回到 UI 线程执行窗口平移 */
    static class DockTranslateTask implements Runnable {
        private final PetService svc;
        private final int topPx;
        DockTranslateTask(PetService s, int t) { svc = s; topPx = t; }
        @Override public void run() {
            try { svc.requestDockTranslate(topPx); } catch (Throwable ignored) {}
        }
    }

    /** 嘿咻形态：直接把窗口平移到指定偏移（静态类，避开 d8 对匿名类的 NPE） */
    static class DockOffsetTask implements Runnable {
        private final PetService svc;
        private final int px;
        DockOffsetTask(PetService s, int p) { svc = s; px = p; }
        @Override public void run() {
            try { svc.requestDockOffset(px); } catch (Throwable ignored) {}
        }
    }

    /** ValueAnimator 更新回调必须是 static class，匿名类会触发 d8 的 NPE */
    static class DockAnimTask implements ValueAnimator.AnimatorUpdateListener {
        private final PetService svc;
        DockAnimTask(PetService s) { svc = s; }
        @Override public void onAnimationUpdate(ValueAnimator a) {
            Object val = a.getAnimatedValue();
            if (val instanceof Integer) svc.setDockOffset((Integer) val);
        }
    }

    /** 「回主页」复核：无障碍的 HOME 动作返回 true 不代表真的回到了桌面，700ms 后确认一次 */
    static class HomeCheck implements Runnable {
        private final PetService svc;
        private final String from;
        HomeCheck(PetService s, String f) { svc = s; from = f == null ? "" : f; }
        @Override public void run() {
            String p = KeyWatchService.topPackage();
            if (p.length() > 0 && KeyWatchService.isLauncherLike(p)) {
                Log.i(TAG, "home reached, top=" + p);
                return;
            }
            if (p.length() > 0 && !p.equals(from) && !p.equals(svc.getPackageName())) {
                // 已经切到第三个应用了，说明 HOME 生效过，不再插手
                Log.i(TAG, "home seems ok, top=" + p);
                return;
            }
            Log.i(TAG, "home not reached (top=" + p + "), force launcher");
            svc.launchLauncher();
        }
    }

    /** aerial 待机主页：电视上真正的「主页」那一屏（航拍/风景 + 底部 dock） */
    static final String AERIAL_PKG = "app.orchard.tv";
    static final String AERIAL_CLS = "app.orchard.tv.MainActivity";

    /** 拉起 aerial 主页。它不是 HOME 应用，必须按组件名显式启动。 */
    boolean launchAerial() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.setComponent(new android.content.ComponentName(AERIAL_PKG, AERIAL_CLS));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
            Log.i(TAG, "goHome via aerial " + AERIAL_PKG);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "launchAerial fail: " + e);
            return false;
        }
    }

    /**
     * 显式拉起电视桌面应用。
     * 桌面包名从无障碍事件里嗅探（KeyWatchService.homeTarget()），
     * 嗅探不到就扫已安装应用里名字像桌面的（launcher / dlife / smartcloud）。
     */
    void launchLauncher() {
        try {
            String[] t = KeyWatchService.homeTarget();
            if (t != null && startHomePackage(t[0])) return;

            String best = null, other = null;
            java.util.List<android.content.pm.PackageInfo> all = getPackageManager().getInstalledPackages(0);
            for (int i = 0; i < all.size(); i++) {
                String p = all.get(i).packageName;
                if (!KeyWatchService.isLauncherLike(p)) continue;
                String lp = p.toLowerCase();
                boolean strong = lp.contains("launcher") || lp.contains("dlife") || lp.contains("smartcloud");
                if (strong) { if (best == null) best = p; }
                else if (other == null) other = p;
            }
            if (best != null && startHomePackage(best)) return;
            if (other != null && startHomePackage(other)) return;

            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
            Log.i(TAG, "goHome last resort: CATEGORY_HOME");
        } catch (Throwable e) {
            Log.w(TAG, "launchLauncher fail", e);
        }
    }

    /** 用启动入口拉起某个包（桌面应用一般都有 CATEGORY_LAUNCHER 入口） */
    private boolean startHomePackage(String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) {
                String[] t = KeyWatchService.homeTarget();
                if (t != null && pkg.equals(t[0]) && t[1].length() > 0) {
                    i = new Intent(Intent.ACTION_MAIN)
                            .setComponent(new android.content.ComponentName(pkg, t[1]));
                }
            }
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
            Log.i(TAG, "goHome via launcher " + pkg);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "startHomePackage(" + pkg + ") fail", e);
            return false;
        }
    }

    /** 建立触摸层窗口（一个极小的透明 View，随桌宠移动） */
    private void buildTouchLayer() {
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        touchView = new View(this);
        touchView.setBackgroundColor(0x00000000);
        tlp = new WindowManager.LayoutParams(320, 360, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        tlp.gravity = Gravity.TOP | Gravity.LEFT;
        tlp.x = 0; tlp.y = 0;
        touchView.setOnTouchListener(new TouchHandler(this));
        try {
            wm.addView(touchView, tlp);
            tX = -9999; tY = -9999; tW = -9999; tH = -9999;
            Log.i(TAG, "touch layer added");
        } catch (Exception e) {
            Log.e(TAG, "touch layer failed", e);
            touchView = null;
        }
    }

    /** JS -> 原生桥 */
    static class JsBridge {
        private final PetService svc;
        JsBridge(PetService s) { svc = s; }

        @JavascriptInterface public void log(String msg) { Log.i(TAG, "[js] " + msg); }

        /** 同步读取 assets 下的二进制文件，返回 Base64（供 WebAudio 解码）。 */
        @JavascriptInterface public String readBytes(String path) {
            String p = normalizePath(path);
            try {
                java.io.InputStream in = svc.getAssets().open("web/" + p);
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                Log.w(TAG, "readBytes miss: " + p);
                return null;
            }
        }

        private static String normalizePath(String path) {
            String p = path == null ? "" : path;
            p = p.replace("file:///android_asset/web/", "");
            p = p.replace("file:///android_asset/", "");
            while (p.startsWith("./") || p.startsWith("../")) {
                p = p.startsWith("../") ? p.substring(3) : p.substring(2);
            }
            if (p.startsWith("/")) p = p.substring(1);
            return p;
        }

        /** 同步读取 assets 下的文本文件（JSON 等）。返回 null 表示不存在。 */
        @JavascriptInterface public String readFile(String path) {
            String p = normalizePath(path);
            // 去掉 file:// 前缀与相对路径符号，统一到 web/ 目录下
            p = p.replace("file:///android_asset/web/", "");
            p = p.replace("file:///android_asset/", "");
            while (p.startsWith("./") || p.startsWith("../")) {
                p = p.startsWith("../") ? p.substring(3) : p.substring(2);
            }
            if (p.startsWith("/")) p = p.substring(1);
            // 渲染层写过的状态文件（pos.json 等）优先，用于重启后恢复形态/位置
            try {
                java.io.File st = new java.io.File(new java.io.File(svc.getExternalFilesDir(null), "state"),
                        new java.io.File(p).getName());
                if (st.exists() && st.isFile()) {
                    java.io.FileInputStream sin = new java.io.FileInputStream(st);
                    java.io.ByteArrayOutputStream sbos = new java.io.ByteArrayOutputStream();
                    byte[] sb = new byte[8192]; int sn;
                    while ((sn = sin.read(sb)) > 0) sbos.write(sb, 0, sn);
                    sin.close();
                    return new String(sbos.toByteArray(), "UTF-8");
                }
            } catch (Exception ignored) {}
            // 调试热覆盖：/sdcard/Android/data/<pkg>/files/override/ 下的同名文件优先
            try {
                java.io.File ov = new java.io.File(svc.getExternalFilesDir(null), "override/" + p);
                if (ov.exists() && ov.isFile()) {
                    java.io.FileInputStream oin = new java.io.FileInputStream(ov);
                    java.io.ByteArrayOutputStream obos = new java.io.ByteArrayOutputStream();
                    byte[] ob = new byte[8192]; int on;
                    while ((on = oin.read(ob)) > 0) obos.write(ob, 0, on);
                    oin.close();
                    return new String(obos.toByteArray(), "UTF-8");
                }
            } catch (Exception ignored) {}
            try {
                java.io.InputStream in = svc.getAssets().open("web/" + p);
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return new String(bos.toByteArray(), "UTF-8");
            } catch (Exception e) {
                Log.w(TAG, "readFile miss: " + p);
                return null;
            }
        }

        /** 渲染层直接写文件（Mac 版有 node 集成）：落到应用外部状态目录 */
        @JavascriptInterface public void writeFile(String path, String text) {
            String base = new java.io.File(path == null ? "state.json" : path).getName();
            try {
                java.io.File dir = new java.io.File(svc.getExternalFilesDir(null), "state");
                if (!dir.exists()) dir.mkdirs();
                java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, base));
                out.write((text == null ? "" : text).getBytes("UTF-8"));
                out.close();
                Log.i(TAG, "writeFile " + base + " " + (text == null ? 0 : text.length()));
            } catch (Exception e) { Log.e(TAG, "writeFile fail", e); }
        }

        @JavascriptInterface public void send(String channel, String payload) {
            Log.d(TAG, "IPC send: " + channel);
            svc.handleIpc(channel, payload);
        }

        @JavascriptInterface public String sendSync(String channel, String payload) {
            Log.d(TAG, "IPC sendSync: " + channel);
            return svc.handleIpcSync(channel, payload);
        }

        @JavascriptInterface public String getScreen() {
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            svc.wm.getDefaultDisplay().getMetrics(m);
            int h = (svc.lp != null && svc.lp.height > 0) ? svc.lp.height : m.heightPixels;
            // 视口被 initialScale 压缩过：上报渲染层的逻辑尺寸 = 设备尺寸 / PET_ZOOM。
            // 宽度再收 24（逻辑 px）：桌宠贴到右边时身体/尾巴不会被屏幕边缘裁掉。
            return "{\"width\":" + (Math.round(m.widthPixels / PET_ZOOM) - 24)
                    + ",\"height\":" + Math.round(h / PET_ZOOM)
                    + ",\"scale\":" + m.density + "}";
        }

        @JavascriptInterface public void vibrate(long ms) {
            android.os.Vibrator v = (android.os.Vibrator) svc.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(ms);
        }

        @JavascriptInterface public void openUrl(String url) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                svc.startActivity(i);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public void close() { svc.stopSelf(); }

        /** 打开 Mac 版设置页：在悬浮层内新开一个窗口（等价 Mac 的 settings BrowserWindow） */
        @JavascriptInterface public void openSettings() { svc.showSettingsWindow(); }

        /** 打开 Mac 版其它页面（about.html / welcome.html 等） */
        @JavascriptInterface public void openPage(String page) { svc.showSettingsWindow(page); }

        /** 菜单「躲起来」：停掉悬浮服务 */
        @JavascriptInterface public void hidePet() { svc.stopSelf(); }

        /** 人形态兜底：渲染层不跳（TvJump 精灵帧只对猫/球正确），
         *  改为原生平移整个窗口到 dock 上沿。topPx 是物理像素。
         *  注意：Runnable 必须用静态类，匿名类会触发 d8/R8 的 String.length() NPE。 */
        @JavascriptInterface public void dockTranslate(int topPx) {
            svc.ui.post(new DockTranslateTask(svc, topPx));
        }

        /** 嘿咻形态：直接指定窗口上移的物理像素（0 = 归位） */
        @JavascriptInterface public void dockOffset(int px) {
            svc.ui.post(new DockOffsetTask(svc, px));
        }

        /** 菜单「回主页」：回到电视的 aerial 待机主页（风景画面 + 底部 dock 那一屏）
         *  这台电视的「主页」不是 HOME 应用：CATEGORY_HOME 解析到看门狗 app.orchard.tv，
         *  遥控器主页键又落到 cn.dlife.smartcloud.launcher 的应用网格，
         *  真正那屏 aerial 是 app.orchard.tv/.MainActivity，只能显式拉起。
         *  依次尝试：aerial → 无障碍 HOME → 显式拉起桌面。 */
        @JavascriptInterface public void goHome() {
            if (svc.launchAerial()) return;
            boolean a11y = false;
            try { a11y = KeyWatchService.goHome(); } catch (Throwable ignored) {}
            Log.i(TAG, "goHome a11y=" + a11y + " top=" + KeyWatchService.topPackage());
            if (a11y) {
                svc.ui.postDelayed(new HomeCheck(svc, KeyWatchService.topPackage()), 700);
            } else {
                svc.launchLauncher();
            }
        }

        /** 菜单「退出小黑」：停服务并关闭启动页 */
        @JavascriptInterface public void quitApp() {
            svc.stopSelf();
            if (PetLauncherActivity.current != null) {
                PetLauncherActivity.current.finish();
            }
        }

        @JavascriptInterface public void toast(String msg) {
            Toast.makeText(svc.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
        }
    }

    /** 设置页窗口的 JS 桥（与主窗口同一套设置存储） */
    static class SetWinBridge {
        private final PetService svc;
        SetWinBridge(PetService s) { svc = s; }
        @JavascriptInterface public void log(String m) { Log.i(TAG, "[setjs] " + m); }
        @JavascriptInterface public String readFile(String path) {
            try {
                java.io.InputStream in = svc.getAssets().open("web/" + normAsset(path));
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
                return new String(bos.toByteArray(), "UTF-8");
            } catch (Exception e) { return null; }
        }
        @JavascriptInterface public String readBytes(String path) {
            try {
                java.io.InputStream in = svc.getAssets().open("web/" + normAsset(path));
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
                return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) { return null; }
        }
        @JavascriptInterface public void send(String channel, String payload) {
            Log.i(TAG, "[setjs] send " + channel + " :: " + payload);
            if ("about-do".equals(channel)) { svc.onOtaAction(svc.firstArg(payload)); return; }
            if ("about-size".equals(channel)) return; // 悬浮窗全屏，尺寸自适应，忽略
            PetSettings.store().handle(svc, channel, payload);
        }
        @JavascriptInterface public String sendSync(String channel, String payload) {
            Log.i(TAG, "[setjs] sendSync " + channel + " :: " + payload);
            if ("about-state".equals(channel)) return svc.aboutState().toString();
            return PetSettings.store().handle(svc, channel, payload);
        }
        @JavascriptInterface public String getScreen() {
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            svc.wm.getDefaultDisplay().getMetrics(m);
            return "{\"width\":" + m.widthPixels + ",\"height\":" + m.heightPixels + ",\"scale\":" + m.density + "}";
        }
        @JavascriptInterface public void toast(String msg) {
            Toast.makeText(svc.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
        }
        @JavascriptInterface public void close() { svc.closeSettingsWindow(); }
    }

    static String normAsset(String path) {
        String p = path == null ? "" : path;
        p = p.replace("file:///android_asset/web/", "").replace("file:///android_asset/", "");
        while (p.startsWith("./") || p.startsWith("../")) {
            p = p.startsWith("../") ? p.substring(3) : p.substring(2);
        }
        if (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    /** 关闭设置窗口 */
    void closeSettingsWindow() {
        ui.post(new CloseSettingsTask(this));
    }

    static class CloseSettingsTask implements Runnable {
        private final PetService svc;
        CloseSettingsTask(PetService s) { svc = s; }
        @Override public void run() {
            if (svc.setRoot != null) {
                try { svc.wm.removeView(svc.setRoot); } catch (Exception ignored) {}
            }
            if (svc.setWeb != null) {
                try { svc.setWeb.destroy(); } catch (Exception ignored) {}
            }
            svc.setRoot = null; svc.setWeb = null;
            svc.pageKind = "";
            svc.touchDisabled = false;
            svc.syncTouchWindow();
            if (svc.web != null) { try { svc.web.onResume(); } catch (Exception ignored) {} }
        }
    }

    @SuppressWarnings("deprecation")
    void showSettingsWindow() { showSettingsWindow("settings.html"); }

    @SuppressWarnings("deprecation")
    void showSettingsWindow(final String page) {
        ui.post(new OpenSettingsTask(this, page));
    }

    static class OpenSettingsTask implements Runnable {
        private final PetService svc;
        private final String page;
        OpenSettingsTask(PetService s, String p) { svc = s; page = p; }
        @SuppressWarnings("deprecation")
        @Override public void run() {
            if (svc.setRoot != null) return; // 已打开
            WebView w = new WebView(svc);
            WebSettings st = w.getSettings();
            st.setJavaScriptEnabled(true);
            st.setDomStorageEnabled(true);
            st.setAllowFileAccess(true);
            st.setAllowContentAccess(true);
            st.setLoadWithOverviewMode(false);
            st.setUseWideViewPort(false);
            st.setMediaPlaybackRequiresUserGesture(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                st.setAllowFileAccessFromFileURLs(true);
                st.setAllowUniversalAccessFromFileURLs(true);
            }
            w.setBackgroundColor(0xFF1C1C1C);
            w.addJavascriptInterface(new SetWinBridge(svc), "XHNative");

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            svc.wm.getDefaultDisplay().getMetrics(dm);
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(dm.widthPixels, dm.heightPixels, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.OPAQUE);
            p.gravity = Gravity.TOP | Gravity.LEFT;
            svc.setWeb = w; svc.setRoot = w;
            svc.pageKind = page != null ? page.replace(".html", "") : "";
            try {
                svc.wm.addView(w, p);
                w.loadUrl("file:///android_asset/web/renderer/" + page);
                if (svc.web != null) svc.web.onPause();
                // 设置窗口全屏且吃掉触摸，触摸层让开
                svc.touchDisabled = true;
                svc.syncTouchWindow();
                Log.i(TAG, "settings window opened: " + page);
                // 打开「关于」页时顺手查一次更新（等价 Mac 主进程行为）
                if ("about".equals(svc.pageKind)) svc.otaCheck(false, false, false);
            } catch (Exception e) {
                Log.e(TAG, "settings window failed", e);
                svc.setRoot = null; svc.setWeb = null;
            }
        }
    }

    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "PetService onCreate");
        running = true;
        instance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        createNotification();
        buildOverlay();
        otaAutoStartup();
    }

    private void createNotification() {
        String channel = "xiaohei_pet";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(channel, "小黑桌宠", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("桌宠悬浮窗运行中");
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, PetLauncherActivity.class);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flag |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flag);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) b = new Notification.Builder(this, channel);
        else b = new Notification.Builder(this);
        Notification n = b.setSmallIcon(android.R.drawable.ic_menu_myplaces)
                .setContentTitle("小黑桌宠").setContentText("小黑在主页陪你")
                .setContentIntent(pi).setOngoing(true).build();
        startForeground(1001, n);
    }

    @SuppressWarnings("deprecation")
    private void buildOverlay() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setDatabaseEnabled(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            s.setAllowFileAccessFromFileURLs(true);
            s.setAllowUniversalAccessFromFileURLs(true);
        }
        web.setBackgroundColor(0x00000000);
        web.setWebViewClient(new WebClient(this));
        web.addJavascriptInterface(new JsBridge(this), "XHNative");

        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int px = sp.getInt("pet_x", 120);
        int py = sp.getInt("pet_y", 120);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        // Mac 版渲染层把 canvas 当作整块透明桌面使用：菜单以屏幕坐标定位。
        // 因此悬浮 WebView 必须铺满屏幕，桌宠位置由渲染层自己管理。
        // 悬浮窗铺满整屏（含屏幕最底边）：渲染层的"地面"就是窗口底边，
        // 窗口少一个像素桌宠就会悬空，所以这里不能留任何底部间隙。
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        wm.getDefaultDisplay().getMetrics(dm);
        // 关键：这个全屏透明窗口必须永远不接收触摸，否则一旦有人点屏幕，
        // 整个手势会全部交给它，电视桌面就再也收不到触摸（无法操作其他应用）。
        // 真正接收触摸的是下面那个贴着桌宠的小窗口 buildTouchLayer()。
        lp = new WindowManager.LayoutParams(dm.widthPixels, dm.heightPixels - BOTTOM_GAP, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = 0;
        lp.y = 0;
        // 整屏放大：视口按 1/PET_ZOOM 缩小后由 WebView 放大回满屏，桌宠随之变大
        web.setInitialScale(Math.round(PET_ZOOM * 100));
        root = web;
        try { wm.addView(root, lp); } catch (Exception e) {
            Log.e(TAG, "addView failed", e);
            Toast.makeText(this, "无法添加悬浮窗，请检查权限", Toast.LENGTH_LONG).show();
            stopSelf();
            return;
        }
        buildTouchLayer();
        // 启动 dock 站立轮询：aerial 主页窗口整体上移站到 dock 上沿，离开主页归位贴底
        ui.postDelayed(dockPoll, 1200);
        // #z= 让渲染层知道整页被放大了多少倍（见 shim.js 的 dpr 补偿）：
        // 页面按 1.5 倍合成到物理屏，canvas 必须按物理像素绘制，否则素材被拉伸重采样发糊。
        web.loadUrl("file:///android_asset/web/renderer/index.html#z=" + PET_ZOOM);
    }

    private void handleIpc(String channel, String payload) {
        Log.d(TAG, "IPC " + channel + " -> " + payload);
        if ("pet-close".equals(channel)) stopSelf();
        if ("menu-state".equals(channel)) {
            boolean now = payload != null && payload.indexOf("true") >= 0;
            if (now != menuOpen) {
                menuOpen = now;
                Log.i(TAG, "menu open = " + menuOpen);
                ui.post(new SyncTouchTask(this));
            }
        }
        if ("pet-box".equals(channel)) { updatePetBox(payload); }
        if ("save".equals(channel)) {
            // 渲染层每 30 秒快照一次：等价主进程把状态落盘
            PetSettings.store().saveState(this, payload);
        }
    }

    private String handleIpcSync(String channel, String payload) {
        if ("dock-top".equals(channel)) {
            // aerial 主页 dock 上沿（逻辑 y），由无障碍节点树扫描得出；非主页返回 -1。
            // 只有"底部单行 dock"态才上移；程序列表(apps)/屏保(none)一律 -1（贴底）。
            int topPx = DockWatchService.dockTop();
            int dockTop = topPx > 0 ? Math.round(topPx / PET_ZOOM) : -1;
            return "{\"dock\":" + (dockTop > 0) + ",\"dockTop\":" + dockTop
                    + ",\"state\":\"" + DockWatchService.dockState() + "\"}";
        }
        if ("screen-size".equals(channel)) {
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getMetrics(m);
            int h = (lp != null && lp.height > 0) ? lp.height : m.heightPixels;
            return "{\"width\":" + (Math.round(m.widthPixels / PET_ZOOM) - 24)
                    + ",\"height\":" + Math.round(h / PET_ZOOM) + "}";
        }
        if ("is-packaged".equals(channel)) return "true";
        if ("load".equals(channel)) return PetSettings.store().loadState(this);
        if ("save-sync".equals(channel)) {
            PetSettings.store().saveState(this, payload);
            return "true";
        }
        return "null";
    }

    /** 解析渲染层上报的桌宠包围盒：[{x,y,w,h}] */
    private void updatePetBox(String payload) {
        try {
            String p = payload == null ? "" : payload.trim();
            int lb = p.indexOf('{'), rb = p.lastIndexOf('}');
            if (lb < 0 || rb <= lb) return;
            org.json.JSONObject o = new org.json.JSONObject(p.substring(lb, rb + 1));
            int x = o.optInt("x", petX), y = o.optInt("y", petY);
            int w = o.optInt("w", petW), h = o.optInt("h", petH);
            boolean moved = Math.abs(x - petX) > 6 || Math.abs(y - petY) > 6
                    || Math.abs(w - petW) > 6 || Math.abs(h - petH) > 6;
            petX = x; petY = y; petW = w; petH = h;
            // 桌宠在走动：触摸层跟着挪，否则点不到它。
            // 注意本条走的是 WebView 的 JS 桥线程，改窗口必须抛回主线程。
            if (moved && !menuOpen) ui.post(new SyncTouchTask(this));
        } catch (Exception ignored) {}
    }

    // ================================================================ OTA 更新
    // 全部 Runnable/Callback 用 static class，规避当前 d8/R8 对匿名类 String.length() NPE。

    private String firstArg(String payload) {
        if (payload == null) return "";
        try {
            String p = payload.trim();
            if (p.startsWith("[")) {
                org.json.JSONArray a = new org.json.JSONArray(p);
                Object v = a.opt(0);
                return v instanceof String ? (String) v : (v != null ? v.toString() : "");
            }
            if (p.startsWith("\"")) {
                return new org.json.JSONArray("[" + p + "]").optString(0);
            }
            return p;
        } catch (Exception e) { return payload; }
    }

    private org.json.JSONObject otaU(String kind) {
        org.json.JSONObject o = new org.json.JSONObject();
        try { o.put("kind", kind); } catch (Exception ignored) {}
        return o;
    }

    /** JSONObject.put 会抛 checked 异常，包一层便于链式调用 */
    private static org.json.JSONObject put2(org.json.JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (Exception ignored) {}
        return o;
    }

    private String appVersion() { return OtaUpdater.currentVersion(this); }

    /** 顶层 toast（bridge 里也各有一个，这里是给 OTA 状态机用的） */
    void toast(String msg) {
        try { Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show(); }
        catch (Exception ignored) {}
    }

    /** 关于页 invoke('about-state') 的完整状态 */
    org.json.JSONObject aboutState() {
        org.json.JSONObject s = new org.json.JSONObject();
        try {
            org.json.JSONObject old = OtaUpdater.readState(this);
            s.put("version", appVersion());
            s.put("tag", "");
            s.put("demo", false);
            s.put("hasUpdater", true);
            s.put("updater", true);
            s.put("auto", OtaUpdater.autoEnabled(this));
            s.put("notes", otaNotes.length() > 0 ? otaNotes : old.optString("notes", ""));
            s.put("tipOn", false);
            s.put("groups", old.optJSONObject("groups") != null ? old.optJSONObject("groups") : new org.json.JSONObject());
            if (old.has("update")) s.put("update", old.optJSONObject("update"));
            else s.put("update", otaU("latest"));
        } catch (Exception e) { Log.w(TAG, "aboutState " + e.getMessage()); }
        return s;
    }

    private void setOtaUpdate(org.json.JSONObject u) {
        try {
            org.json.JSONObject s = aboutState();
            s.put("update", u);
            OtaUpdater.writeState(this, s);
            pushOtaState(s);
        } catch (Exception ignored) {}
    }

    /** 关于页开着时把新状态推进去；没开就只写文件，下次打开读得到 */
    private void pushOtaState(org.json.JSONObject s) {
        if (!"about".equals(pageKind)) return;
        final String payload = s.toString();
        ui.post(new PushOtaTask(this, payload));
    }

    static class PushOtaTask implements Runnable {
        private final PetService svc;
        private final String payload;
        PushOtaTask(PetService s, String p) { svc = s; payload = p; }
        @Override public void run() {
            WebView w = svc.setWeb;
            if (w == null) return;
            try {
                w.evaluateJavascript("window.__pageEmit&&window.__pageEmit('about'," + payload + ")", null);
            } catch (Exception e) { Log.w(TAG, "pushOta " + e.getMessage()); }
        }
    }

    void onOtaAction(String act) {
        Log.i(TAG, "ota action " + act);
        if ("close".equals(act)) { closeSettingsWindow(); return; }
        if ("show".equals(act)) return; // 「看看更新了什么」由 about.html 自己弹层
        if ("check".equals(act)) otaCheck(true, false, false);
        else if ("install".equals(act)) otaInstall();
        else if ("auto-on".equals(act) || "auto-off".equals(act)) {
            OtaUpdater.setAuto(this, "auto-on".equals(act));
            setOtaUpdate(otaU(aboutState().optJSONObject("update") != null
                    ? aboutState().optJSONObject("update").optString("kind", "latest") : "latest"));
            toast("auto-on".equals(act) ? "已开启自动检查更新" : "已关闭自动检查更新");
        } else if ("unskip".equals(act)) {
            OtaUpdater.setSkipped(this, "");
            String v = otaInfo != null ? otaInfo.version : "";
            setOtaUpdate(put2(otaU("available"),"version", v));
        } else if ("skip".equals(act)) {
            String v = otaInfo != null ? otaInfo.version : "";
            OtaUpdater.setSkipped(this, v);
            setOtaUpdate(put2(otaU("skipped"),"version", v));
        }
    }

    /** 启动后台自动检查（6 小时内不重复），只下载不弹安装 */
    void otaAutoStartup() {
        if (!OtaUpdater.autoEnabled(this)) return;
        if (System.currentTimeMillis() - OtaUpdater.lastCheck(this) < 6 * 60 * 60 * 1000L) return;
        ui.postDelayed(new OtaAutoTask(this), 8000);
    }

    static class OtaAutoTask implements Runnable {
        private final PetService svc;
        OtaAutoTask(PetService s) { svc = s; }
        @Override public void run() { svc.otaCheck(false, true, true); }
    }

    void otaCheck(boolean force, final boolean silent, final boolean autoDownload) {
        if (otaBusy) return;
        if (!force && System.currentTimeMillis() - OtaUpdater.lastCheck(this) < 30 * 60 * 1000L) {
            org.json.JSONObject s = OtaUpdater.readState(this);
            if (s.has("update")) pushOtaState(s);
            return;
        }
        otaBusy = true;
        setOtaUpdate(otaU("checking"));
        Thread t = new Thread(new OtaCheckTask(this, silent, autoDownload));
        t.start();
    }

    static class OtaCheckTask implements Runnable {
        private final PetService svc;
        private final boolean silent;
        private final boolean autoDownload;
        OtaCheckTask(PetService s, boolean si, boolean ad) { svc = s; silent = si; autoDownload = ad; }
        @Override public void run() {
            OtaUpdater.Info info = null;
            String err = null;
            try {
                info = OtaUpdater.fetchManifest(svc);
                if (info == null) err = "所有线路都没拿到版本信息";
            } catch (Exception e) { err = e.getMessage(); }
            final OtaUpdater.Info result = info;
            svc.ui.post(new OtaCheckDoneTask(svc, result, err, silent, autoDownload));
        }
    }

    static class OtaCheckDoneTask implements Runnable {
        private final PetService svc;
        private final OtaUpdater.Info info;
        private final String err;
        private final boolean silent;
        private final boolean autoDownload;
        OtaCheckDoneTask(PetService s, OtaUpdater.Info i, String e, boolean si, boolean ad) {
            svc = s; info = i; err = e; silent = si; autoDownload = ad;
        }
        @Override public void run() {
            svc.otaBusy = false;
            if (info == null) {
                svc.setOtaUpdate(put2(svc.otaU("error"),"message", err != null ? err : "连不上更新服务器"));
                return;
            }
            svc.otaInfo = info;
            svc.otaNotes = info.notes != null ? info.notes : "";
            OtaUpdater.markChecked(svc);
            String cur = svc.appVersion();
            if (!OtaUpdater.isNewer(info.version, cur)) {
                svc.setOtaUpdate(svc.otaU("latest"));
                if (!silent) svc.toast("已是最新版 v" + cur);
                return;
            }
            boolean skipped = info.version.equals(OtaUpdater.skippedVersion(svc));
            org.json.JSONObject u = put2(svc.otaU(skipped ? "skipped" : "available"), "version", info.version);
            if (skipped) put2(u, "skipped", true);
            svc.setOtaUpdate(u);
            if (!silent) svc.toast("发现新版 v" + info.version);
            if (autoDownload && !skipped) svc.otaDownloadOnly(info);
        }
    }

    void otaDownloadOnly(OtaUpdater.Info info) {
        if (otaBusy) return;
        otaBusy = true;
        setOtaUpdate(put2(put2(otaU("downloading"),"version", info.version),"percent", 0));
        new Thread(new OtaDownloadTask(this, info, false)).start();
    }

    void otaInstall() {
        if (otaBusy) return;
        org.json.JSONObject cached = OtaUpdater.readState(this).optJSONObject("update");
        String ver = otaInfo != null ? otaInfo.version
                : (cached != null ? cached.optString("version", "") : "");
        if (ver.length() == 0) { otaCheck(true, false, false); return; }
        java.io.File ready = OtaUpdater.readyApk(this, ver);
        if (ready != null) { installReady(ready, ver); return; }
        if (otaInfo == null) { otaCheck(true, false, false); return; }
        otaBusy = true;
        setOtaUpdate(put2(put2(otaU("downloading"),"version", ver),"percent", 0));
        new Thread(new OtaDownloadTask(this, otaInfo, true)).start();
    }

    static class OtaDownloadTask implements Runnable {
        private final PetService svc;
        private final OtaUpdater.Info info;
        private final boolean installAfter;
        OtaDownloadTask(PetService s, OtaUpdater.Info i, boolean ia) { svc = s; info = i; installAfter = ia; }
        @Override public void run() {
            final String ver = info.version;
            java.io.File f = OtaUpdater.download(svc, info, new OtaProgress(svc, ver));
            svc.ui.post(new OtaDownloadDoneTask(svc, f, ver, installAfter));
        }
    }

    /** 下载进度回调（static class，避免匿名接口实现） */
    static class OtaProgress implements OtaUpdater.Progress {
        private final PetService svc;
        private final String ver;
        OtaProgress(PetService s, String v) { svc = s; ver = v; }
        @Override public void on(int pct, long done, long total) {
            svc.ui.post(new OtaPctTask(svc, ver, pct));
        }
    }

    static class OtaPctTask implements Runnable {
        private final PetService svc;
        private final String ver;
        private final int pct;
        OtaPctTask(PetService s, String v, int p) { svc = s; ver = v; pct = p; }
        @Override public void run() {
            svc.setOtaUpdate(put2(put2(svc.otaU("downloading"), "version", ver), "percent", pct));
        }
    }

    static class OtaDownloadDoneTask implements Runnable {
        private final PetService svc;
        private final java.io.File apk;
        private final String ver;
        private final boolean installAfter;
        OtaDownloadDoneTask(PetService s, java.io.File f, String v, boolean ia) {
            svc = s; apk = f; ver = v; installAfter = ia;
        }
        @Override public void run() {
            svc.otaBusy = false;
            if (apk == null) {
                svc.setOtaUpdate(put2(svc.otaU("error"),"message", "下载失败，所有线路都不通"));
                svc.toast("下载失败，换个网络再试");
                return;
            }
            if (installAfter) svc.installReady(apk, ver);
            else {
                svc.setOtaUpdate(put2(svc.otaU("ready"),"version", ver));
                svc.toast("新版 v" + ver + " 已下载，打开关于页点「现在更新」安装");
            }
        }
    }

    void installReady(java.io.File f, String ver) {
        setOtaUpdate(put2(otaU("installing"),"version", ver));
        if (OtaUpdater.install(this, f)) toast("正在安装 v" + ver + "…");
        else {
            setOtaUpdate(put2(otaU("error"),"message", "这台设备没有可用的安装界面"));
            toast("找不到系统安装界面，请手动安装下载的 APK");
        }
    }

    /** 原生 -> JS */
    void emit(final String channel, final String payload) {
        ui.post(new EmitTask(this, channel, payload));
    }

    static class EmitTask implements Runnable {
        private final PetService svc;
        private final String ch, payload;
        EmitTask(PetService s, String c, String p) { svc = s; ch = c; payload = p; }
        @Override public void run() {
            if (svc.web == null) return;
            String js = "try{window.__xhipc&&window.__xhipc(" + jsStr(ch) + "," + jsStr(payload) + ")}catch(e){console.error('xhipc',e)}";
            svc.web.evaluateJavascript(js, null);
        }
    }

    static String jsStr(String s) {
        if (s == null) return "''";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        if (dockAnim != null) {
            try { dockAnim.cancel(); } catch (Exception ignored) {}
            dockAnim = null;
        }
        if (touchView != null && wm != null) {
            try { wm.removeView(touchView); } catch (Exception ignored) {}
            touchView = null;
        }
        if (tone != null) {
            try { tone.release(); } catch (Exception ignored) {}
            tone = null;
        }
        if (root != null && wm != null) {
            try { wm.removeView(root); } catch (Exception ignored) {}
        }
        if (web != null) {
            web.removeAllViews();
            web.destroy();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
