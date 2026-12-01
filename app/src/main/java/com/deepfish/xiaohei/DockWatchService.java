package com.deepfish.xiaohei;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * aerial 主页 dock 识别（移植自旧版 DockWatchService）。
 *
 * 与 KeyWatchService（按键过滤）分开：本服务只做节点树扫描。
 * Android 对"按键过滤型"无障碍服务不给节点树访问（capabilities 只有 8），
 * 所以必须用独立服务，XML 里 canRetrieveWindowContent=true 才拿得到 getRootInActiveWindow()。
 *
 * 判定规则（照搬旧版）：
 *   - root.packageName 必须是 app.orchard.tv，否则 none
 *   - 收集所有可聚焦图标框（110<=w<341, 60<=h<241），按 top 分行（相邻差<=24）
 *   - 图标行 = 3~10 个图标且横向跨度>=50%屏宽
 *   - >=2 行 = apps（程序列表页）→ 贴底
 *   - 恰好 1 行且 top>55%屏高 = dock（主页底部图标栏）→ 桌宠站到该行上沿
 *   - 其余（含屏保，无节点） = none → 贴底
 */
public class DockWatchService extends AccessibilityService {
    private static final String TAG = "XHPetDock";
    private static final String AERIAL_PKG = "app.orchard.tv";
    private static final long POLL_MS = 1500;

    /** dock 状态：dock / apps / none；dockTop 是 dock 图标上沿的物理 y（>0 有效） */
    private static volatile String dockState = "none";
    private static volatile int dockTop = -1;
    private static volatile long dockAt = 0;

    static String dockState() { return dockState; }

    /** 返回 dock 上沿物理 y；非 dock 态或超过 6 秒没刷新则返回 -1（桌宠贴底） */
    static int dockTop() {
        if (!"dock".equals(dockState) || dockTop <= 0) return -1;
        if (System.currentTimeMillis() - dockAt > 6000) return -1;
        return dockTop;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable scanTask = new ScanTask(this);
    private int logN = 0;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "connected");
        handler.removeCallbacks(scanTask);
        handler.postDelayed(scanTask, 700);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 收到 aerial 的窗口变化就加速扫描一次（比定时轮询更跟手）
        try {
            if (event != null && event.getPackageName() != null
                    && AERIAL_PKG.equals(event.getPackageName().toString())) {
                handler.removeCallbacks(scanTask);
                handler.postDelayed(scanTask, 200);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacks(scanTask);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(scanTask);
        super.onDestroy();
    }

    /* ==================== 节点树扫描 ==================== */

    private static final class Box {
        final int l, t, r, b;
        Box(int l, int t, int r, int b) { this.l = l; this.t = t; this.r = r; this.b = b; }
        int cx() { return (l + r) / 2; }
    }

    private static final class Row {
        final int anchorTop;
        final List<Box> boxes = new ArrayList<Box>();
        Row(int anchorTop) { this.anchorTop = anchorTop; }
        int top() { int m = Integer.MAX_VALUE; for (Box b : boxes) m = Math.min(m, b.t); return m; }
        int left() { int m = Integer.MAX_VALUE; for (Box b : boxes) m = Math.min(m, b.l); return m; }
        int right() { int m = 0; for (Box b : boxes) m = Math.max(m, b.r); return m; }
    }

    private static final class ScanTask implements Runnable {
        private final DockWatchService svc;
        ScanTask(DockWatchService s) { svc = s; }
        @Override public void run() {
            try { svc.scanNow(); } catch (Throwable t) { Log.w(TAG, "scan fail: " + t.getMessage()); }
            svc.handler.postDelayed(svc.scanTask, POLL_MS);
        }
    }

    private void scanNow() {
        AccessibilityNodeInfo root = null;
        try { root = getRootInActiveWindow(); } catch (Throwable t) { root = null; }
        if (root == null) {
            if (logN++ < 10) Log.i(TAG, "scan root=null");
            publish("none", -1, 0);
            return;
        }
        try {
            CharSequence pkg = root.getPackageName();
            String pkgS = pkg == null ? "" : pkg.toString();
            if (!AERIAL_PKG.equals(pkgS)) {
                if (logN++ < 10) Log.i(TAG, "scan rootPkg=" + pkgS + " (not aerial)");
                publish("none", -1, 0);
                return;
            }

            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = getResources().getDisplayMetrics().heightPixels;
            List<Box> boxes = new ArrayList<Box>(48);
            try { collect(root, boxes, 0); } catch (Throwable t) { Log.w(TAG, "collect fail: " + t.getMessage()); }

            // 按 top 排序（选择排序，避开 Comparator/R8 bug）
            for (int i = 0; i < boxes.size(); i++) {
                int min = i;
                for (int j = i + 1; j < boxes.size(); j++) {
                    if (boxes.get(j).t < boxes.get(min).t) min = j;
                }
                if (min != i) { Box tmp = boxes.get(i); boxes.set(i, boxes.get(min)); boxes.set(min, tmp); }
            }
            // 分行：相邻 top 差 <= 24px
            List<Row> rows = new ArrayList<Row>();
            Row last = null;
            for (Box b : boxes) {
                if (last == null || Math.abs(last.anchorTop - b.t) > 24) {
                    last = new Row(b.t);
                    rows.add(last);
                }
                last.boxes.add(b);
            }
            // 图标行：3~10 个图标，横向跨度 >= 50% 屏宽
            List<Row> iconRows = new ArrayList<Row>();
            for (Row r : rows) {
                int size = r.boxes.size();
                if (size >= 3 && size < 11 && (r.right() - r.left()) >= sw * 0.5 && r.top() > 0) {
                    iconRows.add(r);
                }
            }

            String state;
            int iconTop = -1, count = 0;
            if (iconRows.size() >= 2) {
                state = "apps";                       // 程序列表（多行图标）
            } else if (iconRows.size() == 1 && iconRows.get(0).top() > sh * 0.55) {
                Row row = iconRows.get(0);
                state = "dock";                       // 主页底部 dock（单行图标且在屏幕下方）
                iconTop = row.top();
                count = row.boxes.size();
            } else {
                state = "none";                       // 屏保等
            }
            if (logN++ < 30) Log.i(TAG, "scan aerial boxes=" + boxes.size() + " rows=" + rows.size()
                    + " iconRows=" + iconRows.size() + " -> " + state + " top=" + iconTop);
            publish(state, iconTop, count);
        } finally {
            try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    /** 递归收集可聚焦图标框 */
    private void collect(AccessibilityNodeInfo n, List<Box> boxes, int depth) {
        if (n == null || depth > 20) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        int w = r.width(), h = r.height();
        boolean visible = true;
        try { visible = n.isVisibleToUser(); } catch (Throwable ignored) {}
        if (visible && n.isFocusable() && w >= 110 && w < 341 && h >= 60 && h < 241 && r.top >= 0) {
            boxes.add(new Box(r.left, r.top, r.right, r.bottom));
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo child = null;
            try { child = n.getChild(i); } catch (Throwable ignored) {}
            if (child != null) {
                collect(child, boxes, depth + 1);
                try { child.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private void publish(String state, int iconTop, int count) {
        if ("dock".equals(state) && iconTop > 0) {
            if (dockTop <= 0 || Math.abs(iconTop - dockTop) >= 3) dockTop = iconTop;
        }
        dockState = state;
        dockAt = System.currentTimeMillis();
        Log.i(TAG, "state=" + state + " iconTop=" + dockTop + " icons=" + count);
    }
}
