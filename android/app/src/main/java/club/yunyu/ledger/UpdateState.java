package club.yunyu.ledger;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 应用内更新下载的全局状态（同进程共享）：
 *  - 后台前台服务 UpdateService 负责下载并更新这里的状态
 *  - 原生插件 getDownloadState 读取快照；网页层回到前台时据此恢复进度/完成/失败界面
 *  - foreground 由 MainActivity 的 onResume/onPause 维护，决定下载完成后是否弹通知
 *  - consumed 表示「已完成安装包已由通知点击自动调起过安装」，避免网页层再次自动调起
 */
final class UpdateState {
    private static final Object LOCK = new Object();
    private static String state = "idle";
    private static String error = "";
    private static String version = "";
    private static String fileName = "";
    private static String sha256 = "";
    private static String latest = "";
    private static long size = 0;
    private static long received = 0;
    private static long total = 0;
    private static long speed = 0;
    private static int percent = 0;
    private static int index = 0;
    private static int count = 0;
    private static long updatedAt = 0;
    private static boolean consumed = false;
    static volatile boolean foreground = false;

    private UpdateState() {
    }

    static String currentState() {
        synchronized (LOCK) {
            return state;
        }
    }

    static String getFileName() {
        synchronized (LOCK) {
            return fileName;
        }
    }

    static String getSha256() {
        synchronized (LOCK) {
            return sha256;
        }
    }

    static long getSize() {
        synchronized (LOCK) {
            return size;
        }
    }

    static void downloading(String v, String fname, String sha, long expectedSize, String latestJson) {
        synchronized (LOCK) {
            state = "downloading";
            error = "";
            version = v == null ? "" : v;
            fileName = fname == null ? "" : fname;
            sha256 = sha == null ? "" : sha;
            size = expectedSize;
            received = 0;
            total = expectedSize;
            speed = 0;
            percent = 0;
            index = 0;
            count = 0;
            latest = latestJson == null ? "" : latestJson;
            consumed = false;
            updatedAt = System.currentTimeMillis();
        }
    }

    static void progress(int pct, long recv, long tot, long spd, int idx, int cnt) {
        synchronized (LOCK) {
            if (!"downloading".equals(state)) return;
            percent = pct;
            received = recv;
            if (tot > 0) total = tot;
            speed = spd;
            index = idx;
            count = cnt;
            updatedAt = System.currentTimeMillis();
        }
    }

    static void done(long finalLen) {
        synchronized (LOCK) {
            state = "done";
            error = "";
            percent = 100;
            speed = 0;
            if (finalLen > 0) {
                received = finalLen;
                if (total <= 0) total = finalLen;
                if (size <= 0) size = finalLen;
            }
            updatedAt = System.currentTimeMillis();
        }
    }

    static void error(String err) {
        synchronized (LOCK) {
            state = "error";
            error = err == null ? "未知错误" : err;
            speed = 0;
            updatedAt = System.currentTimeMillis();
        }
    }

    static void cancelled() {
        synchronized (LOCK) {
            state = "cancelled";
            speed = 0;
            updatedAt = System.currentTimeMillis();
        }
    }

    static void markConsumed() {
        synchronized (LOCK) {
            consumed = true;
        }
    }

    static String snapshot() {
        synchronized (LOCK) {
            JSONObject o = new JSONObject();
            try {
                o.put("state", state);
                o.put("error", error);
                o.put("version", version);
                o.put("fileName", fileName);
                o.put("sha256", sha256);
                o.put("size", size);
                o.put("percent", percent);
                o.put("received", received);
                o.put("total", total);
                o.put("speed", speed);
                o.put("index", index);
                o.put("count", count);
                o.put("updatedAt", updatedAt);
                o.put("consumed", consumed);
                o.put("foreground", foreground);
                if (latest != null && !latest.isEmpty()) {
                    try {
                        o.put("latest", new JSONObject(latest));
                    } catch (JSONException ignored) {
                    }
                }
            } catch (JSONException ignored) {
            }
            return o.toString();
        }
    }
}
