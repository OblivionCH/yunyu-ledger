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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 应用内更新的下载服务（前台服务 + 部分唤醒锁）：
 *  - 应用切到后台 / 锁屏后下载继续，进度显示在系统通知里，下载完成发通知点按安装
 *  - 双源竞速：两个镜像同时下载，先完成且 SHA-256/大小校验通过的胜出；单个源 10 秒无数据自动换下一个
 *  - 取消：断开全部连接并清理临时文件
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
    private static final int WORKERS = 2;
    private static final int CONNECT_TIMEOUT = 8000;
    private static final int READ_TIMEOUT = 10000;
    private static final long PROGRESS_INTERVAL_MS = 150;
    private static final long NOTIFY_INTERVAL_MS = 600;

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
        try {
            if (UpdateInstall.isValidApk(target, t.sha256, t.size)) {
                onDone(target.length());
                return;
            }
            downloadWithRace(t, dir);
            if (t.userCancelled) {
                onCancelled();
                return;
            }
            if (t.winner == null) {
                onError(t.lastError);
                return;
            }
            if (target.exists()) target.delete();
            if (!t.winner.renameTo(target)) {
                UpdateInstall.copyFile(t.winner, target);
                t.winner.delete();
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

    /* ---------- 双源竞速下载 ---------- */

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
                    long tot = t.size > 0 ? t.size : out.length();
                    t.lastPercent = 100;
                    UpdateState.progress(100, tot, tot, 0, idx + 1, t.urls.size());
                    broadcastProgress(100, tot, tot, 0, idx + 1, t.urls.size(), true);
                    t.disconnectAll();
                } else if (out.exists()) {
                    out.delete();
                }
                return;
            } catch (Exception e) {
                if (out.exists()) out.delete();
                if (t.userCancelled || t.stopped) return;
                t.lastError = UpdateInstall.msg(e);
            }
        }
    }

    private void fetchToFile(DownloadTask t, String url, File out, int idx) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        t.conns.add(conn);
        FileOutputStream fos = null;
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "YunyuLedger/" + UpdateInstall.versionName(this));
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
            String hash = UpdateInstall.hex(md.digest());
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
        long sp = t.speedBySrc.get(maxIdx);
        UpdateState.progress(pct, max, d, sp, maxIdx + 1, t.urls.size());
        broadcastProgress(pct, max, d, sp, maxIdx + 1, t.urls.size(), false);
        maybeNotify(pct, sp);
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
