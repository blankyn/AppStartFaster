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

@RunWith(AndroidJUnit4.class)
public class StartupDispatcherTest {
    private Application application;
    private ExecutorService executor;
    private final List<CountDownLatch> gates = new ArrayList<>();

    @Before
    public void setUp() {
        application = (Application) InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getApplicationContext();
        executor = Executors.newFixedThreadPool(3);
    }

    @After
    public void tearDown() throws Exception {
        for (CountDownLatch gate : gates) {
            gate.countDown();
        }
        executor.shutdownNow();
        assertTrue("Workers must terminate", executor.awaitTermination(3, TimeUnit.SECONDS));
    }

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

    @Test
    public void interruptedDependencyWaitDoesNotExecuteAndPreservesInterrupt() throws Exception {
        CountDownLatch gate = gate();
        RootTask root = root(false, blocking(new CountDownLatch(1), gate));
        final AtomicBoolean interrupted = new AtomicBoolean();
        final AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicBoolean childRan = new AtomicBoolean();
        ChildTask child = child(false, flag(childRan));
        child.taskExecutor = new Executor() {
            @Override public void execute(final Runnable command) {
                Thread thread = new Thread(new Runnable() {
                    @Override public void run() {
                        command.run();
                        interrupted.set(Thread.currentThread().isInterrupted());
                    }
                }, "dependency-interrupt-test");
                worker.set(thread);
                thread.start();
            }
        };
        AppStartTaskDispatcher dispatcher = dispatcher(3000).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        Thread thread = worker.get();
        try {
            long deadline = SystemClock.elapsedRealtime() + 1000;
            while (thread.getState() != Thread.State.TIMED_WAITING && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(5);
            }
            assertEquals(Thread.State.TIMED_WAITING, thread.getState());
            thread.interrupt();
            thread.join(1000);
            assertFalse(thread.isAlive());
            assertTrue(interrupted.get());
            assertTrue(child.getFailure() instanceof InterruptedException);
            assertFalse(childRan.get());
        } finally {
            gate.countDown();
            thread.interrupt();
            thread.join(1000);
        }
        dispatcher.await();
        assertFalse(dispatcher.isWaitTimedOut());
    }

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

    @Test
    public void missingDependencyFailsBeforeExecution() throws Exception {
        assertInvalidGraph(dispatcher(1000).addAppStartTask(child(false, null)));
    }

    @Test
    public void duplicateTasksFailBeforeExecution() throws Exception {
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root(false, null)).addAppStartTask(root(false, null)));
    }

    @Test
    public void dependencyCycleFailsBeforeExecution() throws Exception {
        RootTask root = root(false, null);
        root.configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(ChildTask.class);
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root).addAppStartTask(child(false, null)));
    }

    @Test
    public void duplicateDependenciesFailBeforeExecution() throws Exception {
        ChildTask child = child(false, null);
        child.configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(RootTask.class, RootTask.class);
        assertInvalidGraph(dispatcher(1000).addAppStartTask(root(false, null)).addAppStartTask(child));
    }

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

    @Test
    public void checkedBackgroundFailureIsRecordedAndSkipsChild() throws Exception {
        assertCheckedFailure(false);
    }

    @Test
    public void checkedMainThreadFailureIsRecordedAndSkipsChild() throws Exception {
        assertCheckedFailure(true);
    }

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
            queued.runNext();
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
        queued.runNext();
        dispatcher.await();
        assertSame(failure, root.getFailure());
        assertFalse(root.isSuccessful());
        assertSame(failure, child.getFailure().getCause());
        assertFalse(childRan.get());
        assertFalse(dispatcher.isWaitTimedOut());
    }

    @Test
    public void equalTasksMustEachCompleteBeforeAwaitReturns() throws Exception {
        assertEqualTasksWaitIndependently(true);
    }

    @Test
    public void equalNonAwaitedTaskCannotReleaseAwaitedTask() throws Exception {
        assertEqualTasksWaitIndependently(false);
    }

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

    @Test
    public void checkedExecutorLookupFailureDoesNotAbortIndependentTasks() throws Exception {
        assertSubmissionFailure(true, new IOException("executor lookup failed"));
    }

    @Test
    public void checkedExecuteFailureDoesNotAbortIndependentTasks() throws Exception {
        assertSubmissionFailure(false, new IOException("executor rejected submission"));
    }

    @Test
    public void interruptedExecutorLookupPreservesInterruptAndFinishesTask() throws Exception {
        assertSubmissionFailure(true, new InterruptedException("executor lookup interrupted"));
    }

    @Test
    public void interruptedExecutePreservesInterruptAndFinishesTask() throws Exception {
        assertSubmissionFailure(false, new InterruptedException("submission interrupted"));
    }

    @Test
    public void fatalExecutorLookupIsRecordedAndRethrown() throws Exception {
        assertSubmissionFailure(true, new AssertionError("fatal executor lookup"));
    }

    @Test
    public void fatalExecuteIsRecordedAndRethrown() throws Exception {
        assertSubmissionFailure(false, new AssertionError("fatal submission"));
    }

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

    // Java equivalent of Kotlin throwing a checked exception from a no-throws override.
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }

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

    private CountDownLatch gate() {
        CountDownLatch gate = new CountDownLatch(1);
        gates.add(gate);
        return gate;
    }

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

    private Runnable flag(final AtomicBoolean flag) {
        return new Runnable() {
            @Override public void run() { flag.set(true); }
        };
    }

    private AppStartTaskDispatcher dispatcher(long timeoutMillis) {
        return AppStartTaskDispatcher.createInstance().setContext(application).setAllTaskWaitTimeOut(timeoutMillis);
    }

    private RootTask root(boolean main, Runnable action) {
        return new RootTask(application, main, executor, action);
    }

    private ChildTask child(boolean main, Runnable action) {
        return new ChildTask(application, main, executor, action);
    }

    private void start(final AppStartTaskDispatcher dispatcher) throws Exception {
        onMain(new Runnable() {
            @Override public void run() { dispatcher.start(); }
        });
    }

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

    private static class QueuedExecutor implements Executor {
        private final List<Runnable> commands = new ArrayList<>();
        @Override public void execute(Runnable command) { commands.add(command); }
        void runNext() { commands.remove(0).run(); }
    }

    private abstract static class EqualTask extends TestTask {
        EqualTask(Application app, Executor executor) { super(app, false, executor, null); }
        @Override public boolean equals(Object other) { return other instanceof EqualTask; }
        @Override public int hashCode() { return 7; }
    }

    private static class EqualFirstTask extends EqualTask {
        private final boolean wait;
        EqualFirstTask(Application app, Executor executor, boolean wait) {
            super(app, executor);
            this.wait = wait;
        }
        @Override public boolean needWait() { return wait; }
    }

    private static class EqualSecondTask extends EqualTask {
        EqualSecondTask(Application app, Executor executor) { super(app, executor); }
    }

    private static class MutableHashTask extends TestTask {
        private int hash = 1;
        MutableHashTask(Application app, Executor executor) { super(app, false, executor, null); }
        @Override public void run() { hash = 2; }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) { return this == other; }
    }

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

    private static class RootTask extends TestTask {
        RootTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
        }
    }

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

    private static class ChildTask extends TestTask {
        ChildTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
            configuredDependencies = Arrays.<Class<? extends AppStartTask>>asList(RootTask.class);
        }
    }

    private static class IndependentTask extends TestTask {
        IndependentTask(Application app, boolean main, Executor executor, Runnable action) {
            super(app, main, executor, action);
        }
    }
}
