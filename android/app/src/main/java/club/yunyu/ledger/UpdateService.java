package club.yunyu.ledger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 应用内更新的下载服务（前台服务 + 部分唤醒锁）：
 *  - 应用切到后台 / 锁屏后下载继续，进度显示在系统通知里，下载完成发通知点按安装
 *  - 单源下载、省流量：同一时间只开一个连接，不并行下载两份
 *  - 卡住自动换源并断点续传：10 秒收不到数据即换下一个源，用 HTTP Range 从已下载的字节处继续，
 *    不重下整包；只有源不支持 Range 时才从 0 开始（始终只写一份临时文件）
 *  - 取消：断开连接并清理临时文件
 *  - 状态与进度写入 UpdateState，并通过应用内广播通知原生插件转发给网页层
 */
public class UpdateService extends Service {
    public static final String ACTION_START = "club.yunyu.ledger.action.UPDATE_START";
    public static final String EVENT_ACTION = "club.yunyu.ledger.action.UPDATE_EVENT";
    public static final String EXTRA_URLS = "urls";
    public static final String EXTRA_SHA256 = "sha256";
    public static final String EXTRA_SIZE = "size";
    public static final String EXTRA_FILE = "fileName";
    public static final String EXTRA_VERSION = "version";
    public static final String EXTRA_LATEST = "latestJson";
    public static final String EXTRA_AUTO_INSTALL = "autoInstall";
    public static final String EXTRA_AUTO_FILE = "autoInstallFile";
    public static final String EXTRA_AUTO_SHA = "autoInstallSha";
    public static final String EXTRA_AUTO_SIZE = "autoInstallSize";

    private static final String CH_PROGRESS = "yunyu_update_progress";
    private static final String CH_DONE = "yunyu_update_done";
    private static final int CONNECT_TIMEOUT = 8000;
    /** 单次读取最长等待：超过 10 秒收不到任何字节视为该源卡住，换源续传 */
    private static final int READ_TIMEOUT = 10000;
    private static final long PROGRESS_INTERVAL_MS = 150;
    private static final long NOTIFY_INTERVAL_MS = 600;
    private static final String TMP_NAME = "dl.part";

    private static volatile DownloadTask activeTask;

    private ExecutorService pool;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastNotifyAt = 0;
    private String version = "";
    private String fileName = "";
    private String sha256 = "";
    private String latestJson = "";
    private long expectedSize = 0;

    /** 供原生插件在网页层点「取消下载」时调用 */
    public static void cancelActive() {
        DownloadTask t = activeTask;
        if (t != null) t.cancelByUser();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        pool = Executors.newCachedThreadPool();
        ensureChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (activeTask != null && !activeTask.finished) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        List<String> urls = new ArrayList<>();
        String[] arr = intent.getStringArrayExtra(EXTRA_URLS);
        if (arr != null) {
            for (String u : arr) if (u != null && !u.isEmpty()) urls.add(u);
        }
        sha256 = intent.getStringExtra(EXTRA_SHA256);
        expectedSize = intent.getLongExtra(EXTRA_SIZE, 0L);
        fileName = UpdateInstall.safeName(intent.getStringExtra(EXTRA_FILE));
        String v = intent.getStringExtra(EXTRA_VERSION);
        version = v == null ? "" : v;
        String lj = intent.getStringExtra(EXTRA_LATEST);
        latestJson = lj == null ? "" : lj;
        if (urls.isEmpty() || sha256 == null || sha256.isEmpty()) {
            failWithoutTask("缺少下载地址或 SHA-256 校验值", startId);
            return START_NOT_STICKY;
        }
        // 立即进入前台（5 秒内必须调用 startForeground，否则系统会停止服务）
        try {
            Notification n = buildProgressNotification(0, 0);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(UpdateInstall.NOTIF_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(UpdateInstall.NOTIF_PROGRESS, n);
            }
        } catch (Exception ignored) {
        }
        acquireLocks();
        UpdateState.downloading(version, fileName, sha256, expectedSize, latestJson);
        broadcastState();
        final DownloadTask t = new DownloadTask(urls, sha256, expectedSize, fileName);
        activeTask = t;
        final File target = new File(UpdateInstall.updatesDir(this), fileName);
        pool.execute(() -> runTask(t, target));
        return START_NOT_STICKY;
    }

    private void failWithoutTask(String err, int startId) {
        UpdateState.error(err);
        broadcastState();
        stopSelf(startId);
    }

    private void runTask(DownloadTask t, File target) {
        File dir = UpdateInstall.updatesDir(this);
        File tmp = new File(dir, TMP_NAME);
        try {
            if (UpdateInstall.isValidApk(target, t.sha256, t.size)) {
                if (tmp.exists()) tmp.delete();
                onDone(target.length());
                return;
            }
            if (t.userCancelled) {
                onCancelled();
                return;
            }
            downloadFromSources(t, tmp);
            if (t.userCancelled) {
                onCancelled();
                return;
            }
            if (!t.completed) {
                onError(t.lastError);
                return;
            }
            if (target.exists()) target.delete();
            if (!tmp.renameTo(target)) {
                UpdateInstall.copyFile(tmp, target);
                tmp.delete();
            }
            onDone(target.length());
        } catch (Exception e) {
            onError(UpdateInstall.msg(e));
        } finally {
            t.finished = true;
            if (activeTask == t) activeTask = null;
            t.cleanupTmps(dir);
            releaseLocks();
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            } catch (Exception ignored) {
            }
            stopSelf();
        }
    }

    private void onDone(long len) {
        UpdateState.done(len);
        broadcastState();
        main.post(() -> {
            try {
                nm().cancel(UpdateInstall.NOTIF_PROGRESS);
            } catch (Exception ignored) {
            }
            // 应用在后台：发完成通知，点按后由 MainActivity 自动调起安装（Android 10+ 后台不能直接弹出安装界面）
            if (!UpdateState.foreground) {
                try {
                    nm().notify(UpdateInstall.NOTIF_DONE, buildDoneNotification());
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void onError(String err) {
        UpdateState.error(err);
        broadcastState();
        main.post(() -> {
            try {
                nm().cancel(UpdateInstall.NOTIF_PROGRESS);
            } catch (Exception ignored) {
            }
            if (!UpdateState.foreground) {
                try {
                    nm().notify(UpdateInstall.NOTIF_FAILED, buildFailedNotification(err));
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void onCancelled() {
        UpdateState.cancelled();
        broadcastState();
        main.post(() -> {
            try {
                nm().cancel(UpdateInstall.NOTIF_PROGRESS);
                nm().cancel(UpdateInstall.NOTIF_DONE);
                nm().cancel(UpdateInstall.NOTIF_FAILED);
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    public void onDestroy() {
        DownloadTask t = activeTask;
        if (t != null && !t.finished) {
            t.cancelByUser();
        }
        releaseLocks();
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {
        }
        if (pool != null) pool.shutdownNow();
        super.onDestroy();
    }

    /* ---------- 通知 ---------- */

    private NotificationManager nm() {
        return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private void ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationChannel p = new NotificationChannel(CH_PROGRESS, "更新下载进度", NotificationManager.IMPORTANCE_LOW);
            p.setShowBadge(false);
            p.setSound(null, null);
            NotificationChannel d = new NotificationChannel(CH_DONE, "更新完成提醒", NotificationManager.IMPORTANCE_HIGH);
            d.setShowBadge(true);
            nm().createNotificationChannel(p);
            nm().createNotificationChannel(d);
        } catch (Exception ignored) {
        }
    }

    private PendingIntent openAppIntent(boolean autoInstall) {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (autoInstall) {
            i.putExtra(EXTRA_AUTO_INSTALL, true);
            i.putExtra(EXTRA_AUTO_FILE, fileName);
            i.putExtra(EXTRA_AUTO_SHA, sha256);
            i.putExtra(EXTRA_AUTO_SIZE, expectedSize);
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, autoInstall ? 1002 : 1001, i, flags);
    }

    private Notification buildProgressNotification(int percent, long speed) {
        String v = version.isEmpty() ? "" : (" v" + version);
        String text = v + " · " + percent + "%" + (speed > 0 ? (" · " + fmtSpeed(speed)) : "");
        return new NotificationCompat.Builder(this, CH_PROGRESS)
                .setSmallIcon(R.drawable.ic_stat_update)
                .setContentTitle("云屿记账 正在下载更新")
                .setContentText(text.trim())
                .setProgress(100, Math.max(0, Math.min(100, percent)), percent <= 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openAppIntent(false))
                .build();
    }

    private Notification buildDoneNotification() {
        String v = version.isEmpty() ? "" : (" v" + version);
        return new NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_stat_update)
                .setContentTitle("云屿记账" + v + " 已下载完成")
                .setContentText("已通过 SHA-256 校验，点此安装新版本")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(openAppIntent(true))
                .build();
    }

    private Notification buildFailedNotification(String err) {
        return new NotificationCompat.Builder(this, CH_PROGRESS)
                .setSmallIcon(R.drawable.ic_stat_update)
                .setContentTitle("云屿记账 更新下载失败")
                .setContentText(err == null ? "点此返回应用重试" : err)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(false))
                .build();
    }

    private static String fmtSpeed(long bps) {
        if (bps >= 1048576) return String.format(Locale.US, "%.1f MB/s", bps / 1048576.0);
        return Math.max(0, bps / 1024) + " KB/s";
    }

    private void maybeNotify(int percent, long speed) {
        long now = System.currentTimeMillis();
        if (now - lastNotifyAt < NOTIFY_INTERVAL_MS) return;
        lastNotifyAt = now;
        try {
            nm().notify(UpdateInstall.NOTIF_PROGRESS, buildProgressNotification(percent, speed));
        } catch (Exception ignored) {
        }
    }

    /* ---------- 唤醒锁 ---------- */

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yunyu:update");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(20 * 60 * 1000L);
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                WifiManager.WifiLock lock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "yunyu:update");
                wifiLock = lock;
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        wakeLock = null;
        wifiLock = null;
    }

    /* ---------- 状态广播 ---------- */

    private void broadcastState() {
        broadcastRaw("state", UpdateState.snapshot());
    }

    private void broadcastProgress(int percent, long received, long total, long speed, int index, int count, boolean done) {
        try {
            JSONObject p = new JSONObject();
            p.put("percent", percent);
            p.put("received", received);
            p.put("total", total);
            p.put("speed", speed);
            p.put("index", index);
            p.put("count", count);
            if (done) p.put("done", true);
            broadcastRaw("progress", p.toString());
        } catch (Exception ignored) {
        }
    }

    private void broadcastRaw(String type, String payload) {
        try {
            Intent i = new Intent(EVENT_ACTION);
            i.setPackage(getPackageName());
            i.putExtra("type", type);
            i.putExtra("payload", payload);
            sendBroadcast(i);
        } catch (Exception ignored) {
        }
    }

    /* ---------- 单源下载：卡住换源 + 断点续传 ---------- */

    /**
     * 同一时间只连接一个源，只写一份临时文件：
     * 某个源失败或 10 秒无数据时换下一个源，带上 Range 从已下载的字节处续传；
     * 一轮下来有进展就再来一轮（最多两轮），全部源都无进展则失败。
     */
    private void downloadFromSources(DownloadTask t, File tmp) throws InterruptedException {
        int n = t.urls.size();
        if (tmp.exists()) tmp.delete();
        long have = 0;
        String lastErr = "所有下载源均失败";
        for (int round = 0; round < 2; round++) {
            long startHave = have;
            for (int i = 0; i < n; i++) {
                if (t.userCancelled) return;
                try {
                    have = fetchFrom(t, t.urls.get(i), tmp, i, n, have);
                    if (t.userCancelled) return;
                    long len = tmp.length();
                    if (t.size > 0 && len != t.size) {
                        throw new Exception("安装包大小不符");
                    }
                    if (!UpdateInstall.sha256Of(tmp).equalsIgnoreCase(t.sha256)) {
                        // 文件损坏：清掉重下，避免反复校验失败
                        tmp.delete();
                        have = 0;
                        throw new Exception("安装包校验失败（SHA-256 不匹配）");
                    }
                    t.completed = true;
                    return;
                } catch (Exception e) {
                    if (t.userCancelled) return;
                    lastErr = UpdateInstall.msg(e);
                    have = tmp.exists() ? tmp.length() : 0;
                }
            }
            // 一轮下来没有任何新增字节，再试也不会更好
            if (have == 0 || have <= startHave) break;
        }
        t.lastError = lastErr;
    }

    /**
     * 从单个源把数据写到 out（续传时追加），返回写完后 out 的总字节数。
     * 失败时保留已写入的字节，供下一个源用 Range 续传。
     */
    private long fetchFrom(DownloadTask t, String url, File out, int idx, int count, long have) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        t.conns.add(conn);
        FileOutputStream fos = null;
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "YunyuLedger/" + UpdateInstall.versionName(this));
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (have > 0) {
                conn.setRequestProperty("Range", "bytes=" + have + "-");
            }
            int code = conn.getResponseCode();
            long total;
            boolean append;
            if (code == 206) {
                String cr = conn.getHeaderField("Content-Range"); // bytes start-end/total
                long start = parseContentRangeStart(cr);
                long crTotal = parseContentRangeTotal(cr);
                if (start != have) {
                    // 源返回的区间与本地不符：不能用，换下一个源（保留已有字节）
                    throw new Exception("下载源续传区间不符");
                }
                total = crTotal > 0 ? crTotal : (conn.getContentLength() > 0 ? have + conn.getContentLength() : t.size);
                append = true;
            } else if (code == 200) {
                // 源不支持 Range：只能从 0 开始，清空旧的部分文件，始终只保留这一份
                if (have > 0) {
                    deleteQuietly(out);
                    have = 0;
                }
                long cl = conn.getContentLength();
                total = cl > 0 ? cl : t.size;
                append = false;
            } else if (code == 416 && have > 0) {
                long crTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                if ((t.size > 0 && have == t.size) || (crTotal > 0 && crTotal == have)) return have;
                deleteQuietly(out);
                throw new Exception("下载源续传位置无效");
            } else {
                throw new Exception("下载失败 HTTP " + code);
            }
            long denom = total > 0 ? total : t.size;
            fos = new FileOutputStream(out, append);
            byte[] buf = new byte[65536];
            long received = have;
            long lastAt = System.currentTimeMillis();
            long lastBytes = received;
            long speed = 0;
            try (InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (t.userCancelled) throw new Exception("已停止");
                    fos.write(buf, 0, n);
                    received += n;
                    long now = System.currentTimeMillis();
                    if (now - lastAt >= 400) {
                        long inst = (received - lastBytes) * 1000 / Math.max(1, now - lastAt);
                        speed = speed == 0 ? inst : (speed * 2 + inst) / 3;
                        lastAt = now;
                        lastBytes = received;
                    }
                    reportProgress(t, idx, count, received, denom, speed);
                }
            }
            if (received <= 0) throw new Exception("未收到数据");
            if (denom > 0 && received < denom) {
                throw new Exception("连接中断，已下载 " + received + " 字节，可从断点继续");
            }
            return received;
        } finally {
            if (fos != null) {
                try {
                    fos.flush();
                    fos.close();
                } catch (Exception ignored) {
                }
            }
            t.conns.remove(conn);
            conn.disconnect();
        }
    }

    /** 解析 Content-Range: bytes start-end/total 的 start，解析不了返回 -1 */
    private static long parseContentRangeStart(String cr) {
        try {
            if (cr == null) return -1;
            String s = cr.trim().toLowerCase(Locale.US);
            if (!s.startsWith("bytes ")) return -1;
            s = s.substring(6).trim();
            int dash = s.indexOf('-');
            if (dash <= 0) return -1;
            return Long.parseLong(s.substring(0, dash).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** 解析 Content-Range 里的 total，解析不了（如 * 或缺失）返回 -1 */
    private static long parseContentRangeTotal(String cr) {
        try {
            if (cr == null) return -1;
            int slash = cr.lastIndexOf('/');
            if (slash < 0) return -1;
            String s = cr.substring(slash + 1).trim();
            if (s.equals("*")) return -1;
            return Long.parseLong(s);
        } catch (Exception e) {
            return -1;
        }
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null && f.exists()) f.delete();
        } catch (Exception ignored) {
        }
    }

    private void reportProgress(DownloadTask t, int idx, int count, long received, long denom, long speed) {
        long now = System.currentTimeMillis();
        synchronized (t.notifyLock) {
            if (now - t.lastNotify < PROGRESS_INTERVAL_MS) return;
            t.lastNotify = now;
        }
        long d = denom > 0 ? denom : t.size;
        int pct = d > 0 ? (int) Math.min(99, received * 100 / d) : 0;
        UpdateState.progress(pct, received, d, speed, idx + 1, count);
        broadcastProgress(pct, received, d, speed, idx + 1, count, false);
        maybeNotify(pct, speed);
    }

    static class DownloadTask {
        final List<String> urls;
        final String sha256;
        final long size;
        final String fileName;
        final Set<HttpURLConnection> conns = Collections.synchronizedSet(new HashSet<>());
        final Object notifyLock = new Object();
        volatile boolean userCancelled = false;
        volatile boolean finished = false;
        volatile boolean completed = false;
        volatile String lastError = "所有下载源均失败";
        long lastNotify = 0;

        DownloadTask(List<String> urls, String sha256, long size, String fileName) {
            this.urls = urls;
            this.sha256 = sha256;
            this.size = size;
            this.fileName = fileName;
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
            deleteQuietly(new File(dir, TMP_NAME));
            for (int i = 0; i < urls.size(); i++) {
                deleteQuietly(new File(dir, "dl_" + i + ".tmp"));
            }
            deleteQuietly(new File(dir, "download.tmp"));
        }
    }
}
