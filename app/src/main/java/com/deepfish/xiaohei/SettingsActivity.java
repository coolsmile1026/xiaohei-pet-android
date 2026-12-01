package com.deepfish.xiaohei;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

/**
 * Mac 版设置页（renderer/settings.html）的 Android 承载窗口。
 * 等价于主进程 openSettings() 新建 BrowserWindow 加载 settings.html。
 * 注意：内部类全部 static，规避当前 d8 对隐式外部引用类的缺陷。
 */
public class SettingsActivity extends Activity {
    private static final String TAG = "XHPetSet";
    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#1c1c1c"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            s.setAllowFileAccessFromFileURLs(true);
            s.setAllowUniversalAccessFromFileURLs(true);
        }
        web.setWebViewClient(new SetClient());
        web.setWebChromeClient(new SetChrome());
        web.addJavascriptInterface(new SetBridge(this), "XHNative");

        FrameLayout root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        String page = getIntent() != null ? getIntent().getStringExtra("page") : null;
        if (page == null || page.length() == 0) page = "settings.html";
        web.loadUrl("file:///android_asset/web/renderer/" + page);
        Log.i(TAG, "load " + page);
    }

    @Override
    protected void onResume() {
        super.onResume();
        PetService.setTouchable(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        PetService.setTouchable(true);
    }

    static class SetClient extends WebViewClient {
        @Override public void onPageFinished(WebView v, String url) {
            Log.i(TAG, "page finished: " + url);
        }
        @Override public void onReceivedError(WebView v, int code, String desc, String failing) {
            Log.e(TAG, "page error " + code + " " + desc + " " + failing);
        }
    }

    static class SetChrome extends WebChromeClient {
        @Override public boolean onConsoleMessage(ConsoleMessage m) {
            Log.i(TAG, "[console] " + m.message() + " @" + m.lineNumber());
            return true;
        }
    }

    /** JS -> 原生桥（设置页版） */
    static class SetBridge {
        private final SettingsActivity act;
        SetBridge(SettingsActivity a) { act = a; }

        @JavascriptInterface public void log(String msg) { Log.i(TAG, "[js] " + msg); }

        @JavascriptInterface public String readFile(String path) {
            String p = norm(path);
            try {
                java.io.InputStream in = act.getAssets().open("web/" + p);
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

        @JavascriptInterface public String readBytes(String path) {
            String p = norm(path);
            try {
                java.io.InputStream in = act.getAssets().open("web/" + p);
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                return null;
            }
        }

        private static String norm(String path) {
            String p = path == null ? "" : path;
            p = p.replace("file:///android_asset/web/", "").replace("file:///android_asset/", "");
            while (p.startsWith("./") || p.startsWith("../")) {
                p = p.startsWith("../") ? p.substring(3) : p.substring(2);
            }
            if (p.startsWith("/")) p = p.substring(1);
            return p;
        }

        @JavascriptInterface public void send(String channel, String payload) {
            Log.i(TAG, "IPC send " + channel + " :: " + payload);
            PetSettings.store().handle(act, channel, payload);
        }

        @JavascriptInterface public String sendSync(String channel, String payload) {
            Log.i(TAG, "IPC sendSync " + channel + " :: " + payload);
            return PetSettings.store().handle(act, channel, payload);
        }

        @JavascriptInterface public String getScreen() {
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            act.getWindowManager().getDefaultDisplay().getMetrics(m);
            return "{\"width\":" + m.widthPixels + ",\"height\":" + m.heightPixels
                    + ",\"scale\":" + m.density + "}";
        }

        @JavascriptInterface public void toast(String msg) {
            Toast.makeText(act.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
        }

        @JavascriptInterface public void close() { act.finish(); }
    }
}
