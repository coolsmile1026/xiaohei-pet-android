package com.deepfish.xiaohei;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * 遥控器长按监听。
 *
 * 电视桌面上没有触摸，遥控器按键默认只发给前台应用（launcher），悬浮层拿不到。
 * 这里用无障碍服务的「按键过滤」通道旁听全局按键：长按 OK/确认键 650ms 弹桌宠菜单，
 * 短按仍然原样透传给 launcher（返回 false），不影响正常操作。
 *
 * 需要在系统设置里勾选「小黑桌宠 按键监听」；也可用 adb 直接开启。
 */
public class KeyWatchService extends AccessibilityService {
    private static final String TAG = "XHPetKey";
    /** 长按判定阈值（毫秒） */
    private static final long HOLD_MS = 650;

    /** 当前连接中的实例（供「回主页」等全局操作使用） */
    private static volatile KeyWatchService inst;

    /** 最近一次看到的电视桌面组件（桌面应用往往不是 CATEGORY_HOME，只能靠事件嗅探记住它） */
    private static volatile String homePkg = "";
    private static volatile String homeCls = "";

    /** 回电视主页：优先走无障碍全局操作（不受后台启动 Activity 限制） */
    static boolean goHome() {
        KeyWatchService s = inst;
        if (s == null) return false;
        try { return s.performGlobalAction(GLOBAL_ACTION_HOME); } catch (Throwable t) { return false; }
    }

    /** 最近缓存在最前台的包名（纯内存，随时可读） */
    static String topPackage() { return topPkgCache; }

    static boolean a11yReady() { return inst != null; }

    /** 嗅探到的电视桌面组件，原生回退直接用 startActivity 拉起它 */
    static String[] homeTarget() {
        String p = homePkg, c = homeCls;
        if (p == null || p.length() == 0) return null;
        return new String[]{p, c == null ? "" : c};
    }

    private static volatile String topPkgCache = "";

    /** 判断某个包名像不像"电视桌面"（看门狗/屏保这些要排除） */
    static boolean isLauncherLike(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase();
        if (p.length() == 0) return false;
        if (p.contains("orchard") || p.contains("guard") || p.contains("watchdog")
                || p.contains("screensaver") || p.contains("protection")) return false;
        return p.contains("launcher") || p.contains("dlife") || p.contains("smartcloud")
                || p.contains("desktop") || p.contains("home");
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean fired = false;
    private int keySeen = 0;
    private final Runnable fireTask = new FireTask(this);

    /** 到点触发：只在电视桌面（或自家界面）上响应，避免看视频时误弹 */
    static class FireTask implements Runnable {
        private final KeyWatchService svc;
        FireTask(KeyWatchService s) { svc = s; }
        @Override public void run() {
            if (!svc.isDesk()) {
                Log.i(TAG, "hold ignored: not on launcher");
                return;
            }
            if (PetService.triggerMenu()) {
                svc.fired = true;
                // 兜底：万一 UP 被系统吞掉，1.2 秒后自动复位，避免之后按键全被误吞
                svc.ui.postDelayed(new ClearFired(svc), 1200);
                Log.i(TAG, "menu triggered by remote hold");
            } else {
                Log.i(TAG, "pet service not running, ignore hold");
            }
        }
    }

    static class ClearFired implements Runnable {
        private final KeyWatchService svc;
        ClearFired(KeyWatchService s) { svc = s; }
        @Override public void run() { svc.fired = false; }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            info.notificationTimeout = 100;
            setServiceInfo(info);
        } catch (Exception e) {
            Log.e(TAG, "setServiceInfo failed", e);
        }
        Log.i(TAG, "connected, filter key events on");
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int act = event.getAction();
        boolean navKey = isNavKey(code);
        // 排障日志：只记前 40 次，避免刷屏（确认按键通道是否通）
        if (keySeen < 40) { keySeen++; Log.i(TAG, "key " + code + " act=" + act + " rc=" + event.getRepeatCount()); }

        // 抬手统一处理：这里必须先复位 fired。
        // 长按出菜单后，UP 会走到「菜单已打开」分支，如果不在这里清标记，
        // fired 会一直为 true，之后的 OK 全被当成「重复 DOWN」吞掉，菜单再也出不来。
        if (act == KeyEvent.ACTION_UP) {
            ui.removeCallbacks(fireTask);
            boolean wasFired = fired;
            fired = false;
            if (PetService.isMenuOpen() && navKey) return true;   // 菜单里吞掉抬手
            if (wasFired) return true;                           // 长按已出菜单，吞掉抬手避免 launcher 当成点击
            if (code == KeyEvent.KEYCODE_MENU) {
                if (isDesk() && PetService.triggerMenu()) return true;
            }
            return false;
        }

        if (act != KeyEvent.ACTION_DOWN) return false;

        // 菜单已打开：方向键环形高亮，OK 确认，返回关闭。全部吞掉，不让 launcher 收到
        if (PetService.isMenuOpen() && navKey) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP) {
                PetService.navMenu("prev");
            } else if (code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                PetService.navMenu("next");
            } else if (code == KeyEvent.KEYCODE_BACK) {
                PetService.navMenu("back");
            } else if (event.getRepeatCount() == 0) {
                PetService.navMenu("ok");
            }
            return true;
        }

        boolean isOk = code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                || code == KeyEvent.KEYCODE_BUTTON_A;

        if (isOk) {
            if (fired) return true;              // 已长按触发：吞掉后续重复 DOWN
            if (event.getRepeatCount() == 0) {
                ui.removeCallbacks(fireTask);
                ui.postDelayed(fireTask, HOLD_MS);
            }
            return false;                        // 正常按下照旧下发给 launcher
        }
        return false;
    }

    private static boolean isNavKey(int code) {
        return code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP
                || code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A
                || code == KeyEvent.KEYCODE_BACK;
    }

    /**
     * 当前最前台窗口是不是电视桌面／自家界面。
     * 注意：不能在按键回调里 getRootInActiveWindow()——那是跨进程查询，
     * 慢一点就会被系统的按键分发线程判超时并把这套服务跳过（之后再也收不到按键）。
     * 这里改用 onAccessibilityEvent 缓存的包名，纯内存判断。
     */
    private volatile String topPkg = "";

    private boolean isDesk() {
        String p = topPkg == null ? "" : topPkg.toLowerCase();
        if (p.length() == 0) return true;
        if (p.equals(getPackageName())) return true;
        // 本机电视主页是 com.telecom.video（天翼超高清），各家盒子可能不同，都放进白名单
        if (p.equals("com.telecom.video") || p.equals("cn.dlife.smartcloud.launcher")) return true;
        return p.contains("launcher") || p.contains("smartcloud") || p.contains("dlife");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event != null && event.getPackageName() != null) {
                topPkg = event.getPackageName().toString();
                topPkgCache = topPkg;
                // 顺手记住电视桌面的组件：本机桌面是 cn.dlife.smartcloud.launcher，
                // 它不在 CATEGORY_HOME 里，"回主页"只能显式拉起这个组件。
                if (isLauncherLike(topPkg)) {
                    homePkg = topPkg;
                    CharSequence c = event.getClassName();
                    if (c != null) homeCls = c.toString();
                }
            }
        } catch (Exception ignored) {}
    }

    @Override public void onInterrupt() { }

    @Override public boolean onUnbind(Intent intent) {
        inst = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        inst = null;
        super.onDestroy();
    }

}
