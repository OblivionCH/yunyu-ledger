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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 云屿记账原生能力：
 *  - getVersion：读取真实安装版本（versionName / versionCode），供应用内检查更新判断是否更新
 *  - downloadAndInstall：按候选地址依次下载升级包，边下边算 SHA-256，校验通过后经 FileProvider 调起系统安装
 *  - canInstall / openInstallSettings：查询并引导「安装未知应用」权限
 *  - 下载进度通过 downloadProgress 事件回传网页层
 */
@CapacitorPlugin(name = "LedgerNative")
public class LedgerNativePlugin extends Plugin {
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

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
            call.reject(e.getMessage() == null ? e.toString() : e.getMessage());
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
    public void downloadAndInstall(PluginCall call) {
        JSArray urls = call.getArray("urls");
        String sha256 = call.getString("sha256");
        long expectedSize = call.getLong("size", 0L);
        String fileName = call.getString("fileName", "yunyu-ledger-update.apk");
        if (urls == null || urls.length() == 0 || sha256 == null || sha256.isEmpty()) {
            call.reject("缺少下载地址或 SHA-256 校验值");
            return;
        }
        if (fileName == null || !fileName.endsWith(".apk") || fileName.contains("/") || fileName.contains("\\")) {
            fileName = "yunyu-ledger-update.apk";
        }
        final String fname = fileName;
        pool.execute(() -> {
            String lastError = "所有下载源均失败";
            for (int i = 0; i < urls.length(); i++) {
                String url;
                try {
                    url = urls.getString(i);
                } catch (Exception e) {
                    continue;
                }
                if (url == null || url.isEmpty()) continue;
                try {
                    File apk = download(url, sha256, expectedSize, fname);
                    install(apk);
                    runOnUi(call::resolve);
                    return;
                } catch (Exception e) {
                    lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                }
            }
            final String err = lastError;
            runOnUi(() -> call.reject(err));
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

    private File download(String url, String sha256, long expectedSize, String fileName) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "YunyuLedger/" + getVersionName());
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("下载失败 HTTP " + code);
        long totalLen = conn.getContentLength();
        Context ctx = getContext();
        File dir = new File(ctx.getExternalFilesDir(null), "updates");
        if (!dir.exists() && !dir.mkdirs()) dir = ctx.getCacheDir();
        File tmp = new File(dir, "download.tmp");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = 0;
        long lastNotify = 0;
        try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                total += n;
                long now = System.currentTimeMillis();
                if (now - lastNotify > 120) {
                    lastNotify = now;
                    long denom = totalLen > 0 ? totalLen : expectedSize;
                    if (denom > 0) {
                        int pct = (int) Math.min(99, total * 100 / denom);
                        JSObject p = new JSObject();
                        p.put("percent", pct);
                        p.put("received", total);
                        p.put("total", denom);
                        runOnUi(() -> notifyListeners("downloadProgress", p));
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        String hash = hex(md.digest());
        if (!hash.equalsIgnoreCase(sha256)) {
            tmp.delete();
            throw new Exception("安装包校验失败（SHA-256 不匹配）");
        }
        if (expectedSize > 0 && total != expectedSize) {
            tmp.delete();
            throw new Exception("安装包大小不符");
        }
        File apk = new File(dir, fileName);
        if (apk.exists()) apk.delete();
        if (!tmp.renameTo(apk)) {
            java.nio.file.Files.copy(tmp.toPath(), apk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.delete();
        }
        return apk;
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

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private void runOnUi(Runnable r) {
        getBridge().getActivity().runOnUiThread(r);
    }
}
