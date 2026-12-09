package me.blankm.launcher;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;
import me.blankm.launcher.task.AppStartTask;

import static org.junit.Assert.*;

/**
 * 启动调度器的设备回归测试：覆盖依赖、线程优先级、预算、异常与一次性启动约束。
 * 测试通过主线程桥接调用 start，使用门闩或可控执行器建立确定的先后关系，
 * 避免把线程偶然运行顺序当作调度正确性；每个用例使用独立调度器与任务实例。
 */
@RunWith(AndroidJUnit4.class)
public class StartupDispatcherTest {
    private Application application;
    private ExecutorService executor;
    private final List<CountDownLatch> gates = new ArrayList<>();

    /**
     * 每个用例新建后台线程池，避免不同测试之间共享任务执行状态。
     */
    @Before
    public void setUp() {
        application = (Application) InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getApplicationContext();
        executor = Executors.newFixedThreadPool(3);
    }

    /**
     * 释放全部阻塞门闩并关闭自建线程池，避免失败用例遗留工作线程干扰后续测试。
     */
    @After
    public void tearDown() throws Exception {
        for (CountDownLatch gate : gates) {
            gate.countDown();
        }
        executor.shutdownNow();
        assertTrue("Workers must terminate", executor.awaitTermination(3, TimeUnit.SECONDS));
    }

    /**
     * 子类字段依赖在构造后才读取一次；前置未放行前，后继不得运行。
     */
    @Test
    public void fieldDependenciesAreReadAfterConstructionAndRespected() throws Exception {
        final CountDownLatch gate = gate();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch childRan = new CountDownLatch(1);
        RootTask root = root(false, blocking(entered, gate));
        ChildTask child = child(false, new Runnable() {
            @Override public void run() { childRan.countDown(); }
        });
        final AppStartTaskDispatcher dispatcher = dispatcher(2000)
                .addAppStartTask(child).addAppStartTask(root);
        start(dispatcher);
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        assertFalse("Child cannot run while prerequisite is blocked", childRan.await(100, TimeUnit.MILLISECONDS));
        assertEquals(1, child.dependencyReads);
        gate.countDown();
        dispatcher.await();
        assertTrue(root.isSuccessful());
        assertTrue(child.isSuccessful());
        assertEquals(0, childRan.getCount());
    }

    /**
     * 检查主线程任务执行中及执行后的系统优先级均等于调用前。
     */
    @Test
    public void mainThreadPriorityIsUnchangedInsideAndAfterTask() throws Exception {
        final int[] priorities = new int[3];
        RootTask task = root(true, new Runnable() {
            @Override public void run() {
                priorities[1] = Process.getThreadPriority(Process.myTid());
            }
        });
        final AppStartTaskDispatcher dispatcher = dispatcher(1000).addAppStartTask(task);
        onMain(new Runnable() {
            @Override public void run() {
                priorities[0] = Process.getThreadPriority(Process.myTid());
                dispatcher.start();
                priorities[2] = Process.getThreadPriority(Process.myTid());
            }
        });
        assertTrue(task.isSuccessful());
        assertEquals(priorities[0], priorities[1]);
        assertEquals(priorities[0], priorities[2]);
    }

    /**
     * 在同一工作线程读取执行前、中、后的优先级，确认设置生效且没有污染线程池。
     */
    @Test
    public void backgroundPriorityIsAppliedAndRestoredOnReusedWorker() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            Callable<Integer> readPriority = new Callable<Integer>() {
                @Override public Integer call() {
                    return Process.getThreadPriority(Process.myTid());
                }
            };
            int original = single.submit(readPriority).get(1, TimeUnit.SECONDS);
            final AtomicInteger during = new AtomicInteger();
            RootTask task = root(false, new Runnable() {
                @Override public void run() {
                    during.set(Process.getThreadPriority(Process.myTid()));
                }
            });
            task.taskExecutor = single;
            AppStartTaskDispatcher dispatcher = dispatcher(2000).addAppStartTask(task);
            start(dispatcher);
            dispatcher.await();
            assertTrue(task.isSuccessful());
            assertEquals(Process.THREAD_PRIORITY_BACKGROUND, during.get());
            assertEquals(original, single.submit(readPriority).get(1, TimeUnit.SECONDS).intValue());
        } finally {
            single.shutdownNow();
        }
    }

    /**
     * 让后台前置持续阻塞，验证 start 的主线程依赖等待也会超时并跳过后继。
     */
    @Test
    public void mainDependencyWaitUsesTimeoutAndSkipsChild() throws Exception {
        CountDownLatch gate = gate();
        RootTask root = root(false, blocking(new CountDownLatch(1), gate));
        final AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(true, flag(childRan));
        AppStartTaskDispatcher dispatcher = dispatcher(150).addAppStartTask(root).addAppStartTask(child);
        long started = SystemClock.elapsedRealtime();
        start(dispatcher);
        assertTrue("start must return within its dependency budget", SystemClock.elapsedRealtime() - started < 1500);
        assertFalse(childRan.get());
        assertTrue(child.getFailure() instanceof TimeoutException);
        dispatcher.await();
        assertTrue(dispatcher.isWaitTimedOut());
        gate.countDown();
    }

    /**
     * 普通任务异常应保留原因、跳过后继，并允许独立任务完成且释放等待计数。
     */
    @Test
    public void runtimeFailureSkipsDependentsAndCompletesAwait() throws Exception {
        RootTask root = root(false, new Runnable() {
            @Override public void run() { throw new IllegalArgumentException("initialization failed"); }
        });
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(true, flag(childRan));
        AtomicBoolean independentRan = new AtomicBoolean();
        IndependentTask independent = new IndependentTask(application, false, executor, flag(independentRan));
        AppStartTaskDispatcher dispatcher = dispatcher(2000).addAppStartTask(root)
                .addAppStartTask(child).addAppStartTask(independent);
        start(dispatcher);
        dispatcher.await();
        assertFalse(dispatcher.isWaitTimedOut());
        assertTrue(root.getFailure() instanceof IllegalArgumentException);
        assertSame(root.getFailure(), child.getFailure().getCause());
        assertFalse(childRan.get());
        assertTrue(independentRan.get());
    }

    /**
     * 模拟标准拒绝异常，验证未运行任务也会进入失败终态并通知后继。
     */
    @Test
    public void rejectedExecutionFailsTaskAndSkipsChild() throws Exception {
        RootTask root = root(false, new Runnable() {
            @Override public void run() { fail("Rejected task cannot execute"); }
        });
        root.taskExecutor = new Executor() {
            @Override public void execute(Runnable command) {
                throw new RejectedExecutionException("test rejection");
            }
        };
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(true, flag(childRan));
        AppStartTaskDispatcher dispatcher = dispatcher(1000).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        dispatcher.await();
        assertTrue(root.getFailure() instanceof RejectedExecutionException);
        assertTrue(child.isFinished());
        assertFalse(childRan.get());
        assertFalse(dispatcher.isWaitTimedOut());
    }

    /**
     * 中断正在等待依赖的工作线程，确认任务不执行且取消信号得到保留。
     */
    @Test
    public void interruptedMainDependencyWaitDoesNotExecuteAndPreservesInterrupt() throws Exception {
        final CountDownLatch gate = gate();
        final CountDownLatch rootEntered = new CountDownLatch(1);
        RootTask root = root(false, blocking(rootEntered, gate));
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(true, flag(childRan));
        final AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(root).addAppStartTask(child);
        final AtomicBoolean preserved = new AtomicBoolean();
        final Object interruptLock = new Object();
        final AtomicBoolean active = new AtomicBoolean();
        Thread interrupter = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (!rootEntered.await(2, TimeUnit.SECONDS)) { return; }
                    Thread main = android.os.Looper.getMainLooper().getThread();
                    long deadline = SystemClock.elapsedRealtime() + 2000;
                    while (main.getState() != Thread.State.TIMED_WAITING && SystemClock.elapsedRealtime() < deadline) {
                        SystemClock.sleep(5);
                    }
                    synchronized (interruptLock) {
                        // start 已返回时不再中断 UI 线程，避免测试取消信号泄漏到后续用例。
                        if (active.get() && main.getState() == Thread.State.TIMED_WAITING) { main.interrupt(); }
                    }
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }, "main-dependency-interrupt-test");
        interrupter.start();
        try {
            onMain(new Runnable() {
                @Override public void run() {
                    synchronized (interruptLock) { active.set(true); }
                    try { dispatcher.start(); }
                    finally {
                        synchronized (interruptLock) {
                            active.set(false);
                            preserved.set(Thread.currentThread().isInterrupted());
                            Thread.interrupted();
                        }
                    }
                }
            });
            assertTrue(preserved.get());
            assertTrue(child.getFailure() instanceof InterruptedException);
            assertFalse(childRan.get());
        } finally {
            gate.countDown();
            interrupter.interrupt();
            interrupter.join(1000);
        }
        dispatcher.await();
        assertFalse(dispatcher.isWaitTimedOut());
    }

    /**
     * 拒绝重复 start 和启动后注册，已完成任务不能因重复启动再次运行。
     */
    @Test
    public void restartAndLateRegistrationAreRejectedWithoutRerunningTasks() throws Exception {
        final AtomicInteger runs = new AtomicInteger();
        RootTask task = root(true, new Runnable() {
            @Override public void run() { runs.incrementAndGet(); }
        });
        final AppStartTaskDispatcher dispatcher = dispatcher(1000).addAppStartTask(task);
        start(dispatcher);
        onMain(new Runnable() {
            @Override public void run() {
                try {
                    dispatcher.start();
                    fail("Second start must fail");
                } catch (IllegalStateException expected) { }
            }
        });
        try {
            dispatcher.addAppStartTask(root(true, null));
            fail("Late registration must fail");
        } catch (IllegalStateException expected) { }
        assertEquals(1, runs.get());
    }

    /**
     * 通过不可直接查询包名的包装 Context，验证进程查询使用 Application Context。
     */
    @Test
    public void usesApplicationContextInsteadOfSuppliedWrapper() {
        final AtomicBoolean converted = new AtomicBoolean();
        Context wrapper = new ContextWrapper(application) {
            @Override public Context getApplicationContext() {
                converted.set(true);
                return application;
            }
            @Override public String getPackageName() {
                throw new AssertionError("Activity-like context must not be retained or queried");
            }
        };
        AppStartTaskDispatcher.createInstance().setContext(wrapper);
        assertTrue(converted.get());
    }

    /**
     * 缺失前置必须在图校验阶段拒绝，而不是运行期间出现空指针或无限等待。
     */
    @Test
    public void missingDependencyFailsBeforeExecution() throws Exception {
        assertInvalidGraph(dispatcher(1000).addAppStartTask(child(false, null)));
    }

    /**
     * 同一具体任务类型的两个实例不能同时作为图节点注册。
     */
    @Test
    public void duplicateTasksFailBeforeExecution() throws Exception {
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root(false, null)).addAppStartTask(root(false, null)));
    }

    /**
     * 构造双向依赖环，验证拓扑排序在分发前拒绝该图。
     */
    @Test
    public void dependencyCycleFailsBeforeExecution() throws Exception {
        RootTask root = root(false, null);
        root.configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(ChildTask.class);
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root).addAppStartTask(child(false, null)));
    }

    /**
     * 重复前置类型应明确拒绝，不能让排序边数与运行期通知产生歧义。
     */
    @Test
    public void duplicateDependenciesFailBeforeExecution() throws Exception {
        ChildTask child = child(false, null);
        child.configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(RootTask.class, RootTask.class);
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root(false, null)).addAppStartTask(child));
    }

    /**
     * 即使 run 抛出异常，复用的工作线程也应恢复原有系统优先级。
     */
    @Test
    public void backgroundPriorityIsRestoredWhenTaskFails() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            Callable<Integer> readPriority = new Callable<Integer>() {
                @Override public Integer call() {
                    return Process.getThreadPriority(Process.myTid());
                }
            };
            int original = single.submit(readPriority).get(1, TimeUnit.SECONDS);
            RootTask task = root(false, new Runnable() {
                @Override public void run() { throw new IllegalStateException("failure"); }
            });
            task.taskExecutor = single;
            AppStartTaskDispatcher dispatcher = dispatcher(2000).addAppStartTask(task);
            start(dispatcher);
            dispatcher.await();
            assertTrue(task.getFailure() instanceof IllegalStateException);
            assertEquals(original, single.submit(readPriority).get(1, TimeUnit.SECONDS).intValue());
        } finally {
            single.shutdownNow();
        }
    }

    /**
     * 后台任务尝试修改冻结配置应快速失败，不能被 start 持锁阻塞到依赖超时。
     */
    @Test
    public void configurationMutationFromTaskIsRejectedWithoutBlocking() throws Exception {
        final AppStartTaskDispatcher dispatcher = dispatcher(2000);
        RootTask root = root(false, new Runnable() {
            @Override public void run() {
                try {
                    dispatcher.setAllTaskWaitTimeOut(5000);
                    fail("Configuration must be frozen");
                } catch (IllegalStateException expected) { }
            }
        });
        ChildTask child = child(true, null);
        dispatcher.addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        assertTrue(root.isSuccessful());
        assertTrue(child.isSuccessful());
    }

    /**
     * 全局 await 被取消时保留中断标记，后续正常等待仍能观察任务完成。
     */
    @Test
    public void interruptedAwaitPreservesInterrupt() throws Exception {
        CountDownLatch gate = gate();
        RootTask root = root(false, blocking(new CountDownLatch(1), gate));
        final AppStartTaskDispatcher dispatcher = dispatcher(2000).addAppStartTask(root);
        start(dispatcher);
        final AtomicBoolean preserved = new AtomicBoolean();
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                Thread.currentThread().interrupt();
                dispatcher.await();
                preserved.set(Thread.currentThread().isInterrupted());
            }
        });
        waiter.start();
        waiter.join(1000);
        assertFalse(waiter.isAlive());
        assertTrue(preserved.get());
        gate.countDown();
        dispatcher.await();
        assertTrue(root.isSuccessful());
    }

    /**
     * 独立调度器也不能复用已运行实例，避免复用归零的依赖锁。
     */
    @Test
    public void taskInstanceCannotBeReusedByAnotherDispatcher() throws Exception {
        RootTask root = root(true, null);
        start(dispatcher(1000).addAppStartTask(root));
        final AppStartTaskDispatcher second = dispatcher(1000).addAppStartTask(root);
        onMain(new Runnable() {
            @Override public void run() {
                try {
                    second.start();
                    fail("Task instance reuse must fail");
                } catch (IllegalStateException expected) { }
            }
        });
        assertTrue(root.isSuccessful());
    }

    /**
     * 模拟 JVM 调用方抛出受检异常，后台任务不能被 finally 误标为成功。
     */
    @Test
    public void checkedBackgroundFailureIsRecordedAndSkipsChild() throws Exception {
        assertCheckedFailure(false);
    }

    /**
     * 验证主线程任务同样记录受检异常，并阻止依赖其初始化结果的任务运行。
     */
    @Test
    public void checkedMainThreadFailureIsRecordedAndSkipsChild() throws Exception {
        assertCheckedFailure(true);
    }

    /**
     * 分别验证主线程和可控后台路径，检查原始受检异常身份与后继失败原因。
     */
    private void assertCheckedFailure(boolean main) throws Exception {
        final IOException failure = new IOException("checked initialization failure");
        RootTask root = root(main, new Runnable() {
            @Override public void run() {
                StartupDispatcherTest.<RuntimeException>throwUnchecked(failure);
            }
        });
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(main, flag(childRan));
        QueuedExecutor queued = new QueuedExecutor();
        root.taskExecutor = queued;
        child.taskExecutor = queued;
        AppStartTaskDispatcher dispatcher = dispatcher(1000).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        if (!main) {
            // The instrumentation thread is off the UI thread and JUnit captures leaked exceptions.
            queued.runNext();
            assertTrue("Failed child must never be submitted", queued.commands.isEmpty());
        }
        dispatcher.await();
        assertTrue(root.isFinished());
        assertFalse(root.isSuccessful());
        assertSame(failure, root.getFailure());
        assertTrue(child.isFinished());
        assertSame(failure, child.getFailure().getCause());
        assertFalse(childRan.get());
        assertFalse(dispatcher.isWaitTimedOut());
    }

    /**
     * 严重 Error 必须保留对象身份并继续抛出，同时发布失败而不是放行后继。
     */
    @Test
    public void fatalErrorIsRecordedAndRethrownWithoutReleasingChildToRun() throws Exception {
        final AssertionError failure = new AssertionError("fatal initialization failure");
        RootTask root = root(false, new Runnable() {
            @Override public void run() { throw failure; }
        });
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(false, flag(childRan));
        QueuedExecutor queued = new QueuedExecutor();
        root.taskExecutor = queued;
        child.taskExecutor = queued;
        AppStartTaskDispatcher dispatcher = dispatcher(1000).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        try {
            queued.runNext();
            fail("Fatal Error must be rethrown");
        } catch (AssertionError expected) {
            assertSame(failure, expected);
        }
        assertTrue("Failed child must never be submitted", queued.commands.isEmpty());
        dispatcher.await();
        assertSame(failure, root.getFailure());
        assertFalse(root.isSuccessful());
        assertSame(failure, child.getFailure().getCause());
        assertFalse(childRan.get());
        assertFalse(dispatcher.isWaitTimedOut());
    }

    /**
     * 即使不同类型的任务被 equals 判为相等，也必须分别计入全局等待。
     */
    @Test
    public void equalTasksMustEachCompleteBeforeAwaitReturns() throws Exception {
        assertEqualTasksWaitIndependently(true);
    }

    /**
     * 不要求等待的任务不能因 equals 相等而扣减另一个任务的等待计数。
     */
    @Test
    public void equalNonAwaitedTaskCannotReleaseAwaitedTask() throws Exception {
        assertEqualTasksWaitIndependently(false);
    }

    /**
     * 仅放行第一个任务后启动等待线程，再放行第二个任务；通过返回门闩判断是否提前结束。
     */
    private void assertEqualTasksWaitIndependently(boolean firstNeedsWait) throws Exception {
        QueuedExecutor queued = new QueuedExecutor();
        EqualFirstTask first = new EqualFirstTask(application, queued, firstNeedsWait);
        EqualSecondTask second = new EqualSecondTask(application, queued);
        assertEquals(first, second);
        final AppStartTaskDispatcher dispatcher = dispatcher(3000).addAppStartTask(first).addAppStartTask(second);
        start(dispatcher);
        queued.runNext();
        assertTrue(first.isSuccessful());
        assertFalse(second.isFinished());
        final CountDownLatch entering = new CountDownLatch(1);
        final CountDownLatch returned = new CountDownLatch(1);
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                entering.countDown();
                dispatcher.await();
                returned.countDown();
            }
        }, "equal-task-await-test");
        waiter.start();
        try {
            assertTrue(entering.await(1, TimeUnit.SECONDS));
            assertFalse("await must not return before second task completes", returned.await(100, TimeUnit.MILLISECONDS));
            queued.runNext();
            assertTrue(returned.await(1, TimeUnit.SECONDS));
            assertTrue(second.isSuccessful());
            assertFalse(dispatcher.isWaitTimedOut());
        } finally {
            if (!second.isFinished()) { queued.runNext(); }
            waiter.interrupt();
            waiter.join(1000);
            assertFalse(waiter.isAlive());
        }
    }

    /**
     * 任务运行中改变 hashCode 后仍应正确释放等待，避免已完成却一直等到超时。
     */
    @Test
    public void changedTaskHashDoesNotPreventAwaitCompletion() throws Exception {
        QueuedExecutor queued = new QueuedExecutor();
        MutableHashTask task = new MutableHashTask(application, queued);
        AppStartTaskDispatcher dispatcher = dispatcher(200).addAppStartTask(task);
        start(dispatcher);
        int previousHash = task.hashCode();
        queued.runNext();
        assertNotEquals(previousHash, task.hashCode());
        dispatcher.await();
        assertTrue(task.isSuccessful());
        assertFalse(dispatcher.isWaitTimedOut());
    }

    /**
     * 获取执行器时的受检异常应记录失败，并继续提交独立任务。
     */
    @Test
    public void checkedExecutorLookupFailureDoesNotAbortIndependentTasks() throws Exception {
        assertSubmissionFailure(true, new IOException("executor lookup failed"));
    }

    /**
     * execute 抛出受检异常与标准拒绝同样收尾，不能逃逸并中断普通分发。
     */
    @Test
    public void checkedExecuteFailureDoesNotAbortIndependentTasks() throws Exception {
        assertSubmissionFailure(false, new IOException("executor rejected submission"));
    }

    /**
     * 获取执行器被中断时发布失败，并保留主线程提交者的中断标记。
     */
    @Test
    public void interruptedExecutorLookupPreservesInterruptAndFinishesTask() throws Exception {
        assertSubmissionFailure(true, new InterruptedException("executor lookup interrupted"));
    }

    /**
     * 提交被中断时通知后继、释放当前计数，独立后台任务仍可完成。
     */
    @Test
    public void interruptedExecutePreservesInterruptAndFinishesTask() throws Exception {
        assertSubmissionFailure(false, new InterruptedException("submission interrupted"));
    }

    /**
     * 获取执行器出现严重 Error，先发布当前任务失败，再原样抛出并停止分发。
     */
    @Test
    public void fatalExecutorLookupIsRecordedAndRethrown() throws Exception {
        assertSubmissionFailure(true, new AssertionError("fatal executor lookup"));
    }

    /**
     * execute 出现严重 Error，验证原始错误身份及后继收到的失败原因。
     */
    @Test
    public void fatalExecuteIsRecordedAndRethrown() throws Exception {
        assertSubmissionFailure(false, new AssertionError("fatal submission"));
    }

    /**
     * 组合提交失败的位置与异常类型，分别校验可恢复分发、取消标记和致命错误传播。
     */
    private void assertSubmissionFailure(boolean failLookup, final Throwable failure) throws Exception {
        AtomicBoolean rootRan = new AtomicBoolean();
        final RootTask root = failLookup
                ? new ExecutorLookupFailureTask(application, executor, flag(rootRan), failure)
                : root(false, flag(rootRan));
        if (!failLookup) {
            root.taskExecutor = new Executor() {
                @Override public void execute(Runnable command) {
                    StartupDispatcherTest.<RuntimeException>throwUnchecked(failure);
                }
            };
        }
        AtomicBoolean childRan = new AtomicBoolean();
        final ChildTask child = child(false, flag(childRan));
        child.configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(root.getClass());
        AtomicBoolean independentRan = new AtomicBoolean();
        IndependentTask independent = new IndependentTask(application, false, executor, flag(independentRan));
        final AppStartTaskDispatcher dispatcher = dispatcher(2000).addAppStartTask(root)
                .addAppStartTask(child).addAppStartTask(independent);
        final AtomicReference<Throwable> escaped = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean();
        onMain(new Runnable() {
            @Override public void run() {
                try {
                    dispatcher.start();
                } catch (Throwable error) {
                    escaped.set(error);
                } finally {
                    interrupted.set(Thread.currentThread().isInterrupted());
                    // Keep the UI thread clean after checking the cancellation signal.
                    Thread.interrupted();
                }
            }
        });
        assertTrue(root.isFinished());
        assertFalse(root.isSuccessful());
        assertSame(failure, root.getFailure());
        assertFalse(rootRan.get());
        if (failure instanceof Error) {
            assertSame(failure, escaped.get());
            assertFalse(childRan.get());
            assertFalse(independentRan.get());
            // Fatal submission aborts dispatch, but the dependency failure is already published.
            try {
                child.awaitDependencies(0);
                fail("Failed prerequisite must not allow child execution");
            } catch (IllegalStateException expected) {
                assertSame(failure, expected.getCause());
            }
        } else {
            assertNull("Nonfatal submission failure must not escape start", escaped.get());
            dispatcher.await();
            assertEquals(failure instanceof InterruptedException, interrupted.get());
            assertTrue(child.isFinished());
            assertSame(failure, child.getFailure().getCause());
            assertFalse(childRan.get());
            assertTrue(independent.isSuccessful());
            assertTrue(independentRan.get());
            assertFalse(dispatcher.isWaitTimedOut());
        }
    }

    // 用 Java 泛型重抛模拟 Kotlin 从未声明 throws 的覆盖方法中抛出受检异常。
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }

    /**
     * 在主线程断言非法依赖图被 start 拒绝，避免把调用线程错误误认为图校验成功。
     */
    private void assertInvalidGraph(final AppStartTaskDispatcher dispatcher) throws Exception {
        onMain(new Runnable() {
            @Override public void run() {
                try {
                    dispatcher.start();
                    fail("Invalid graph must fail");
                } catch (IllegalArgumentException expected) { }
            }
        });
    }

    /**
     * 登记测试阻塞门闩，确保断言失败时 tearDown 仍能释放等待者。
     */
    private CountDownLatch gate() {
        CountDownLatch gate = new CountDownLatch(1);
        gates.add(gate);
        return gate;
    }

    /**
     * 构造有上限的阻塞任务：先报告已经进入，再等待测试主动放行。
     */
    private Runnable blocking(final CountDownLatch entered, final CountDownLatch gate) {
        return new Runnable() {
            @Override public void run() {
                entered.countDown();
                try {
                    if (!gate.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Test gate was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    /**
     * 创建跨线程可见的执行标记，仅在任务实际进入 run 后置为 true。
     */
    private Runnable flag(final AtomicBoolean flag) {
        return new Runnable() {
            @Override public void run() { flag.set(true); }
        };
    }

    /**
     * 创建与单例隔离的调度器；使用真实设备 Application 判断主进程。
     */
    private AppStartTaskDispatcher dispatcher(long timeoutMillis) {
        return AppStartTaskDispatcher.createInstance().setContext(application).setAllTaskWaitTimeOut(timeoutMillis);
    }

    /**
     * 创建无前置依赖的根任务，执行体与线程策略由用例传入。
     */
    private RootTask root(boolean main, Runnable action) {
        return new RootTask(application, main, executor, action);
    }

    /**
     * 创建默认依赖 RootTask 的后继任务，用例可改写依赖以构造特殊图。
     */
    private ChildTask child(boolean main, Runnable action) {
        return new ChildTask(application, main, executor, action);
    }

    /**
     * 把启动操作切到 UI 线程，符合调度器入口约束。
     */
    private void start(final AppStartTaskDispatcher dispatcher) throws Exception {
        onMain(new Runnable() {
            @Override public void run() { dispatcher.start(); }
        });
    }

    /**
     * 将 UI 线程中的断言和异常带回测试线程，避免测试异常直接终止被测进程。
     */
    private void onMain(final Runnable action) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(new Runnable() {
            @Override public void run() {
                try {
                    action.run();
                } catch (Throwable e) {
                    failure.set(e);
                }
            }
        });
        Throwable error = failure.get();
        if (error instanceof Exception) { throw (Exception) error; }
        if (error != null) { throw new AssertionError(error); }
    }

    /**
     * 可控执行器：execute 只排队，由测试线程逐项推进，避免依赖真实线程调度速度。
     */
    private static class QueuedExecutor implements Executor {
        private final List<Runnable> commands = new ArrayList<>();
        @Override public void execute(Runnable command) { commands.add(command); }
        void runNext() { commands.remove(0).run(); }
    }

    /**
     * 故意让不同任务实例在 equals/hashCode 上相同，用于验证图身份由 Class 决定。
     */
    private abstract static class EqualTask extends TestTask {
        EqualTask(Application app, Executor executor) { super(app, false, executor, null); }
        @Override public boolean equals(Object other) { return other instanceof EqualTask; }
        @Override public int hashCode() { return 7; }
    }

    /**
     * 可切换 needWait 的第一个相等任务，覆盖等待和非等待两种成员关系。
     */
    private static class EqualFirstTask extends EqualTask {
        private final boolean wait;
        EqualFirstTask(Application app, Executor executor, boolean wait) {
            super(app, executor);
            this.wait = wait;
        }
        @Override public boolean needWait() { return wait; }
    }

    /**
     * 始终需要等待的第二个相等任务，不能被第一个任务的完成通知提前释放。
     */
    private static class EqualSecondTask extends EqualTask {
        EqualSecondTask(Application app, Executor executor) { super(app, executor); }
    }

    /**
     * 执行前后返回不同 hashCode，验证调度结果不依赖任务对象的可变哈希。
     */
    private static class MutableHashTask extends TestTask {
        private int hash = 1;
        MutableHashTask(Application app, Executor executor) { super(app, false, executor, null); }
        @Override public void run() { hash = 2; }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) { return this == other; }
    }

    /**
     * 共享可配置任务壳；依赖存放在子类实例字段，以覆盖构造阶段错误读取的问题。
     */
    private abstract static class TestTask extends AppStartTask {
        private final boolean main;
        private final Runnable action;
        Executor taskExecutor;
        List<Class<? extends AppStartTask>> configuredDependencies;
        int dependencyReads;

        TestTask(Application application, boolean main, Executor executor, Runnable action) {
            super(application);
            this.main = main;
            this.taskExecutor = executor;
            this.action = action;
        }

        @Override public void run() { if (action != null) { action.run(); } }
        @Override public boolean isRunOnMainThread() { return main; }
        @Override public boolean needWait() { return true; }
        @Override public Executor runOnExecutor() { return taskExecutor; }
        @Override public List<Class<? extends AppStartTask>> getDependsTaskList() {
            assertNotNull("Application must be assigned before dependency lookup", application);
            dependencyReads++;
            return configuredDependencies;
        }
    }

    /**
     * 无默认前置的根节点，供正常执行和各类失败注入使用。
     */
    private static class RootTask extends TestTask {
        RootTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
        }
    }

    /**
     * 在获取执行器时注入任意 Throwable，模拟 Kotlin 实现不声明 throws 的异常路径。
     */
    private static class ExecutorLookupFailureTask extends RootTask {
        private final Throwable failure;
        ExecutorLookupFailureTask(Application app, Executor executor, Runnable action, Throwable failure) {
            super(app, false, executor, action);
            this.failure = failure;
        }
        @Override public Executor runOnExecutor() {
            StartupDispatcherTest.<RuntimeException>throwUnchecked(failure);
            return null; // Unreachable; the generic helper preserves the no-throws API signature.
        }
    }

    /**
     * 默认依赖根节点，用来断言前置未完成或失败时不得执行业务动作。
     */
    private static class ChildTask extends TestTask {
        ChildTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
            configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(RootTask.class);
        }
    }

    /**
     * 无依赖的独立节点，验证一个分支失败不会阻断其余普通任务。
     */
    private static class IndependentTask extends TestTask {
        IndependentTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
        }
    }
}
