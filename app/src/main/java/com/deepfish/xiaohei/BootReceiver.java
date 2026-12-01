package com.deepfish.xiaohei;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

/**
 * 开机/解锁后自启桌宠。
 *
 * 借鉴「悬浮球」的做法：不再只在 BOOT_COMPLETED 时尝试一次，而是监听多个系统广播
 * （开机完成、解锁、插电、网络连通等），任一到达都尝试拉起服务——电视上 BOOT_COMPLETED
 * 往往发得早且被系统看门狗拦截，USER_PRESENT / 插电广播更晚更可靠。
 *
 * 也不再在广播里做 canDrawOverlays() 预检查：开机瞬间该查询常返回 false，
 * 原来的写法会直接放弃自启。权限不足时 PetService 自己会处理，不影响进程先起来。
 *
 * 注意：d8/R8 对匿名 Runnable 会触发 String.length() NPE，必须用 static class。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_USER_PRESENT.equals(action)
                && !Intent.ACTION_POWER_CONNECTED.equals(action)
                && !"android.net.conn.CONNECTIVITY_CHANGE".equals(action)) {
            return;
        }
        // 延迟 2 秒，等桌面和权限系统就绪后再拉起，避免开机早期 addView 失败
        Context app = context.getApplicationContext();
        new Handler(Looper.getMainLooper()).postDelayed(new StartPetTask(app), 2000);
    }

    static class StartPetTask implements Runnable {
        private final Context ctx;
        StartPetTask(Context context) { this.ctx = context; }

        @Override
        public void run() {
            try {
                // 已在跑就不重复（多个广播短时间内都会触发）
                if (PetService.isRunning()) return;
                Intent i = new Intent(ctx, PetService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i);
                } else {
                    ctx.startService(i);
                }
            } catch (Throwable ignored) {
                // 开机早期系统可能拒绝后台启动，其他广播还会再试
            }
        }
    }
}
