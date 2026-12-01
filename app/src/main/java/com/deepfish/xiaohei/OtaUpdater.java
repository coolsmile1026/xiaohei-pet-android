package com.deepfish.xiaohei;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * OTA 自更新（从旧版 Kotlin 直译，遵循 d8/R8 限制：不用匿名 Runnable/Comparator，
 * 回调与比较器全部用 static class）。
 *
 *  - manifest 默认 GitHub Releases releases/latest，备用仓库根 update.json；
 *  - 国内网络：manifest 与整包下载都带一组镜像前缀，检查/下载前并发竞速（各探 64KB），
 *    下载中低速熔断；
 *  - 版本逐段数字比较（1.10 > 1.9，1.0 == 1.0.0）；
 *  - 下载到 cacheDir，校验 ZIP 头/包可解析/版本/签名一致，再交系统安装器。
 *
 * 换源 filesDir/ota.txt：
 *   第一行 manifest URL；mirror: https://xxx/ 追加镜像；mirror: none 关内置镜像。
 */
public final class OtaUpdater {
    private static final String TAG = "XiaoheiOta";
    public static final String REPO = "coolsmile1026/xiaohei-pet-android";
    private static final String API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String RAW_JSON = "https://raw.githubusercontent.com/" + REPO + "/main/update.json";

    private static final String[] DEFAULT_MIRRORS = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://gh-proxy.net/",
            "https://ghfile.geekertao.top/",
            "https://ghproxy.net/"
    };

    private static final int PROBE_BYTES = 64 * 1024;
    private static final long MAX_APK = 300L * 1024 * 1024;

    private OtaUpdater() {}

    /** 下载进度回调：static interface，避免匿名类 */
    public interface Progress {
        void on(int percent, long done, long total);
    }

    /** 竞速任务：static class，避免匿名 Runnable */
    static class RaceTask implements Runnable {
        private final String url;
        private final Work work;
        private final LinkedBlockingQueue<Result> queue;
        private final int index;
        RaceTask(String u, Work w, LinkedBlockingQueue<Result> q, int i) {
            url = u; work = w; queue = q; index = i;
        }
        @Override public void run() {
            try {
                Object r = work.run(url);
                if (r != null) queue.offer(new Result(index, r));
            } catch (Exception e) {
                Log.d(TAG, "race [" + index + "] " + cut(url, 70) + ": " + e.getMessage());
            }
        }
    }

    /** 探测任务 */
    static class ProbeTask implements Runnable {
        private final String url;
        private final int index;
        private final Map<Integer, Long> cost;
        private final CountDownLatch latch;
        ProbeTask(String u, int i, Map<Integer, Long> c, CountDownLatch l) {
            url = u; index = i; cost = c; latch = l;
        }
        @Override public void run() {
            long t0 = System.currentTimeMillis();
            try {
                probe(url);
                cost.put(index, System.currentTimeMillis() - t0);
            } catch (Exception e) {
                Log.d(TAG, "probe [" + index + "] fail " + e.getMessage() + ": " + cut(url, 80));
            } finally {
                latch.countDown();
            }
        }
    }

    public static class Config {
        public final String manifest;
        public final List<String> mirrors;
        public final boolean mirrorsOff;
        Config(String m, List<String> mir, boolean off) { manifest = m; mirrors = mir; mirrorsOff = off; }
    }

    public static class Info {
        public final String version;
        public final String url;
        public final String alt;
        public final String notes;
        public final long size;
        public final String source;
        public Info(String v, String u, String a, String n, long s, String src) {
            version = v; url = u; alt = a; notes = n; size = s; source = src;
        }
    }

    interface Work { Object run(String url) throws Exception; }

    /** manifest 竞速任务：static class，避免匿名 Work 触发 d8 缺陷 */
    static class ManifestWork implements Work {
        @Override public Object run(String u) throws Exception {
            return parseManifest(readText(u, 256 * 1024, 6000, null));
        }
    }

    static class Result {
        final int index; final Object value;
        Result(int i, Object v) { index = i; value = v; }
    }

    // ---------------------------------------------------------------- 版本

    public static String currentVersion(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionName != null ? p.versionName : "1.0";
        } catch (Exception e) { return "1.0"; }
    }

    /** 逐段数字比较，忽略 v 前缀与非数字后缀；1.0 与 1.0.0 视为相等 */
    public static int compare(String a, String b) {
        String[] sa = parts(a);
        String[] sb = parts(b);
        int n = Math.max(sa.length, sb.length);
        for (int i = 0; i < n; i++) {
            long x = i < sa.length ? num(sa[i]) : 0;
            long y = i < sb.length ? num(sb[i]) : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private static String[] parts(String s) {
        if (s == null) return new String[0];
        String t = s.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        return t.split("[^0-9]+");
    }

    private static long num(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    public static boolean isNewer(String remote, String local) { return compare(remote, local) > 0; }

    // ---------------------------------------------------------------- 配置 / 状态

    /** 跨进程走 filesDir，控制页主进程、服务 :pet 共用 */
    public static Config config(Context c) {
        File f = new File(c.getFilesDir(), "ota.txt");
        if (!f.isFile()) return new Config(API_LATEST, Arrays.asList(DEFAULT_MIRRORS), false);
        List<String> lines = new ArrayList<String>();
        try {
            for (String line : readLines(f)) {
                String t = line.trim();
                if (t.length() > 0 && !t.startsWith("#")) lines.add(t);
            }
        } catch (Exception ignored) {}
        String manifest = null;
        boolean off = false;
        List<String> mir = new ArrayList<String>();
        for (String line : lines) {
            if (line.regionMatches(true, 0, "mirror:", 0, 7)) {
                String v = line.substring(7).trim();
                if (v.equalsIgnoreCase("none")) off = true;
                else if (v.startsWith("http")) mir.add(v.endsWith("/") ? v : v + "/");
            } else if (line.startsWith("http") && manifest == null) {
                manifest = line;
            }
        }
        return new Config(manifest != null ? manifest : API_LATEST,
                mir.isEmpty() ? Arrays.asList(DEFAULT_MIRRORS) : mir, off);
    }

    private static List<String> readLines(File f) throws Exception {
        List<String> out = new ArrayList<String>();
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        try {
            String line;
            while ((line = r.readLine()) != null) out.add(line);
        } finally { r.close(); }
        return out;
    }

    private static File stateFile(Context c) { return new File(c.getFilesDir(), "pet_ota.state.json"); }

    public static JSONObject readState(Context c) {
        try { return new JSONObject(readAll(stateFile(c))); }
        catch (Exception e) { return new JSONObject(); }
    }

    /** 原子写，避免跨进程读到半截 */
    public static void writeState(Context c, JSONObject o) {
        try {
            File f = stateFile(c);
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            writeAll(tmp, o.toString());
            if (!tmp.renameTo(f)) writeAll(f, o.toString());
        } catch (Exception ignored) {}
    }

    private static File autoFile(Context c) { return new File(c.getFilesDir(), "pet_ota.auto"); }
    public static boolean autoEnabled(Context c) { return autoFile(c).exists(); }
    public static void setAuto(Context c, boolean on) {
        try { if (on) writeAll(autoFile(c), "1"); else autoFile(c).delete(); }
        catch (Exception ignored) {}
    }

    private static File skipFile(Context c) { return new File(c.getFilesDir(), "pet_ota.skip"); }
    public static String skippedVersion(Context c) {
        try { return readAll(skipFile(c)).trim(); } catch (Exception e) { return ""; }
    }
    public static void setSkipped(Context c, String v) {
        try {
            if (v.length() == 0) skipFile(c).delete();
            else writeAll(skipFile(c), v);
        } catch (Exception ignored) {}
    }

    private static File checkFile(Context c) { return new File(c.getFilesDir(), "pet_ota.lastcheck"); }
    public static long lastCheck(Context c) {
        try { return Long.parseLong(readAll(checkFile(c)).trim()); }
        catch (Exception e) { return 0; }
    }
    public static void markChecked(Context c) {
        try { writeAll(checkFile(c), String.valueOf(System.currentTimeMillis())); }
        catch (Exception ignored) {}
    }

    private static String readAll(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
        } finally { in.close(); }
        return new String(b, "UTF-8");
    }

    private static void writeAll(File f, String s) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(s.getBytes("UTF-8")); } finally { out.close(); }
    }

    // ---------------------------------------------------------------- HTTP

    private static HttpURLConnection open(String url, int timeout, Map<String, String> extra) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(timeout);
        conn.setReadTimeout(timeout);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "xiaohei-pet-android");
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
        }
        return conn;
    }

    private static String readText(String url, int maxBytes, int timeout, Map<String, String> extra) throws Exception {
        HttpURLConnection conn = open(url, timeout, extra);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code > 299) throw new IllegalStateException("HTTP " + code);
            java.io.InputStream stream = conn.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int left = maxBytes;
            while (left > 0) {
                int n = stream.read(tmp, 0, Math.min(tmp.length, left));
                if (n < 0) break;
                buf.write(tmp, 0, n);
                left -= n;
            }
            return new String(buf.toByteArray(), "UTF-8");
        } finally { conn.disconnect(); }
    }

    /** 并发跑同一件事，取第一个成功结果 */
    private static Result race(List<String> items, long waitMs, Work work) {
        if (items.isEmpty()) return null;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(items.size(), 8));
        LinkedBlockingQueue<Result> queue = new LinkedBlockingQueue<Result>();
        try {
            for (int i = 0; i < items.size(); i++) {
                pool.execute(new RaceTask(items.get(i), work, queue, i));
            }
            return queue.poll(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- manifest

    private static Info parseManifest(String body) {
        String t = body.trim();
        if (!t.startsWith("{")) {
            String[] ls = t.split("\\r?\\n");
            List<String> lines = new ArrayList<String>();
            for (String l : ls) {
                String x = l.trim();
                if (x.length() > 0) lines.add(x);
            }
            if (lines.size() >= 2 && lines.get(1).startsWith("http")) {
                return new Info(lines.get(0), lines.get(1), "", "", 0, "text");
            }
            return null;
        }
        JSONObject o;
        try { o = new JSONObject(t); } catch (Exception e) { return null; }
        String tag = o.optString("tag_name", "");
        if (tag.length() > 0) {
            JSONArray arr = o.optJSONArray("assets");
            if (arr == null) return null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a == null) continue;
                if (!a.optString("name", "").toLowerCase().endsWith(".apk")) continue;
                String dl = a.optString("browser_download_url", "");
                if (dl.length() == 0) return null;
                return new Info(tag, dl, a.optString("url", ""), o.optString("body", ""),
                        a.optLong("size", 0), "github");
            }
            return null;
        }
        String v = o.optString("version", "");
        String u = o.optString("url", "");
        if (v.length() == 0 || !u.startsWith("http")) return null;
        return new Info(v, u, o.optString("alt", ""), o.optString("notes", ""),
                o.optLong("size", 0), "json");
    }

    /** manifest 候选：源直连 → 各镜像+源 → raw update.json 直连及镜像，谁先返回可解析 manifest 用谁 */
    public static Info fetchManifest(Context c) {
        Config cfg = config(c);
        List<String> urls = new ArrayList<String>();
        urls.add(cfg.manifest);
        if (!cfg.mirrorsOff) {
            for (String m : cfg.mirrors) urls.add(m + cfg.manifest);
        }
        if (API_LATEST.equals(cfg.manifest)) {
            urls.add(RAW_JSON);
            if (!cfg.mirrorsOff) {
                for (String m : cfg.mirrors) urls.add(m + RAW_JSON);
            }
        }
        Log.i(TAG, "manifest candidates " + urls.size() + ": " + urls.get(0));
        Result winner = race(urls, 9000L, new ManifestWork());
        if (winner == null) {
            Log.w(TAG, "all " + urls.size() + " manifest routes failed");
            return null;
        }
        Log.i(TAG, "manifest winner [" + winner.index + "] -> " + ((Info) winner.value).version);
        return (Info) winner.value;
    }

    // ---------------------------------------------------------------- 下载

    private static long probe(String url) throws Exception {
        Map<String, String> extra = null;
        if (url.contains("/releases/assets/")) {
            extra = new HashMap<String, String>();
            extra.put("Accept", "application/octet-stream");
        }
        HttpURLConnection conn = open(url, 3500, extra);
        try {
            conn.setRequestProperty("Range", "bytes=0-" + (PROBE_BYTES - 1));
            int code = conn.getResponseCode();
            if (code < 200 || code > 299) throw new IllegalStateException("HTTP " + code);
            java.io.InputStream s = conn.getInputStream();
            byte[] tmp = new byte[8192];
            int left = PROBE_BYTES;
            int got = 0;
            while (left > 0) {
                int n = s.read(tmp, 0, Math.min(tmp.length, left));
                if (n < 0) break;
                left -= n;
                got += n;
            }
            if (got < 1024) throw new IllegalStateException("probe got " + got + " bytes");
            return got;
        } finally { conn.disconnect(); }
    }

    private static List<String> candidates(Context c, Info info) {
        Config cfg = config(c);
        List<String> list = new ArrayList<String>();
        list.add(info.url);
        if (info.alt.startsWith("https://api.github.com/")) list.add(info.alt);
        if (!cfg.mirrorsOff && info.url.startsWith("https://")) {
            for (String m : cfg.mirrors) list.add(m + info.url);
        }
        // distinct
        List<String> out = new ArrayList<String>();
        for (String u : list) if (!out.contains(u)) out.add(u);
        return out;
    }

    private static List<String> rankRoutes(List<String> urls) {
        if (urls.size() < 2) return urls;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(urls.size(), 8));
        Map<Integer, Long> cost = new ConcurrentHashMap<Integer, Long>();
        CountDownLatch done = new CountDownLatch(urls.size());
        try {
            for (int i = 0; i < urls.size(); i++) {
                pool.execute(new ProbeTask(urls.get(i), i, cost, done));
            }
            try { done.await(2500, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        } finally { pool.shutdownNow(); }
        // 手动按耗时升序插入排序（不用 Comparator，规避 d8 对泛型桥接方法的 NPE）
        List<Integer> keys = new ArrayList<Integer>(cost.keySet());
        for (int i = 1; i < keys.size(); i++) {
            int k = keys.get(i);
            long v = cost.get(k);
            int j = i - 1;
            while (j >= 0 && cost.get(keys.get(j)) > v) {
                keys.set(j + 1, keys.get(j));
                j--;
            }
            keys.set(j + 1, k);
        }
        List<String> rank = new ArrayList<String>();
        for (Integer k : keys) rank.add(urls.get(k));
        List<String> rest = new ArrayList<String>();
        for (int i = 0; i < urls.size(); i++) if (!rank.contains(urls.get(i))) rest.add(urls.get(i));
        rank.addAll(rest);
        Log.i(TAG, "race " + rank.size() + "/" + urls.size() + " routes alive");
        return rank;
    }

    public static File download(Context c, Info info, Progress progress) {
        List<String> urls = rankRoutes(candidates(c, info));
        File dir = new File(c.getCacheDir(), "ota");
        if (!dir.exists()) dir.mkdirs();
        File part = new File(dir, "download.part");
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            Log.i(TAG, "dl [" + i + "]/" + urls.size() + " " + cut(u, 100));
            HttpURLConnection conn = null;
            try {
                if (part.exists()) part.delete();
                Map<String, String> extra = null;
                if (u.contains("/releases/assets/")) {
                    extra = new HashMap<String, String>();
                    extra.put("Accept", "application/octet-stream");
                }
                conn = open(u, 15000, extra);
                int code = conn.getResponseCode();
                if (code < 200 || code > 299) throw new IllegalStateException("HTTP " + code);
                long len = conn.getContentLength();
                long total = len > 0 ? len : info.size;
                long t0 = System.currentTimeMillis();
                long done = 0;
                int lastPct = -1;
                java.io.InputStream input = conn.getInputStream();
                FileOutputStream out = new FileOutputStream(part);
                try {
                    byte[] buf = new byte[32 * 1024];
                    while (true) {
                        int n = input.read(buf);
                        if (n < 0) break;
                        out.write(buf, 0, n);
                        done += n;
                        if (done > MAX_APK) throw new IllegalStateException("APK 超过 300MB");
                        if (System.currentTimeMillis() - t0 > 12000 && done < PROBE_BYTES) {
                            throw new IllegalStateException("线路太慢，熔断换线");
                        }
                        int pct = total > 0 ? (int) (done * 100 / total) : -1;
                        if (pct != lastPct) {
                            lastPct = pct;
                            progress.on(Math.max(0, Math.min(99, pct)), done, total);
                        }
                    }
                    out.flush();
                    out.getFD().sync();
                } finally {
                    out.close();
                    input.close();
                }
                Log.i(TAG, "dl [" + i + "] ok " + done + "B in " + ((System.currentTimeMillis() - t0) / 1000) + "s");
                if (!verify(c, part, info)) throw new IllegalStateException("下载包校验不通过");
                File apk = apkFile(c);
                if (apk.exists()) apk.delete();
                if (!part.renameTo(apk)) {
                    copy(part, apk);
                    part.delete();
                }
                progress.on(100, done, total);
                return apk;
            } catch (Exception e) {
                Log.w(TAG, "dl [" + i + "] failed: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private static void copy(File from, File to) throws Exception {
        java.io.InputStream in = new java.io.FileInputStream(from);
        FileOutputStream out = new FileOutputStream(to);
        try {
            byte[] b = new byte[32768];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } finally { in.close(); out.close(); }
    }

    public static File apkFile(Context c) { return new File(c.getCacheDir(), "ota/xiaohei-pet.apk"); }

    public static File readyApk(Context c, String version) {
        File f = apkFile(c);
        if (!f.isFile()) return null;
        if (!verify(c, f, new Info(version, "", "", "", f.length(), "local"))) return null;
        return f;
    }

    private static boolean verify(Context c, File f, Info info) {
        if (!f.isFile() || f.length() < 1024 * 1024) return false;
        try {
            java.io.InputStream in = new java.io.FileInputStream(f);
            byte[] head = new byte[4];
            int n = in.read(head);
            in.close();
            if (n < 2 || head[0] != 'P' || head[1] != 'K') return false;
        } catch (Exception e) { return false; }
        if (info.size > 0 && f.length() < info.size * 9 / 10) return false;
        PackageManager pm = c.getPackageManager();
        PackageInfo pi;
        try { pi = pm.getPackageArchiveInfo(f.getAbsolutePath(), 0); }
        catch (Exception e) { return false; }
        if (pi == null) return false;
        if (!c.getPackageName().equals(pi.packageName)) return false;
        if (info.version.length() > 0 && compare(pi.versionName != null ? pi.versionName : "", info.version) < 0) return false;
        return sameSignature(c, f);
    }

    private static boolean sameSignature(Context c, File f) {
        try {
            PackageManager pm = c.getPackageManager();
            Signature[] mine;
            Signature[] other;
            if (Build.VERSION.SDK_INT >= 28) {
                mine = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
                        .signingInfo.getApkContentsSigners();
                PackageInfo op = pm.getPackageArchiveInfo(f.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                other = op != null && op.signingInfo != null ? op.signingInfo.getApkContentsSigners() : null;
            } else {
                mine = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
                PackageInfo op = pm.getPackageArchiveInfo(f.getAbsolutePath(), PackageManager.GET_SIGNATURES);
                other = op != null ? op.signatures : null;
            }
            if (mine == null || mine.length == 0 || other == null || other.length == 0) return true;
            for (Signature a : mine) for (Signature b : other) if (a.hashCode() == b.hashCode()) return true;
            return false;
        } catch (Exception e) { return true; }
    }

    // ---------------------------------------------------------------- 安装

    public static boolean install(Context c, File f) {
        if (!f.isFile()) return false;
        Uri uri = Uri.parse("content://" + c.getPackageName() + ".apk/ota/xiaohei-pet.apk");
        Intent base = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent[] candidates = { base, install };
        for (Intent i : candidates) {
            i.setClipData(android.content.ClipData.newUri(c.getContentResolver(), "xiaohei-update", uri));
            android.content.ComponentName resolved;
            try { resolved = i.resolveActivity(c.getPackageManager()); }
            catch (Exception e) { resolved = null; }
            if (resolved == null) continue;
            try {
                c.startActivity(i);
                Log.i(TAG, "install intent -> " + resolved.getPackageName());
                return true;
            } catch (Exception e) {
                Log.w(TAG, "install start failed: " + e.getMessage());
            }
        }
        Log.w(TAG, "no installer activity on this ROM");
        return false;
    }

    private static String cut(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }
}
