package club.yunyu.ledger;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.os.Build;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 云屿记账原生能力：
 *  - getVersion：读取真实安装版本（versionName / versionCode）
 *  - hasCached：查询本地是否已有校验通过的升级包（有则可直接安装，不重复下载）
 *  - installCached：直接调起已下载并校验通过的安装包的系统安装界面（前台操作）
 *  - startDownload：启动前台服务 UpdateService 在后台下载升级包（单源下载省流量、卡住换源断点续传、通知栏显示进度，切后台/锁屏继续）
 *  - getDownloadState：读取当前下载状态快照（网页层回到前台时恢复进度/完成/失败界面）
 *  - cancelDownload：取消后台下载
 *  - downloadAndInstall：兼容旧调用——本机已有合法安装包则直接安装，否则启动后台下载
 *  - canInstall / openInstallSettings：查询并引导「安装未知应用」权限
 *  - 下载进度与状态通过 downloadProgress / downloadState 事件回传网页层
 */
@CapacitorPlugin(name = "LedgerNative")
public class LedgerNativePlugin extends Plugin {
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private BroadcastReceiver updateReceiver;
    private boolean receiverRegistered = false;

    @Override
    public void load() {
        super.load();
        updateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    String type = intent.getStringExtra("type");
                    String payload = intent.getStringExtra("payload");
                    if (payload == null || payload.isEmpty()) return;
                    JSObject obj = new JSObject(payload);
                    notifyListeners("progress".equals(type) ? "downloadProgress" : "downloadState", obj);
                } catch (Exception ignored) {
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter(UpdateService.EVENT_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                getContext().registerReceiver(updateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                getContext().registerReceiver(updateReceiver, f);
            }
            receiverRegistered = true;
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void handleOnDestroy() {
        if (receiverRegistered) {
            try {
                getContext().unregisterReceiver(updateReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        super.handleOnDestroy();
    }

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
            call.reject(UpdateInstall.msg(e));
        }
    }

    @PluginMethod
    public void canInstall(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("allowed", UpdateInstall.canInstall(getContext()));
        call.resolve(ret);
    }

    @PluginMethod
    public void openInstallSettings(PluginCall call) {
        UpdateInstall.openUnknownSources(getActivity());
        call.resolve();
    }

    @PluginMethod
    public void hasCached(PluginCall call) {
        final String sha256 = call.getString("sha256");
        final long size = call.getLong("size", 0L);
        final String fileName = UpdateInstall.safeName(call.getString("fileName"));
        if (sha256 == null || sha256.isEmpty()) {
            JSObject ret = new JSObject();
            ret.put("cached", false);
            call.resolve(ret);
            return;
        }
        pool.execute(() -> {
            boolean ok = false;
            try {
                ok = UpdateInstall.isValidApk(new File(UpdateInstall.updatesDir(getContext()), fileName), sha256, size);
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
    public void getDownloadState(PluginCall call) {
        try {
            call.resolve(new JSObject(UpdateState.snapshot()));
        } catch (Exception e) {
            call.reject(UpdateInstall.msg(e));
        }
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        UpdateService.cancelActive();
        call.resolve();
    }

    @PluginMethod
    public void installCached(PluginCall call) {
        final String sha256 = call.getString("sha256");
        final long size = call.getLong("size", 0L);
        final String fileName = UpdateInstall.safeName(call.getString("fileName"));
        if (sha256 == null || sha256.isEmpty()) {
            call.reject("缺少安装包校验值");
            return;
        }
        pool.execute(() -> {
            final File f = new File(UpdateInstall.updatesDir(getContext()), fileName);
            if (!UpdateInstall.isValidApk(f, sha256, size)) {
                runOnUi(() -> call.reject("安装包不存在或校验失败，请重新下载"));
                return;
            }
            runOnUi(() -> {
                try {
                    UpdateInstall.install(getActivity(), f);
                    try {
                        ((NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE)).cancel(UpdateInstall.NOTIF_DONE);
                    } catch (Exception ignored) {
                    }
                    JSObject r = new JSObject();
                    r.put("installed", true);
                    r.put("cached", true);
                    call.resolve(r);
                } catch (Exception e) {
                    call.reject(UpdateInstall.msg(e));
                }
            });
        });
    }

    @PluginMethod
    public void startDownload(PluginCall call) {
        JSArray arr = call.getArray("urls");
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
        String sha256 = call.getString("sha256");
        long size = call.getLong("size", 0L);
        String fileName = UpdateInstall.safeName(call.getString("fileName"));
        String version = call.getString("version", "");
        String latest = call.getString("latestJson", "");
        if (urls.isEmpty() || sha256 == null || sha256.isEmpty()) {
            call.reject("缺少下载地址或 SHA-256 校验值");
            return;
        }
        if ("downloading".equals(UpdateState.currentState())) {
            call.reject("正在下载中，请稍候或先取消当前下载", "BUSY");
            return;
        }
        Context ctx = getContext();
        // Android 13+ 通知权限：用于在后台显示下载进度与完成提醒；拒绝也不影响下载
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runOnUi(() -> {
                try {
                    androidx.core.app.ActivityCompat.requestPermissions(getActivity(),
                            new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 7301);
                } catch (Exception ignored) {
                }
            });
        }
        try {
            Intent i = new Intent(ctx, UpdateService.class);
            i.setAction(UpdateService.ACTION_START);
            i.putExtra(UpdateService.EXTRA_URLS, urls.toArray(new String[0]));
            i.putExtra(UpdateService.EXTRA_SHA256, sha256);
            i.putExtra(UpdateService.EXTRA_SIZE, size);
            i.putExtra(UpdateService.EXTRA_FILE, fileName);
            i.putExtra(UpdateService.EXTRA_VERSION, version == null ? "" : version);
            i.putExtra(UpdateService.EXTRA_LATEST, latest == null ? "" : latest);
            androidx.core.content.ContextCompat.startForegroundService(ctx, i);
            JSObject r = new JSObject();
            r.put("started", true);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("无法启动后台下载：" + UpdateInstall.msg(e));
        }
    }

    /** 兼容旧调用：本机已有校验通过的包就直接安装，否则启动后台服务下载 */
    @PluginMethod
    public void downloadAndInstall(PluginCall call) {
        String sha256 = call.getString("sha256");
        long size = call.getLong("size", 0L);
        String fileName = UpdateInstall.safeName(call.getString("fileName"));
        if (sha256 != null && !sha256.isEmpty()) {
            File f = new File(UpdateInstall.updatesDir(getContext()), fileName);
            if (UpdateInstall.isValidApk(f, sha256, size)) {
                runOnUi(() -> {
                    try {
                        UpdateInstall.install(getActivity(), f);
                        JSObject r = new JSObject();
                        r.put("installed", true);
                        r.put("cached", true);
                        call.resolve(r);
                    } catch (Exception e) {
                        call.reject(UpdateInstall.msg(e));
                    }
                });
                return;
            }
        }
        startDownload(call);
    }

    private void runOnUi(Runnable r) {
        try {
            getBridge().getActivity().runOnUiThread(r);
        } catch (Exception ignored) {
        }
    }
}
