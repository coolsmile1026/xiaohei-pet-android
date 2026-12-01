package com.deepfish.xiaohei;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 启动入口：点 App 图标直接执行「叫小黑出来」，不显示白色启动页。
 * 只有缺悬浮窗权限时才显示引导页让用户授权；桌宠运行中的设置/收回走长按菜单。
 */
public class PetLauncherActivity extends Activity {

    static PetLauncherActivity current;

    static class SummonListener implements View.OnClickListener {
        private final PetLauncherActivity a;
        SummonListener(PetLauncherActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.startPet(); }
    }

    static class SettingsListener implements View.OnClickListener {
        private final PetLauncherActivity a;
        SettingsListener(PetLauncherActivity a) { this.a = a; }
        @Override public void onClick(View v) {
            // 桌宠在跑时用悬浮层窗口，避免普通 Activity 被电视看门狗清理
            if (PetService.openSettingsWindowIfRunning()) {
                // 立刻退回桌面，避免我们的 Activity 成为「顶部应用」被电视看门狗清理
                a.moveTaskToBack(true);
            } else {
                a.startActivity(new Intent(a, SettingsActivity.class));
            }
        }
    }

    static class RecallListener implements View.OnClickListener {
        private final PetLauncherActivity a;
        RecallListener(PetLauncherActivity a) { this.a = a; }
        @Override public void onClick(View v) {
            a.stopService(new Intent(a, PetService.class));
            Toast.makeText(a, "小黑回去了", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;

        // 点 App 图标 = 直接叫小黑出来：有权限就立即启动服务并结束页面，白色启动页不再显示
        if (Settings.canDrawOverlays(this)) {
            startServiceInternal();
            Toast.makeText(getApplicationContext(), "小黑出来了", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        // 缺悬浮窗权限：显示引导页，授权后再叫小黑出来
        buildUi();
    }

    /** 仅缺悬浮窗权限时显示的授权引导页（保留原有入口，桌宠在跑时菜单里也有设置/退出） */
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFFF7F3EC);

        TextView title = new TextView(this);
        title.setText("小黑桌宠 1.0.45");
        title.setTextSize(24);
        title.setTextColor(0xFF3A302B);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tip = new TextView(this);
        tip.setText("在智慧屏上用小黑陪你 · 长按桌宠打开菜单");
        tip.setTextSize(14);
        tip.setTextColor(0xFF7A6A60);
        tip.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = 24;
        root.addView(tip, tp);

        Button summon = new Button(this);
        summon.setText("叫小黑出来");
        summon.setTextSize(18);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(520, 120);
        bp.topMargin = 48;
        root.addView(summon, bp);
        summon.setOnClickListener(new SummonListener(this));

        Button recall = new Button(this);
        recall.setText("让小黑回去");
        recall.setTextSize(16);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(520, 100);
        rp.topMargin = 20;
        root.addView(recall, rp);
        recall.setOnClickListener(new RecallListener(this));

        Button settings = new Button(this);
        settings.setText("设置");
        settings.setTextSize(16);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(520, 100);
        sp.topMargin = 20;
        root.addView(settings, sp);
        settings.setOnClickListener(new SettingsListener(this));

        setContentView(root);
    }

    /** 引导页按钮入口：保留授权检查（无权限时跳系统授权页） */
    void startPet() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先给小黑桌宠悬浮窗权限", Toast.LENGTH_LONG).show();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }
            return;
        }
        startServiceInternal();
        Toast.makeText(this, "小黑出来了", Toast.LENGTH_SHORT).show();
        moveTaskToBack(true);
    }

    private void startServiceInternal() {
        Intent i = new Intent(this, PetService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 无界面直启场景：页面马上结束，不动触摸层状态，避免和前一次设置页窗口状态打架
        if (isFinishing()) return;
        // 页面在前台时让悬浮层透传触摸，否则页面按钮点不到
        PetService.setTouchable(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isFinishing()) return;
        PetService.setTouchable(true);
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }
}
