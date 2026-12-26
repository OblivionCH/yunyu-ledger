package club.yunyu.ledger;

import android.os.Bundle;
import androidx.activity.OnBackPressedCallback;
import com.getcapacitor.BridgeActivity;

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
    }
}
