package com.blankm.launcher.ui.splash;

import android.os.SystemClock;

import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

/** 验证真实 Handler 回调与前后台生命周期的关系。 */
@RunWith(AndroidJUnit4.class)
public class SplashLifecycleTest {
    private ActivityScenario<TestSplashActivity> scenario;

    @Before public void setUp() {
        TestSplashActivity.navigations.set(0);
        TestSplashActivity.delayMillis = 60000;
        scenario = ActivityScenario.launch(TestSplashActivity.class);
    }

    @After public void tearDown() {
        scenario.close();
        TestSplashActivity.delayMillis = 60000;
    }

    @Test public void pausedPageDoesNotNavigateAfterDelay() {
        scenario.moveToState(Lifecycle.State.CREATED);
        TestSplashActivity.delayMillis = 150;
        scenario.moveToState(Lifecycle.State.RESUMED);
        scenario.moveToState(Lifecycle.State.CREATED);
        SystemClock.sleep(250);
        assertEquals(0, TestSplashActivity.navigations.get());
        assertEquals(Lifecycle.State.CREATED, scenario.getState());
    }

    @Test public void destroyedPageRemovesPendingNavigation() {
        scenario.moveToState(Lifecycle.State.CREATED);
        TestSplashActivity.delayMillis = 150;
        scenario.moveToState(Lifecycle.State.RESUMED);
        scenario.close();
        SystemClock.sleep(250);
        assertEquals(0, TestSplashActivity.navigations.get());
    }

    @Test public void returningToForegroundNavigatesExactlyOnce() {
        scenario.moveToState(Lifecycle.State.CREATED);
        TestSplashActivity.delayMillis = 30;
        scenario.moveToState(Lifecycle.State.RESUMED);
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (TestSplashActivity.navigations.get() == 0 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10);
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(1, TestSplashActivity.navigations.get());
        while (scenario.getState() != Lifecycle.State.DESTROYED && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10);
        }
        assertEquals(Lifecycle.State.DESTROYED, scenario.getState());
        SystemClock.sleep(100);
        assertEquals(1, TestSplashActivity.navigations.get());
    }
}
