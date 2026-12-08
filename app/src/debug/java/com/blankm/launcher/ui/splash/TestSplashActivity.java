package com.blankm.launcher.ui.splash;

import java.util.concurrent.atomic.AtomicInteger;

/** 不启动真实主页面，记录真实 Handler 延迟回调触发的一次性导航。 */
public class TestSplashActivity extends SplashActivity {
    public static final AtomicInteger navigations = new AtomicInteger();
    public static volatile long delayMillis = 60000;
    @Override protected long getNavigationDelayMillis() { return delayMillis; }
    @Override protected void openMainActivity() {
        navigations.incrementAndGet();
        finish();
    }
}
