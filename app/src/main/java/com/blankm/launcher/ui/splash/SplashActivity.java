package com.blankm.launcher.ui.splash;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;

import com.blankm.launcher.R;
import com.blankm.launcher.ui.MainActivity;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 启动过渡页面：展示居中 Logo，延迟 500 毫秒后进入主页面。
 * 延迟回调绑定主线程 Handler；当前演示没有在销毁时取消该回调。
 */
public class SplashActivity extends AppCompatActivity {

    /**
     * 加载启动页布局，并在主线程安排一次跳转。
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_splash);
        // 延迟仅用于演示启动页停留效果，不代表后台初始化任务已全部完成。
        new Handler().postDelayed(new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SplashActivity.this, MainActivity.class));
                // 移除启动页，避免返回键再次进入启动过渡流程。
                finish();
            }
        },500);
    }
}
