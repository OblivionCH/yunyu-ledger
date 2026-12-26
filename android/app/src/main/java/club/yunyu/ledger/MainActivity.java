package club.yunyu.ledger;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import com.getcapacitor.BridgeActivity;
import java.io.File;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        /* 先注册原生插件，再交给父类初始化 Bridge */
        registerPlugin(LedgerNativePlugin.class);
        super.onCreate(savedInstanceState);
        /* 返回键先交给网页层：关弹层/抽屉 → 回到上一分段 → 回到记账台；网页层不处理时才退出 */
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (getBridge() == null || getBridge().getWebView() == null) {
                    finish();
                    return;
                }
                getBridge().getWebView().evaluateJavascript(
                        "(function(){try{return !!(window.__handleBack&&window.__handleBack())}catch(e){return false}})()",
                        value -> {
                            if (!"true".equals(value)) finish();
                        });
            }
        });
        handleAutoInstall(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutoInstall(intent);
    }

    @Override
    public void onResume() {
        super.onResume();
        UpdateState.foreground = true;
    }

    @Override
    public void onPause() {
        UpdateState.foreground = false;
        super.onPause();
    }

    /** 用户点「更新已下载完成」通知进入时，直接调起系统安装界面 */
    private void handleAutoInstall(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(UpdateService.EXTRA_AUTO_INSTALL, false)) return;
        intent.removeExtra(UpdateService.EXTRA_AUTO_INSTALL);
        // 通知点击已由原生处理（调起安装或引导授权），标记后网页层回前台不再重复自动调起
        UpdateState.markConsumed();
        String name = intent.getStringExtra(UpdateService.EXTRA_AUTO_FILE);
        if (name == null || name.isEmpty()) name = UpdateState.getFileName();
        String sha = intent.getStringExtra(UpdateService.EXTRA_AUTO_SHA);
        if (sha == null || sha.isEmpty()) sha = UpdateState.getSha256();
        long size = intent.getLongExtra(UpdateService.EXTRA_AUTO_SIZE, 0L);
        if (size <= 0) size = UpdateState.getSize();
        try {
            File apk = new File(UpdateInstall.updatesDir(this), UpdateInstall.safeName(name));
            if (!apk.exists()) {
                Toast.makeText(this, "安装包已不存在，请在应用内重新下载", Toast.LENGTH_LONG).show();
                return;
            }
            if (sha != null && !sha.isEmpty() && !UpdateInstall.isValidApk(apk, sha, size)) {
                Toast.makeText(this, "安装包校验失败，请在应用内重新下载", Toast.LENGTH_LONG).show();
                return;
            }
            UpdateInstall.install(this, apk);
        } catch (Exception e) {
            Toast.makeText(this, UpdateInstall.msg(e), Toast.LENGTH_LONG).show();
        }
    }
}
