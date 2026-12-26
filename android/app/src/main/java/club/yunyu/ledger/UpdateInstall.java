package club.yunyu.ledger;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;

/** 升级包相关工具：目录、文件名、SHA-256 校验、安装未知应用权限与调起系统安装 */
final class UpdateInstall {
    static final int NOTIF_PROGRESS = 1001;
    static final int NOTIF_DONE = 1002;
    static final int NOTIF_FAILED = 1003;

    private UpdateInstall() {
    }

    static File updatesDir(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        File dir = base != null ? new File(base, "updates") : new File(ctx.getCacheDir(), "updates");
        if (!dir.exists() && !dir.mkdirs()) dir = ctx.getCacheDir();
        return dir;
    }

    static String safeName(String fileName) {
        if (fileName == null || !fileName.endsWith(".apk") || fileName.contains("/") || fileName.contains("\\")) {
            return "yunyu-ledger-update.apk";
        }
        return fileName;
    }

    static boolean isValidApk(File f, String sha256, long size) {
        if (f == null || !f.exists() || !f.isFile()) return false;
        long len = f.length();
        if (len <= 0 || (size > 0 && len != size)) return false;
        try {
            return sha256Of(f).equalsIgnoreCase(sha256);
        } catch (Exception e) {
            return false;
        }
    }

    static String sha256Of(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    static String msg(Throwable e) {
        return e == null || e.getMessage() == null ? String.valueOf(e) : e.getMessage();
    }

    static boolean canInstall(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return true;
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    static void openUnknownSources(Context ctx) {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()));
                if (!(ctx instanceof android.app.Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
            } catch (Exception ignored) {
            }
        }
    }

    static void install(Context ctx, File apk) throws Exception {
        if (!canInstall(ctx)) {
            openUnknownSources(ctx);
            throw new Exception("请先在系统设置中允许「云屿记账」安装未知应用，返回后再点一次安装");
        }
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
    }

    static String versionName(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception e) {
            return "0";
        }
    }
}
