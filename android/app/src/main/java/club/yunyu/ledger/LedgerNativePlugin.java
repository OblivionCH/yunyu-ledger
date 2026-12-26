package club.yunyu.ledger;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 云屿记账原生能力：
 *  - getVersion：读取真实安装版本（versionName / versionCode），供应用内检查更新判断是否更新
 *  - hasCached：查询本地是否已有校验通过的升级包（有则可直接安装，不重复下载）
 *  - downloadAndInstall：双源竞速下载升级包（两个镜像同时下，先完成且 SHA-256/大小校验通过的胜出），
 *    某个源无数据超过 10 秒自动断开换下一个；下载完成后经 FileProvider 调起系统安装
 *  - cancelDownload：取消正在进行的下载（断开连接、清理临时文件）
 *  - canInstall / openInstallSettings：查询并引导「安装未知应用」权限
 *  - 进度通过 downloadProgress 事件回传网页层：percent / received / total / speed / index / count
 */
@CapacitorPlugin(name = "LedgerNative")
public class LedgerNativePlugin extends Plugin {
    private static final int WORKERS = 2;
    private static final int CONNECT_TIMEOUT = 8000;
    private static final int READ_TIMEOUT = 10000;
    private static final long PROGRESS_INTERVAL_MS = 150;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile DownloadTask currentTask;

    @PluginMethod
    public void getVersion(PluginCall call) {
        try {
            Context ctx = getContext();
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            JSObject ret = new JSObject();
            ret.put("versionName", info.versionName == null ? "" : info.versionName);
            ret.put("versionCode", code);
            ret.put("packageName", ctx.getPackageName());
            call.resolve(ret);
        } catch (Exception e) {
            call.reject(msg(e));
        }
    }

    @PluginMethod
    public void canInstall(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("allowed", canInstall());
        call.resolve(ret);
    }

    @PluginMethod
    public void openInstallSettings(PluginCall call) {
        openUnknownSources();
        call.resolve();
    }

    @PluginMethod
    public void hasCached(PluginCall call) {
        final String sha256 = call.getString("sha256");
        final long size = call.getLong("size", 0L);
        final String fileName = safeName(call.getString("fileName"));
        if (sha256 == null || sha256.isEmpty()) {
            JSObject ret = new JSObject();
            ret.put("cached", false);
            call.resolve(ret);
            return;
        }
        pool.execute(() -> {
            boolean ok = false;
            try {
                ok = isValidApk(new File(updatesDir(), fileName), sha256, size);
            } catch (Exception ignored) {
            }
            final boolean cached = ok;
            runOnUi(() -> {
                JSObject ret = new JSObject();
                ret.put("cached", cached);
                call.resolve(ret);
            });
        });
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        DownloadTask t = currentTask;
        if (t != null) t.cancelByUser();
        call.resolve();
    }

    @PluginMethod
    public void downloadAndInstall(PluginCall call) {
        JSArray arr = call.getArray("urls");
        String sha256 = call.getString("sha256");
        long expectedSize = call.getLong("size", 0L);
        String fileName = safeName(call.getString("fileName"));
        List<String> urls = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                try {
                    String u = arr.getString(i);
                    if (u != null && !u.isEmpty()) urls.add(u);
                } catch (Exception ignored) {
                }
            }
        }
        if (urls.isEmpty() || sha256 == null || sha256.isEmpty()) {
            call.reject("缺少下载地址或 SHA-256 校验值");
            return;
        }
        final DownloadTask task;
        synchronized (this) {
            if (currentTask != null && !currentTask.finished) {
                call.reject("正在下载中，请稍候或先取消当前下载", "BUSY");
                return;
            }
            task = new DownloadTask(urls, sha256, expectedSize, fileName);
            currentTask = task;
        }
        pool.execute(() -> runTask(task, call));
    }

    private void runTask(DownloadTask task, PluginCall call) {
        File dir = updatesDir();
        try {
            File target = new File(dir, task.fileName);
            // 1) 本地已有校验通过的安装包：直接调起安装，不重复下载
            if (isValidApk(target, task.sha256, task.size)) {
                try {
                    install(target);
                    JSObject ret = new JSObject();
                    ret.put("installed", true);
                    ret.put("cached", true);
                    runOnUi(() -> call.resolve(ret));
                } catch (Exception e) {
                    final String m = msg(e);
                    runOnUi(() -> call.reject(m));
                }
                return;
            }
            // 2) 双源竞速：两个工作线程各自认领候选源，谁先完成校验用谁
            downloadWithRace(task, dir);
            if (task.userCancelled) {
                runOnUi(() -> call.reject("已取消下载", "CANCELLED"));
                return;
            }
            if (task.winner == null) {
                final String err = task.lastError;
                runOnUi(() -> call.reject(err));
                return;
            }
            if (target.exists()) target.delete();
            if (!task.winner.renameTo(target)) {
                copyFile(task.winner, target);
                task.winner.delete();
            }
            try {
                install(target);
                JSObject ret = new JSObject();
                ret.put("installed", true);
                ret.put("cached", false);
                runOnUi(() -> call.resolve(ret));
            } catch (Exception e) {
                final String m = msg(e);
                runOnUi(() -> call.reject(m));
            }
        } catch (Exception e) {
            final String m = msg(e);
            runOnUi(() -> call.reject(m));
        } finally {
            task.finished = true;
            if (currentTask == task) currentTask = null;
            task.cleanupTmps(dir);
        }
    }

    private void downloadWithRace(DownloadTask t, File dir) throws InterruptedException {
        int n = Math.min(WORKERS, t.urls.size());
        final CountDownLatch latch = new CountDownLatch(n);
        for (int s = 0; s < n; s++) {
            pool.execute(() -> {
                try {
                    workerLoop(t, dir);
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await();
    }

    /** 工作线程：循环认领下一个候选源；全部认领完或已有胜出/被取消则退出 */
    private void workerLoop(DownloadTask t, File dir) {
        while (true) {
            if (t.userCancelled || t.stopped) return;
            int idx = t.nextIdx.getAndIncrement();
            if (idx >= t.urls.size()) return;
            File out = new File(dir, "dl_" + idx + ".tmp");
            try {
                if (out.exists()) out.delete();
                fetchToFile(t, t.urls.get(idx), out, idx);
                boolean won = false;
                synchronized (t.lock) {
                    if (!t.stopped && !t.userCancelled) {
                        t.stopped = true;
                        t.winner = out;
                        won = true;
                    }
                }
                if (won) {
                    t.lastPercent = 100;
                    emitProgress(t, 100, t.size > 0 ? t.size : out.length(), 0, idx, 0, true);
                    t.disconnectAll();
                } else if (out.exists()) {
                    out.delete();
                }
                return;
            } catch (Exception e) {
                if (out.exists()) out.delete();
                if (t.userCancelled || t.stopped) return;
                t.lastError = msg(e);
                // 继续认领下一个源
            }
        }
    }

    /** 从单个地址下载到 out，边下边算 SHA-256 并校验大小；无数据超过 READ_TIMEOUT 抛异常 */
    private void fetchToFile(DownloadTask t, String url, File out, int idx) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        t.conns.add(conn);
        FileOutputStream fos = null;
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "YunyuLedger/" + getVersionName());
            conn.setRequestProperty("Accept-Encoding", "identity");
            int code = conn.getResponseCode();
            if (code != 200) throw new Exception("下载失败 HTTP " + code);
            long contentLen = conn.getContentLength();
            long denom = contentLen > 0 ? contentLen : t.size;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            fos = new FileOutputStream(out);
            byte[] buf = new byte[65536];
            long received = 0, lastAt = System.currentTimeMillis(), lastBytes = 0, speed = 0;
            try (InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (t.userCancelled || t.stopped) throw new Exception("已停止");
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    received += n;
                    long now = System.currentTimeMillis();
                    if (now - lastAt >= 400) {
                        long inst = (received - lastBytes) * 1000 / Math.max(1, now - lastAt);
                        speed = speed == 0 ? inst : (speed + inst) / 2;
                        lastAt = now;
                        lastBytes = received;
                    }
                    reportProgress(t, idx, received, denom, speed);
                }
            }
            if (received <= 0) throw new Exception("未收到数据");
            if (denom > 0 && received != denom) throw new Exception("下载不完整");
            String hash = hex(md.digest());
            if (!hash.equalsIgnoreCase(t.sha256)) throw new Exception("安装包校验失败（SHA-256 不匹配）");
            if (t.size > 0 && received != t.size) throw new Exception("安装包大小不符");
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Exception ignored) {
                }
            }
            t.conns.remove(conn);
            conn.disconnect();
        }
    }

    private void reportProgress(DownloadTask t, int idx, long received, long denom, long speed) {
        t.got.set(idx, received);
        t.speedBySrc.set(idx, speed);
        long now = System.currentTimeMillis();
        synchronized (t.notifyLock) {
            if (now - t.lastNotify < PROGRESS_INTERVAL_MS) return;
            t.lastNotify = now;
        }
        long max = 0;
        int maxIdx = idx;
        for (int i = 0; i < t.got.length(); i++) {
            long v = t.got.get(i);
            if (v > max) {
                max = v;
                maxIdx = i;
            }
        }
        long d = denom > 0 ? denom : t.size;
        int pct = d > 0 ? (int) Math.min(99, max * 100 / d) : 0;
        synchronized (t.lock) {
            if (pct < t.lastPercent) pct = t.lastPercent;
            else t.lastPercent = pct;
        }
        emitProgress(t, pct, max, t.speedBySrc.get(maxIdx), maxIdx, d, false);
    }

    private void emitProgress(DownloadTask t, int percent, long received, long speed, int srcIdx, long total, boolean done) {
        JSObject p = new JSObject();
        p.put("percent", percent);
        p.put("received", received);
        p.put("total", total > 0 ? total : t.size);
        p.put("speed", speed);
        p.put("index", srcIdx + 1);
        p.put("count", t.urls.size());
        if (done) p.put("done", true);
        runOnUi(() -> {
            if (currentTask == t) notifyListeners("downloadProgress", p);
        });
    }

    private boolean canInstall() {
        if (Build.VERSION.SDK_INT < 26) return true;
        return getContext().getPackageManager().canRequestPackageInstalls();
    }

    private void openUnknownSources() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getContext().getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(intent);
            } catch (Exception ignored) {
            }
        }
    }

    private File updatesDir() {
        Context ctx = getContext();
        File base = ctx.getExternalFilesDir(null);
        File dir = base != null ? new File(base, "updates") : new File(ctx.getCacheDir(), "updates");
        if (!dir.exists() && !dir.mkdirs()) dir = ctx.getCacheDir();
        return dir;
    }

    private static String safeName(String fileName) {
        if (fileName == null || !fileName.endsWith(".apk") || fileName.contains("/") || fileName.contains("\\")) {
            return "yunyu-ledger-update.apk";
        }
        return fileName;
    }

    private static boolean isValidApk(File f, String sha256, long size) {
        if (f == null || !f.exists() || !f.isFile()) return false;
        long len = f.length();
        if (len <= 0 || (size > 0 && len != size)) return false;
        try {
            return sha256Of(f).equalsIgnoreCase(sha256);
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256Of(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private void install(File apk) throws Exception {
        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            openUnknownSources();
            throw new Exception("请先在系统设置中允许「云屿记账」安装未知应用，返回后再点一次升级");
        }
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
    }

    private String getVersionName() {
        try {
            PackageInfo info = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    private static String msg(Exception e) {
        return e == null || e.getMessage() == null ? String.valueOf(e) : e.getMessage();
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private void runOnUi(Runnable r) {
        try {
            getBridge().getActivity().runOnUiThread(r);
        } catch (Exception ignored) {
        }
    }

    static class DownloadTask {
        final List<String> urls;
        final String sha256;
        final long size;
        final String fileName;
        final AtomicInteger nextIdx = new AtomicInteger(0);
        final AtomicLongArray got;
        final AtomicLongArray speedBySrc;
        final Set<HttpURLConnection> conns = Collections.synchronizedSet(new HashSet<>());
        final Object lock = new Object();
        final Object notifyLock = new Object();
        volatile boolean userCancelled = false;
        volatile boolean stopped = false;
        volatile boolean finished = false;
        volatile File winner = null;
        volatile String lastError = "所有下载源均失败";
        volatile int lastPercent = 0;
        long lastNotify = 0;

        DownloadTask(List<String> urls, String sha256, long size, String fileName) {
            this.urls = urls;
            this.sha256 = sha256;
            this.size = size;
            this.fileName = fileName;
            this.got = new AtomicLongArray(urls.size());
            this.speedBySrc = new AtomicLongArray(urls.size());
        }

        void cancelByUser() {
            userCancelled = true;
            disconnectAll();
        }

        void disconnectAll() {
            List<HttpURLConnection> list;
            synchronized (conns) {
                list = new ArrayList<>(conns);
            }
            for (HttpURLConnection c : list) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }

        void cleanupTmps(File dir) {
            if (winner != null && winner.exists()) winner.delete();
            for (int i = 0; i < urls.size(); i++) {
                File f = new File(dir, "dl_" + i + ".tmp");
                if (f.exists()) f.delete();
            }
            File legacy = new File(dir, "download.tmp");
            if (legacy.exists()) legacy.delete();
        }
    }
}
