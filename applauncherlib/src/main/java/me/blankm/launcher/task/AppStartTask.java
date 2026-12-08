package me.blankm.launcher.task;

import android.app.Application;
import android.os.Process;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import me.blankm.launcher.base.TaskInterface;
import me.blankm.launcher.executor.TaskExecutorManager;

/**
 * A startup task. Each instance can be scheduled only once.
 */
public abstract class AppStartTask implements TaskInterface {
    protected Application application;
    private CountDownLatch dependencies;
    private List<Class<? extends AppStartTask>> dependencySnapshot;
    private volatile Throwable dependencyFailure;
    private volatile Throwable failure;
    private volatile boolean finished;

    public AppStartTask(Application application) {
        this.application = application;
    }

    /**
     * Read configuration once, only after subclass construction has completed.
     */
    public final synchronized List<Class<? extends AppStartTask>> getDependenciesSnapshot() {
        if (dependencySnapshot == null) {
            List<Class<? extends AppStartTask>> configured = getDependsTaskList();
            dependencySnapshot = configured == null
                    ? Collections.<Class<? extends AppStartTask>>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(configured));
        }
        return dependencySnapshot;
    }

    /**
     * Called by the scheduler after construction and graph validation.
     */
    public final synchronized void prepareDependencies(int count) {
        if (dependencies != null) {
            throw new IllegalStateException("Task instances cannot be reused: " + getClass().getName());
        }
        dependencies = new CountDownLatch(count);
    }

    public final boolean awaitDependencies(long timeoutMillis) throws InterruptedException {
        if (dependencies == null) {
            throw new IllegalStateException("Task has not been prepared");
        }
        boolean ready = dependencies.await(timeoutMillis, TimeUnit.MILLISECONDS);
        if (dependencyFailure != null) {
            throw new IllegalStateException("Dependency failed for " + getClass().getName(), dependencyFailure);
        }
        return ready;
    }

    /**
     * Legacy entry point; an interrupted wait must not permit execution.
     */
    public void waitToNotify() {
        try {
            awaitDependencies(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dependency wait interrupted", e);
        }
    }

    public void Notify() {
        notifyDependency(null);
    }

    public final synchronized void notifyDependency(Throwable cause) {
        if (cause != null) {
            if (dependencyFailure == null) {
                dependencyFailure = cause;
            }
            // A failed prerequisite makes this task ineligible immediately.
            while (dependencies.getCount() > 0) {
                dependencies.countDown();
            }
        } else {
            dependencies.countDown();
        }
    }

    /**
     * Records a terminal result once, including rejection or dependency failure.
     */
    public final synchronized boolean finish(Throwable cause) {
        if (finished) {
            return false;
        }
        failure = cause;
        finished = true;
        return true;
    }

    public final boolean isFinished() {
        return finished;
    }

    public final boolean isSuccessful() {
        return finished && failure == null;
    }

    public final Throwable getFailure() {
        return failure;
    }

    @Override
    public int priority() {
        return Process.THREAD_PRIORITY_BACKGROUND;
    }

    public abstract void run();

    @Override
    public Executor runOnExecutor() {
        return TaskExecutorManager.getInstance().getIOThreadPoolExecutor();
    }

    @Override
    public List<Class<? extends AppStartTask>> getDependsTaskList() {
        return null;
    }

    @Override
    public boolean needWait() {
        return false;
    }

    public abstract boolean isRunOnMainThread();
}
