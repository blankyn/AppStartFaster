package me.blankm.launcher;

import android.app.Application;
import android.os.Looper;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;
import me.blankm.launcher.model.TaskExecutionStats;
import me.blankm.launcher.task.AppStartTask;

import static org.junit.Assert.*;

/** 就绪事件调度的设备回归，门闩建立先后关系，使用小线程池暴露不必要的提交。 */
@RunWith(AndroidJUnit4.class)
public class ReadySchedulingTest {
    @Rule public final Timeout testTimeout = Timeout.seconds(30);
    private Application application;
    private ExecutorService workers;
    private final List<CountDownLatch> gates = new ArrayList<>();
    private final List<ExecutorService> pools = new ArrayList<>();

    @Before public void setUp() {
        application = (Application) InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        workers = Executors.newFixedThreadPool(3);
        pools.add(workers);
    }

    @After public void tearDown() throws Exception {
        for (CountDownLatch gate : gates) { gate.countDown(); }
        for (ExecutorService pool : pools) { pool.shutdownNow(); }
        for (ExecutorService pool : pools) { assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    @Test public void blockedChildDoesNotEnterSmallPoolQueue() throws Exception {
        ThreadPoolExecutor small = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(2), new ThreadPoolExecutor.AbortPolicy());
        pools.add(small);
        CountDownLatch release = gate();
        CountDownLatch entered = new CountDownLatch(1);
        A parent = new A(); parent.executor = small; parent.action = block(entered, release);
        B child = new B(A.class); child.executor = small;
        C independent = new C(); independent.executor = small;
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(parent)
                .addAppStartTask(child).addAppStartTask(independent);
        start(dispatcher);
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertEquals(0, child.lookups.get());
        assertEquals("Only the independent root should be queued", 1, small.getQueue().size());
        release.countDown();
        dispatcher.await();
        assertTrue(parent.isSuccessful()); assertTrue(child.isSuccessful()); assertTrue(independent.isSuccessful());
        assertEquals(1, child.lookups.get());
    }

    @Test public void diamondWaitsForBothParentsAndRunsEachSuccessorOnce() throws Exception {
        CountDownLatch firstRelease = gate(); CountDownLatch secondRelease = gate();
        CountDownLatch entered = new CountDownLatch(2);
        A first = new A(); first.action = block(entered, firstRelease);
        B second = new B(); second.action = block(entered, secondRelease);
        C join = new C(A.class, B.class);
        D leaf = new D(C.class);
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(leaf).addAppStartTask(join)
                .addAppStartTask(second).addAppStartTask(first);
        start(dispatcher);
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        firstRelease.countDown(); awaitFinished(first);
        assertEquals(0, join.lookups.get()); assertEquals(0, leaf.lookups.get());
        secondRelease.countDown(); dispatcher.await();
        assertTrue(join.isSuccessful()); assertTrue(leaf.isSuccessful());
        assertEquals(1, join.runs.get()); assertEquals(1, leaf.runs.get());
        assertEquals(1, join.lookups.get()); assertEquals(1, leaf.lookups.get());
    }

    @Test public void simultaneousParentsCannotSubmitChildTwice() throws Exception {
        CountDownLatch release = gate(); CountDownLatch entered = new CountDownLatch(2);
        A first = new A(); first.action = block(entered, release);
        B second = new B(); second.action = block(entered, release);
        C child = new C(A.class, B.class);
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(first)
                .addAppStartTask(second).addAppStartTask(child);
        start(dispatcher);
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        release.countDown(); dispatcher.await();
        assertTrue(child.isSuccessful()); assertEquals(1, child.lookups.get()); assertEquals(1, child.runs.get());
    }

    @Test public void alternatingMainAndBackgroundDependenciesKeepSynchronousStart() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor(); pools.add(single);
        final List<String> order = java.util.Collections.synchronizedList(new ArrayList<String>());
        A first = new A(); first.main = true; first.action = record(order, "main-1", true);
        B second = new B(A.class); second.executor = single; second.action = record(order, "worker-1", false);
        C third = new C(B.class); third.main = true; third.action = record(order, "main-2", true);
        D last = new D(C.class); last.executor = single; last.action = record(order, "worker-2", false);
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(last)
                .addAppStartTask(third).addAppStartTask(second).addAppStartTask(first);
        start(dispatcher);
        assertTrue("Main task must finish before start returns", third.isSuccessful());
        dispatcher.await(); assertTrue(last.isSuccessful());
        assertEquals(Arrays.asList("main-1", "worker-1", "main-2", "worker-2"), order);
    }

    @Test public void failedBranchNeverLooksUpDescendantExecutors() throws Exception {
        A root = new A(); root.action = new Runnable() {
            @Override public void run() { throw new IllegalStateException("initialization failed"); }
        };
        B child = new B(A.class); C grandchild = new C(B.class); D independent = new D();
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(root)
                .addAppStartTask(child).addAppStartTask(grandchild).addAppStartTask(independent);
        start(dispatcher); dispatcher.await();
        assertTrue(independent.isSuccessful());
        assertTrue(child.isFinished()); assertTrue(grandchild.isFinished());
        assertEquals(0, child.lookups.get()); assertEquals(0, grandchild.lookups.get());
        assertEquals(0, child.runs.get()); assertEquals(0, grandchild.runs.get());
        assertSame(root.getFailure(), child.getFailure().getCause());
        assertSame(child.getFailure(), grandchild.getFailure().getCause());
    }

    @Test public void dependencyTimeoutWorksWithoutCallingAwaitAndCannotResurrectChild() throws Exception {
        CountDownLatch release = gate(); CountDownLatch entered = new CountDownLatch(1);
        A root = new A(); root.wait = false; root.action = block(entered, release);
        B child = new B(A.class);
        AppStartTaskDispatcher dispatcher = dispatcher(120).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher); assertTrue(entered.await(2, TimeUnit.SECONDS));
        awaitFinished(child);
        assertTrue(child.getFailure() instanceof TimeoutException);
        assertEquals(0, child.lookups.get()); assertEquals(0, child.runs.get());
        TaskExecutionStats stats = dispatcher.getTaskStats(B.class);
        assertTrue(stats.isFinished()); assertFalse(stats.isSuccessful());
        assertEquals(0, stats.getExecutionNanos()); assertEquals(0, stats.getQueueWaitNanos());
        assertTrue(stats.getDependencyWaitNanos() > 0);
        release.countDown(); awaitFinished(root);
        assertEquals(0, child.lookups.get()); assertEquals(0, child.runs.get());
    }

    @Test public void readyQueuedTaskCanFinishAfterDependencyBudget() throws Exception {
        Queue queue = new Queue();
        A root = new A(); root.main = true;
        B child = new B(A.class); child.executor = queue;
        AppStartTaskDispatcher dispatcher = dispatcher(150).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher);
        assertEquals(1, queue.size());
        SystemClock.sleep(200);
        assertFalse(child.isFinished());
        queue.runNext(); dispatcher.await();
        assertTrue(child.isSuccessful()); assertFalse(dispatcher.isWaitTimedOut());
    }

    @Test public void statsSeparateDependencyQueueExecutionAndRemainImmutable() throws Exception {
        Queue queue = new Queue();
        CountDownLatch release = gate(); CountDownLatch entered = new CountDownLatch(1);
        A root = new A(); root.action = block(entered, release);
        B child = new B(A.class); child.executor = queue; child.action = new Runnable() {
            @Override public void run() { SystemClock.sleep(40); }
        };
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(root).addAppStartTask(child);
        start(dispatcher); assertTrue(entered.await(2, TimeUnit.SECONDS));
        SystemClock.sleep(40);
        TaskExecutionStats waiting = dispatcher.getTaskStats(B.class);
        assertEquals(0, waiting.getQueueWaitNanos()); assertEquals(0, waiting.getExecutionNanos());
        assertFalse(waiting.isFinished());
        long originalSnapshot = waiting.getTotalNanos();
        release.countDown();
        assertTrue(queue.submitted.await(2, TimeUnit.SECONDS));
        SystemClock.sleep(40);
        TaskExecutionStats queued = dispatcher.getTaskStats(B.class);
        assertTrue(queued.getQueueWaitMillis() >= 20); assertEquals(0, queued.getExecutionNanos());
        queue.runNext(); dispatcher.await();
        TaskExecutionStats finished = dispatcher.getTaskStats(B.class);
        assertTrue(finished.isSuccessful()); assertTrue(finished.isFinished());
        assertTrue(finished.getDependencyWaitMillis() >= 20);
        assertTrue(finished.getQueueWaitMillis() >= 20); assertTrue(finished.getExecutionMillis() >= 20);
        assertEquals(finished.getTotalNanos(), finished.getDependencyWaitNanos()
                + finished.getQueueWaitNanos() + finished.getExecutionNanos());
        assertEquals(originalSnapshot, waiting.getTotalNanos()); assertFalse(waiting.isFinished());
        assertEquals(0, dispatcher.getTaskStats(A.class).getDependencyWaitNanos());
        List<TaskExecutionStats> snapshots = dispatcher.getTaskStats();
        assertEquals(2, snapshots.size()); assertEquals(A.class, snapshots.get(0).getTaskClass());
        try { snapshots.clear(); fail("Snapshots must be immutable"); }
        catch (UnsupportedOperationException expected) { }
    }

    @Test public void inlineExecutorsCanDriveDependencyChainWithoutDuplicateCompletion() throws Exception {
        Executor inline = new Executor() { @Override public void execute(Runnable command) { command.run(); } };
        A a = new A(); B b = new B(A.class); C c = new C(B.class); D d = new D(C.class);
        a.executor = inline; b.executor = inline; c.executor = inline; d.executor = inline;
        AppStartTaskDispatcher dispatcher = dispatcher(5000).addAppStartTask(d).addAppStartTask(c)
                .addAppStartTask(b).addAppStartTask(a);
        start(dispatcher); dispatcher.await();
        for (Task task : Arrays.<Task>asList(a, b, c, d)) {
            assertTrue(task.isSuccessful()); assertEquals(1, task.runs.get()); assertEquals(1, task.lookups.get());
        }
        assertFalse(dispatcher.isWaitTimedOut());
    }

    private CountDownLatch gate() { CountDownLatch gate = new CountDownLatch(1); gates.add(gate); return gate; }
    private Runnable block(final CountDownLatch entered, final CountDownLatch release) {
        return new Runnable() {
            @Override public void run() {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
            }
        };
    }
    private Runnable record(final List<String> events, final String event, final boolean main) {
        return new Runnable() {
            @Override public void run() {
                if ((Looper.myLooper() == Looper.getMainLooper()) != main) { throw new IllegalStateException("Wrong thread"); }
                events.add(event);
            }
        };
    }
    private AppStartTaskDispatcher dispatcher(long timeout) {
        return AppStartTaskDispatcher.createInstance().setContext(application).setAllTaskWaitTimeOut(timeout);
    }
    private void start(final AppStartTaskDispatcher dispatcher) {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(new Runnable() {
            @Override public void run() { try { dispatcher.start(); } catch (Throwable error) { failure.set(error); } }
        });
        if (failure.get() != null) { throw new AssertionError(failure.get()); }
    }
    private void awaitFinished(AppStartTask task) {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (!task.isFinished() && SystemClock.elapsedRealtime() < deadline) { SystemClock.sleep(5); }
        assertTrue("Task must reach a terminal result", task.isFinished());
    }
    private static class Queue implements Executor {
        final CountDownLatch submitted = new CountDownLatch(1);
        final java.util.concurrent.ConcurrentLinkedQueue<Runnable> commands = new java.util.concurrent.ConcurrentLinkedQueue<>();
        @Override public void execute(Runnable command) { commands.add(command); submitted.countDown(); }
        int size() { return commands.size(); }
        void runNext() { commands.remove().run(); }
    }
    private abstract class Task extends AppStartTask {
        boolean main;
        boolean wait = true;
        Executor executor = workers;
        Runnable action;
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();
        final List<Class<? extends AppStartTask>> dependencies;
        @SafeVarargs Task(Class<? extends AppStartTask>... dependencies) {
            super(ReadySchedulingTest.this.application); this.dependencies = Arrays.asList(dependencies);
        }
        @Override public void run() { runs.incrementAndGet(); if (action != null) { action.run(); } }
        @Override public boolean isRunOnMainThread() { return main; }
        @Override public boolean needWait() { return wait; }
        @Override public Executor runOnExecutor() { lookups.incrementAndGet(); return executor; }
        @Override public List<Class<? extends AppStartTask>> getDependsTaskList() { return dependencies; }
    }
    private class A extends Task { @SafeVarargs A(Class<? extends AppStartTask>... parents) { super(parents); } }
    private class B extends Task { @SafeVarargs B(Class<? extends AppStartTask>... parents) { super(parents); } }
    private class C extends Task { @SafeVarargs C(Class<? extends AppStartTask>... parents) { super(parents); } }
    private class D extends Task { @SafeVarargs D(Class<? extends AppStartTask>... parents) { super(parents); } }
}
