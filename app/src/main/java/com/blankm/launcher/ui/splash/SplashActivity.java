package com.blankm.launcher.ui.splash;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.blankm.launcher.R;
import com.blankm.launcher.ui.MainActivity;

import androidx.appcompat.app.AppCompatActivity;

/** 启动过渡页：仅在前台安排跳转，暂停或销毁时取消，避免旧页面延迟启动主页面。 */
public class SplashActivity extends AppCompatActivity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean resumed;
    private boolean navigated;
    private final Runnable navigate = new Runnable() {
        @Override
        public void run() {
            if (!resumed || navigated || isFinishing()) {
                return;
            }
            navigated = true;
            openMainActivity();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_splash);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(navigate);
        if (!navigated) {
            handler.postDelayed(navigate, getNavigationDelayMillis());
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(navigate);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        handler.removeCallbacks(navigate);
        super.onDestroy();
    }

    /** 默认保留 500 毫秒过渡时间，测试页面可覆盖为可控延迟。 */
    protected long getNavigationDelayMillis() { return 500; }

    /** 与延迟调度分离，便于在设备测试中观察一次性跳转而不创建额外业务页面。 */
    protected void openMainActivity() {
        startActivity(new Intent(this, MainActivity.class));
        finish();
    }
}
