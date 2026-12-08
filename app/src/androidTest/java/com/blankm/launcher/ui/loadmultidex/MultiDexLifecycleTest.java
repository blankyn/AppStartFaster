package com.blankm.launcher.ui.loadmultidex;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;

import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.Timeout;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 使用真实 Activity 生命周期及主线程，安装器由门闩控制，不执行系统 dex 安装。 */
@RunWith(AndroidJUnit4.class)
public class MultiDexLifecycleTest {
    // 限制整个用例，不把页面切换耗时误算成模拟安装失败。
    @Rule public final Timeout timeout = Timeout.seconds(60);
    private Context application;
    private ExecutorService worker;
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);
    private final AtomicInteger installs = new AtomicInteger();
    private final AtomicInteger terminals = new AtomicInteger();
    private final AtomicReference<Throwable> receivedFailure = new AtomicReference<>();
    private final AtomicBoolean callbacksOnMain = new AtomicBoolean(true);
    private final AtomicBoolean installOffMain = new AtomicBoolean();
    private final AtomicReference<Context> installContext = new AtomicReference<>();
    private Exception expectedFailure;
    private MultiDexLoadController controller;
    private ActivityScenario<TestLoadMultiDexActivity> scenario;
    private File marker;

    @Before public void setUp() throws Exception {
        application = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        worker = Executors.newSingleThreadExecutor();
        marker = new File(application.getCacheDir(), "load_dex.tmp");
        if (marker.exists()) { assertTrue(marker.delete()); }
        assertTrue(marker.createNewFile());
    }

    @After public void tearDown() throws Exception {
        // 先放行工作线程，即使页面关闭或断言失败，也不能遗留被测试门闩卡住的安装。
        release.countDown();
        try {
            if (scenario != null) { scenario.close(); }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            TestLoadMultiDexActivity.testController = null;
            if (marker.exists()) { assertTrue(marker.delete()); }
        }
    }

    private void createController(final Exception failure) throws Exception {
        expectedFailure = failure;
        controller = new MultiDexLoadController(worker, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) throws Exception {
                installContext.set(context);
                installOffMain.set(Looper.getMainLooper() != Looper.myLooper());
                installs.incrementAndGet();
                entered.countDown();
                release.await(); // 安装器仅由测试显式放行；整体超时由 Timeout 规则负责。
                if (failure != null) { throw failure; }
            }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) {
                        if (Looper.getMainLooper() != Looper.myLooper()) { callbacksOnMain.set(false); }
                        if (state == MultiDexLoadController.State.SUCCEEDED || state == MultiDexLoadController.State.FAILED) {
                            receivedFailure.set(error);
                            terminals.incrementAndGet();
                            completed.countDown();
                        }
                    }
                });
                TestLoadMultiDexActivity.testController = controller;
            }
        });
    }

    @Test public void resumeAndRecreateDoNotRestartInstallation() throws Exception {
        createController(null);
        scenario = ActivityScenario.launch(TestLoadMultiDexActivity.class);
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        scenario.moveToState(Lifecycle.State.CREATED);
        scenario.moveToState(Lifecycle.State.RESUMED);
        scenario.recreate();
        assertEquals(1, installs.get());
        release.countDown();
        awaitCompletion();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(1, terminals.get());
        awaitDestroyed();
        assertFalse(marker.exists());
    }

    @Test public void stoppedPageDoesNotConsumeResultAndNewListenerReceivesReplay() throws Exception {
        createController(null);
        scenario = ActivityScenario.launch(TestLoadMultiDexActivity.class);
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        scenario.moveToState(Lifecycle.State.CREATED);
        release.countDown();
        awaitCompletion();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(Lifecycle.State.CREATED, scenario.getState());
        final AtomicReference<MultiDexLoadController.State> replay = new AtomicReference<>();
        onMain(new Runnable() {
            @Override public void run() {
                MultiDexLoadController.Listener listener = new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) {
                        replay.set(state);
                    }
                };
                controller.addListener(listener);
                controller.removeListener(listener);
            }
        });
        assertEquals(MultiDexLoadController.State.SUCCEEDED, replay.get());
        assertEquals(1, installs.get());
    }

    @Test public void destroyingPageDoesNotCancelSharedInstallationOrReceiveResult() throws Exception {
        createController(null);
        scenario = ActivityScenario.launch(TestLoadMultiDexActivity.class);
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        scenario.close();
        release.countDown();
        awaitCompletion();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        awaitDestroyed();
        assertFalse(marker.exists());
        assertEquals(1, installs.get());
        assertEquals(1, terminals.get());
    }

    @Test public void failedInstallReleasesMarkerAndFinishesForegroundPage() throws Exception {
        createController(new IOException("test install failure"));
        scenario = ActivityScenario.launch(TestLoadMultiDexActivity.class);
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        release.countDown();
        awaitCompletion();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        awaitDestroyed();
        assertFalse(marker.exists());
        assertEquals(1, terminals.get());
    }

    @Test public void removedListenerGetsNoQueuedCompletionAndUsesApplicationContext() throws Exception {
        createController(null);
        final AtomicInteger detachedCalls = new AtomicInteger();
        final MultiDexLoadController.Listener detached = new MultiDexLoadController.Listener() {
            @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) {
                if (state == MultiDexLoadController.State.SUCCEEDED) { detachedCalls.incrementAndGet(); }
            }
        };
        final Context wrapper = new ContextWrapper(application) {
            @Override public Context getApplicationContext() { return application; }
            @Override public File getCacheDir() { throw new AssertionError("Do not retain page context"); }
        };
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(detached);
                controller.start(wrapper);
                controller.start(wrapper);
                controller.removeListener(detached);
            }
        });
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        release.countDown();
        awaitCompletion();
        assertEquals(0, detachedCalls.get());
        assertEquals(1, installs.get());
        assertFalse(marker.exists());
    }

    @Test public void rejectedSubmissionPublishesFailureAndReleasesMarker() throws Exception {
        final RejectedExecutionException failure = new RejectedExecutionException("test closed executor");
        final AtomicReference<Throwable> received = new AtomicReference<>();
        controller = new MultiDexLoadController(new Executor() {
            @Override public void execute(Runnable command) { throw failure; }
        }, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) { fail("Rejected installer cannot run"); }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) {
                        if (state == MultiDexLoadController.State.FAILED) { received.set(error); }
                    }
                });
                controller.start(application);
            }
        });
        assertSame(failure, received.get());
        assertFalse(marker.exists());
    }

    @Test public void successfulRequestCanHandleNewMarkerInSameProcess() throws Exception {
        assertNewRequestAfterTerminal(false);
    }

    @Test public void failedRequestCanRetryWithNewMarkerInSameProcess() throws Exception {
        assertNewRequestAfterTerminal(true);
    }

    /** 两次真实异步安装共用控制器，第二次请求必须产生自己的终态并释放新标记。 */
    private void assertNewRequestAfterTerminal(final boolean failFirst) throws Exception {
        final CountDownLatch firstDone = new CountDownLatch(1);
        final CountDownLatch secondDone = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger results = new AtomicInteger();
        final AtomicReference<MultiDexLoadController.State> lastState = new AtomicReference<>();
        final AtomicReference<Throwable> lastFailure = new AtomicReference<>();
        controller = new MultiDexLoadController(worker, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) throws Exception {
                if (attempts.incrementAndGet() == 1 && failFirst) { throw new IOException("first attempt failed"); }
            }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable failure) {
                        if (state == MultiDexLoadController.State.SUCCEEDED || state == MultiDexLoadController.State.FAILED) {
                            lastState.set(state);
                            lastFailure.set(failure);
                            if (results.incrementAndGet() == 1) { firstDone.countDown(); }
                            else { secondDone.countDown(); }
                        }
                    }
                });
                controller.start(application);
            }
        });
        assertTrue(firstDone.await(10, TimeUnit.SECONDS));
        assertEquals(failFirst ? MultiDexLoadController.State.FAILED : MultiDexLoadController.State.SUCCEEDED, lastState.get());
        assertFalse(marker.exists());
        onMain(new Runnable() { @Override public void run() { controller.start(application, false); } });
        worker.submit(new Runnable() { @Override public void run() { } }).get(10, TimeUnit.SECONDS);
        assertEquals("Rebinding a restored page must reuse the previous terminal result", 1, attempts.get());
        assertEquals(1, results.get());
        assertTrue(marker.createNewFile());
        onMain(new Runnable() { @Override public void run() { controller.start(application); } });
        assertTrue("New request must complete instead of leaving its marker behind", secondDone.await(10, TimeUnit.SECONDS));
        assertEquals(2, attempts.get());
        assertEquals(2, results.get());
        assertEquals(MultiDexLoadController.State.SUCCEEDED, lastState.get());
        assertNull(lastFailure.get());
        assertFalse(marker.exists());
    }

    @Test public void testControlledInstallCanWaitBeyondThreeSeconds() throws Exception {
        createController(null);
        onMain(new Runnable() { @Override public void run() { controller.start(application); } });
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        SystemClock.sleep(3200);
        assertEquals("Fixture must not inject a timeout before the test releases it", 1, completed.getCount());
        release.countDown();
        awaitCompletion();
        assertFalse(marker.exists());
    }

    @Test public void newIntentStartsAnotherRequestOnStoppedSingleTaskPage() throws Exception {
        createController(null);
        scenario = ActivityScenario.launch(TestLoadMultiDexActivity.class);
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        scenario.moveToState(Lifecycle.State.CREATED);
        release.countDown();
        awaitCompletion();
        assertFalse(marker.exists());
        assertTrue(marker.createNewFile());
        scenario.onActivity(new ActivityScenario.ActivityAction<TestLoadMultiDexActivity>() {
            @Override public void perform(TestLoadMultiDexActivity activity) {
                activity.onNewIntent(new Intent(activity.getIntent()));
            }
        });
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (terminals.get() < 2 && SystemClock.elapsedRealtime() < deadline) { SystemClock.sleep(10); }
        assertEquals(2, installs.get());
        assertEquals(2, terminals.get());
        assertNull(receivedFailure.get());
        assertFalse(marker.exists());
    }

    @Test public void newRequestBeforeQueuedCompletionStillReleasesMarker() throws Exception {
        final CountDownLatch secondEntered = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicReference<MultiDexLoadController.State> last = new AtomicReference<>();
        controller = new MultiDexLoadController(worker, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) throws Exception {
                if (attempts.incrementAndGet() == 2) { secondEntered.countDown(); release.await(); }
            }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) { last.set(state); }
                });
                controller.start(application);
                try {
                    // 主线程仍在当前回调中；工作已清理首轮标记，但终态消息尚未被消费。
                    worker.submit(new Runnable() { @Override public void run() { } }).get(10, TimeUnit.SECONDS);
                    assertFalse(marker.exists());
                    assertTrue(marker.createNewFile());
                    controller.start(application);
                } catch (Exception error) { throw new AssertionError(error); }
            }
        });
        assertTrue(secondEntered.await(10, TimeUnit.SECONDS));
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(2, attempts.get());
        assertEquals(MultiDexLoadController.State.RUNNING, last.get());
        assertTrue(marker.exists());
        release.countDown();
        worker.submit(new Runnable() { @Override public void run() { } }).get(10, TimeUnit.SECONDS);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(MultiDexLoadController.State.SUCCEEDED, last.get());
        assertFalse(marker.exists());
    }

    @Test public void staleCompletionCannotReleaseNewRequestMarker() throws Exception {
        final AtomicInteger submissions = new AtomicInteger();
        final AtomicReference<Runnable> secondWork = new AtomicReference<>();
        final AtomicReference<MultiDexLoadController.State> last = new AtomicReference<>();
        controller = new MultiDexLoadController(new Executor() {
            @Override public void execute(Runnable command) {
                if (submissions.incrementAndGet() == 1) {
                    command.run(); // 首轮完成消息已入主线程队列，但提交方随后报告失败。
                    throw new RejectedExecutionException("failure after inline execution");
                }
                secondWork.set(command);
            }
        }, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) { }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.addListener(new MultiDexLoadController.Listener() {
                    @Override public void onStateChanged(MultiDexLoadController.State state, Throwable error) { last.set(state); }
                });
                controller.start(application);
                assertEquals(MultiDexLoadController.State.FAILED, last.get());
                try { assertTrue(marker.createNewFile()); } catch (IOException error) { throw new AssertionError(error); }
                controller.start(application);
            }
        });
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(MultiDexLoadController.State.RUNNING, last.get());
        assertTrue("Old queued success must not delete the second request marker", marker.exists());
        secondWork.get().run();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertEquals(MultiDexLoadController.State.SUCCEEDED, last.get());
        assertFalse(marker.exists());
    }

    @Test public void fatalWorkerReleasesMarkerBeforeMainThreadConsumesResult() throws Exception {
        final AssertionError fatal = new AssertionError("fatal install failure");
        final CountDownLatch workerFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> escaped = new AtomicReference<>();
        controller = new MultiDexLoadController(new Executor() {
            @Override public void execute(final Runnable command) {
                worker.execute(new Runnable() {
                    @Override public void run() {
                        try { command.run(); } catch (Throwable error) { escaped.set(error); }
                        finally { workerFinished.countDown(); }
                    }
                });
            }
        }, new MultiDexLoadController.Installer() {
            @Override public void install(Context context) { throw fatal; }
        });
        onMain(new Runnable() {
            @Override public void run() {
                controller.start(application);
                try { assertTrue(workerFinished.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
                assertSame(fatal, escaped.get());
                assertFalse("Fatal worker must release marker even while main callback is pending", marker.exists());
            }
        });
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    private void awaitCompletion() throws Exception {
        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertSame(expectedFailure, receivedFailure.get());
        assertSame(application, installContext.get());
        assertTrue(installOffMain.get());
        assertTrue(callbacksOnMain.get());
    }

    private void awaitDestroyed() {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (scenario.getState() != Lifecycle.State.DESTROYED && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10);
        }
        assertEquals(Lifecycle.State.DESTROYED, scenario.getState());
    }

    private void onMain(final Runnable action) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(new Runnable() {
            @Override public void run() {
                try { action.run(); } catch (Throwable error) { failure.set(error); }
            }
        });
        if (failure.get() != null) { throw new AssertionError(failure.get()); }
    }
}
