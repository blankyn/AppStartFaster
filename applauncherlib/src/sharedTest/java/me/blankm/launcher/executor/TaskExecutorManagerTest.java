package me.blankm.launcher.executor;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** 使用独立线程池验证限流与拒绝行为，不关闭生产单例。 */
public class TaskExecutorManagerTest {
    private TaskExecutorManager manager;
    private final CountDownLatch release = new CountDownLatch(1);

    @Before public void setUp() { manager = new TaskExecutorManager(1, 2, 2); }

    @After public void tearDown() throws Exception {
        release.countDown();
        manager.getCPUThreadPoolExecutor().shutdownNow();
        manager.getIOThreadPoolExecutor().shutdownNow();
        assertTrue(manager.getCPUThreadPoolExecutor().awaitTermination(2, TimeUnit.SECONDS));
        assertTrue(manager.getIOThreadPoolExecutor().awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test public void cpuSaturationRejectsWithoutRunningOnCaller() throws Exception {
        assertSaturation(manager.getCPUThreadPoolExecutor(), 1);
    }

    @Test public void ioSaturationRejectsWithoutCreatingExtraWorkers() throws Exception {
        assertSaturation((ThreadPoolExecutor) manager.getIOThreadPoolExecutor(), 2);
    }

    private void assertSaturation(ThreadPoolExecutor pool, int workers) throws Exception {
        final CountDownLatch started = new CountDownLatch(workers);
        Runnable blocking = new Runnable() {
            @Override public void run() {
                started.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        for (int i = 0; i < workers; i++) { pool.execute(blocking); }
        assertTrue(started.await(1, TimeUnit.SECONDS));
        final CountDownLatch queued = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            pool.execute(new Runnable() { @Override public void run() { queued.countDown(); } });
        }
        final AtomicBoolean rejectedRan = new AtomicBoolean();
        try {
            pool.execute(new Runnable() { @Override public void run() { rejectedRan.set(true); } });
            fail("Full pool must explicitly reject");
        } catch (RejectedExecutionException expected) { }
        assertFalse(rejectedRan.get());
        assertEquals(workers, pool.getLargestPoolSize());
        release.countDown();
        assertTrue(queued.await(1, TimeUnit.SECONDS));
    }

    @Test public void shutdownRejectsWithoutFallbackExecutor() {
        for (ThreadPoolExecutor pool : new ThreadPoolExecutor[] {manager.getCPUThreadPoolExecutor(),
                (ThreadPoolExecutor) manager.getIOThreadPoolExecutor()}) {
            pool.shutdown();
            final AtomicBoolean ran = new AtomicBoolean();
            try {
                pool.execute(new Runnable() { @Override public void run() { ran.set(true); } });
                fail("Closed pool must reject instead of creating another executor");
            } catch (RejectedExecutionException expected) { }
            assertFalse(ran.get());
        }
    }

    @Test public void workerNamesDistinguishPoolsAndWorkersAreReused() throws Exception {
        Callable<Thread> current = new Callable<Thread>() {
            @Override public Thread call() { return Thread.currentThread(); }
        };
        Thread first = manager.getCPUThreadPoolExecutor().submit(current).get(1, TimeUnit.SECONDS);
        Thread second = manager.getCPUThreadPoolExecutor().submit(current).get(1, TimeUnit.SECONDS);
        Thread io = manager.getIOThreadPoolExecutor().submit(current).get(1, TimeUnit.SECONDS);
        assertSame(first, second);
        assertTrue(first.getName().startsWith("app-start-cpu-"));
        assertTrue(io.getName().startsWith("app-start-io-"));
        assertNotSame(Thread.currentThread(), first);
        assertNotSame(Thread.currentThread(), io);
    }
}
