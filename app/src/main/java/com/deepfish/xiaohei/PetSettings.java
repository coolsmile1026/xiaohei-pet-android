package com.deepfish.xiaohei;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

/**
 * 设置持久化：等价 Mac 主进程持有的 settings 对象。
 * 默认值取自 Mac 版 settingsdef.js 的 defaults()；
 * 例外：soundOn 在电视版默认开启（电脑上默认关、靠托盘菜单切换，电视没有托盘）。
 */
public class PetSettings {
    private static final String TAG = "XHPetSet";
    private static final String PREFS = "xiaohei_pet";
    private static final String KEY = "settings_json";
    private static final PetSettings INSTANCE = new PetSettings();

    public static PetSettings store() { return INSTANCE; }

    private SharedPreferences sp(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** Mac 版 settingsdef.js defaults() 的等价物（soundOn 电视版默认 true） */
    public static JSONObject defaults() {
        JSONObject o = new JSONObject();
        try {
            o.put("stay", false);
            o.put("sleepClickWake", false);
            // 电视版默认关闭"爬窗户"：电视没有真实桌面窗口，aerial 壁纸的树叶会被
            // 误判成可栖息物，让桌宠悬在半空——既不贴底，也无法站到 dock 上沿。
            o.put("autoPerch", "off");
            o.put("heixiuMode", "idle");
            o.put("heixiuKeep", 3);
            o.put("typePadLevel", "off");
            o.put("handRange", 50);
            o.put("lively", 50);
            o.put("curiosity", 50);
            o.put("humanLively", 50);
            o.put("humanCuriosity", 50);
            o.put("soundOn", true);
            o.put("volume", 60);
            o.put("finderOn", false);
            o.put("finderDblCtrl", false);
            o.put("multiScreen", false);
            o.put("showInFullscreen", false);
            o.put("soundInFullscreen", false);
            o.put("touchInFullscreen", true);
        } catch (Exception ignored) {}
        return o;
    }

    public JSONObject merged(Context c) {
        JSONObject d = defaults();
        try {
            JSONObject saved = new JSONObject(sp(c).getString(KEY, "{}"));
            java.util.Iterator<String> it = saved.keys();
            while (it.hasNext()) {
                String k = it.next();
                d.put(k, saved.get(k));
            }
        } catch (Exception ignored) {}
        // 电视版强制关闭爬窗户：无论存档里存了什么，桌宠都必须贴地，
        // 否则 aerial 壁纸的树叶被当成窗口爬上去，dock 上沿站立与回落都会失效。
        try { d.put("autoPerch", "off"); } catch (Exception ignored) {}
        return d;
    }

    private void save(Context c, JSONObject o) {
        sp(c).edit().putString(KEY, o.toString()).apply();
    }

    /** 渲染层快照（'save' / 'save-sync'），同时落一份 pos.json 供重启读取 */
    public void saveState(Context c, String payload) {
        if (payload == null) return;
        String norm = payload;
        try {
            if (payload.trim().startsWith("[")) {
                org.json.JSONArray a = new org.json.JSONArray(payload);
                Object v = a.opt(0);
                if (v instanceof JSONObject) norm = ((JSONObject) v).toString();
            }
        } catch (Exception ignored) {}
        sp(c).edit().putString("pet_state", norm).apply();
        try {
            java.io.File dir = new java.io.File(c.getExternalFilesDir(null), "state");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, "pos.json"));
            String body = payload;
            if (body.startsWith("[")) {
                org.json.JSONArray a = new org.json.JSONArray(body);
                Object v = a.opt(0);
                if (v instanceof JSONObject) body = ((JSONObject) v).toString();
            }
            out.write(body.getBytes("UTF-8"));
            out.close();
        } catch (Exception ignored) {}
    }

    /** 推送给桌宠页（等价 Mac 主进程 webContents.send('settings', settings)） */
    public void pushToPet(Context c) {
        if (PetService.instance != null) {
            PetService.instance.emit("settings", merged(c).toString());
        }
    }

    /** 启动时恢复状态（渲染层 invoke('load')）：快照 + 当前设置 */
    public String loadState(Context c) {
        String raw = sp(c).getString("pet_state", "");
        if (raw == null || raw.length() < 3) return "null";
        try {
            JSONObject st = new JSONObject(raw);
            st.put("settings", merged(c));
            return st.toString();
        } catch (Exception e) { return "null"; }
    }

    /** 设置页 IPC 分派。返回值即 sendSync/invoke 的结果。 */
    public String handle(Context c, String channel, String payload) {
        try {
            if ("settings-ui-state".equals(channel)) {
                return merged(c).toString();
            }
            if ("settings-ui-set".equals(channel)) {
                JSONObject patch = firstObject(payload);
                JSONObject o = merged(c);
                if (patch != null) {
                    if (patch.has("key")) {
                        // 设置页单项写入：{key, value}
                        String k = patch.optString("key");
                        if (k.length() > 0) o.put(k, patch.opt("value"));
                    } else {
                        java.util.Iterator<String> it = patch.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            o.put(k, patch.get(k));
                        }
                    }
                    save(c, o);
                }
                pushToPet(c);
                return "true";
            }
            if ("settings-ui-action".equals(channel)) {
                Log.i(TAG, "settings action: " + payload);
                return handleAction(c, payload);
            }
            if ("settings-ui-max".equals(channel)) {
                return "true";
            }
            if ("settings-ui-page".equals(channel)) {
                Log.i(TAG, "settings page switch: " + payload);
                return "true";
            }
            if ("keys-set".equals(channel) || "keys-reset".equals(channel) || "keys-record".equals(channel)) {
                return "true";
            }
            Log.i(TAG, "unhandled settings channel " + channel);
        } catch (Exception e) {
            Log.e(TAG, "settings handle error " + channel, e);
        }
        return "null";
    }

    /** 关闭窗口（静态类替代匿名 Runnable，规避 d8 对匿名类的处理缺陷） */
    static class FinishTask implements Runnable {
        private final android.app.Activity act;
        FinishTask(android.app.Activity a) { act = a; }
        @Override public void run() { act.finish(); }
    }

    private String handleAction(Context c, String payload) {
        String act = firstString(payload);
        if (act == null) return "true";
        if (act.indexOf("close") >= 0) {
            // 悬浮层里的设置窗口：直接移除窗口；Activity 版本则 finish
            if (PetService.instance != null) {
                PetService.instance.closeSettingsWindow();
            } else if (c instanceof android.app.Activity) {
                android.app.Activity a = (android.app.Activity) c;
                a.runOnUiThread(new FinishTask(a));
            }
            return "true";
        }
        if (act.indexOf("min") >= 0) {
            if (c instanceof android.app.Activity) ((android.app.Activity) c).moveTaskToBack(true);
            return "true";
        }
        if (act.indexOf("reset") >= 0) {
            save(c, defaults());
            pushToPet(c);
            return "true";
        }
        Log.i(TAG, "settings action unhandled: " + act);
        return "true";
    }

    /** 取 payload 数组里的第一个字符串 */
    private String firstString(String payload) {
        if (payload == null) return null;
        try {
            String p = payload.trim();
            if (p.startsWith("[")) {
                org.json.JSONArray a = new org.json.JSONArray(p);
                Object v = a.opt(0);
                if (v instanceof String) return (String) v;
                if (v instanceof JSONObject) return v.toString();
                return null;
            }
            if (p.startsWith("\"")) return new org.json.JSONArray("[" + p + "]").optString(0);
            return p;
        } catch (Exception e) { return null; }
    }

    /** payload 可能形如 [ {...} ] 或 {...} */
    private JSONObject firstObject(String payload) {
        if (payload == null) return null;
        try {
            String p = payload.trim();
            if (p.startsWith("[")) {
                org.json.JSONArray a = new org.json.JSONArray(p);
                for (int i = 0; i < a.length(); i++) {
                    Object v = a.opt(i);
                    if (v instanceof JSONObject) return (JSONObject) v;
                }
                return null;
            }
            return new JSONObject(p);
        } catch (Exception e) { return null; }
    }
}
