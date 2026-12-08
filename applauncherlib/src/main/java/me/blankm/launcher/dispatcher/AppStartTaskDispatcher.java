package me.blankm.launcher.dispatcher;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import me.blankm.launcher.runnable.AppStartTaskRunnable;
import me.blankm.launcher.task.AppStartTask;
import me.blankm.launcher.util.AppStartTaskLogUtil;
import me.blankm.launcher.util.AppStartTaskSortUtil;
import me.blankm.launcher.util.ProcessUtil;

/** One-shot startup dispatcher. Configure and start from the main thread. */
public class AppStartTaskDispatcher {
    private static final long DEFAULT_WAIT_MILLIS = 10000;
    private static volatile AppStartTaskDispatcher instance;
    private boolean contextSet;
    private boolean mainProcess;
    private final HashMap<Class<? extends AppStartTask>, AppStartTask> tasks = new HashMap<>();
    private final HashMap<Class<? extends AppStartTask>, List<Class<? extends AppStartTask>>> children = new HashMap<>();
    private final List<AppStartTask> registeredTasks = new ArrayList<>();
    private final List<AppStartTask> mainTasks = new ArrayList<>();
    private final List<AppStartTask> backgroundTasks = new ArrayList<>();
    private final Set<Class<? extends AppStartTask>> awaitedTasks = new HashSet<>();
    private CountDownLatch completion;
    private long startTime;
    private long waitTimeoutMillis = DEFAULT_WAIT_MILLIS;
    private boolean started;
    private volatile boolean showLog;
    private volatile boolean waitTimedOut;

    private AppStartTaskDispatcher() {
    }

    /** Creates an independent one-shot dispatcher without modifying the singleton. */
    public static AppStartTaskDispatcher createInstance() {
        return new AppStartTaskDispatcher();
    }

    public static AppStartTaskDispatcher getInstance() {
        if (instance == null) {
            synchronized (AppStartTaskDispatcher.class) {
                if (instance == null) {
                    instance = new AppStartTaskDispatcher();
                }
            }
        }
        return instance;
    }

    public synchronized AppStartTaskDispatcher setContext(Context context) {
        requireNotStarted();
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        Context applicationContext = context.getApplicationContext();
        if (applicationContext == null) {
            throw new IllegalArgumentException("Application Context must not be null");
        }
        mainProcess = ProcessUtil.isMainProcess(applicationContext);
        contextSet = true;
        return this;
    }

    public synchronized AppStartTaskDispatcher setAllTaskWaitTimeOut(long timeoutMillis) {
        requireNotStarted();
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("Timeout must not be negative");
        }
        waitTimeoutMillis = timeoutMillis == 0 ? DEFAULT_WAIT_MILLIS : timeoutMillis;
        return this;
    }

    public AppStartTaskDispatcher setShowLog(boolean showLog) {
        this.showLog = showLog;
        return this;
    }

    public boolean isShowLog() {
        return showLog;
    }

    public synchronized AppStartTaskDispatcher addAppStartTask(AppStartTask task) {
        requireNotStarted();
        if (task == null) {
            throw new IllegalArgumentException("Task must not be null");
        }
        registeredTasks.add(task);
        return this;
    }

    private void requireNotStarted() {
        if (started) {
            throw new IllegalStateException("Dispatcher can only be started once");
        }
    }

    public AppStartTaskDispatcher start() {
        synchronized (this) {
            requireNotStarted();
            if (!contextSet) {
                throw new IllegalStateException("Call setContext() before start()");
            }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                throw new IllegalStateException("start() must be called on the main thread");
            }
            started = true;
            startTime = SystemClock.elapsedRealtime();
            if (!mainProcess) {
                completion = new CountDownLatch(0);
                return this;
            }
            List<AppStartTask> sorted = AppStartTaskSortUtil.getSortResult(registeredTasks, tasks, children);
            if (showLog) {
                StringBuilder order = new StringBuilder("Task order:");
                for (AppStartTask task : sorted) {
                    order.append(' ').append(task.getClass().getSimpleName());
                }
                AppStartTaskLogUtil.showLog(order.toString(), null);
            }
            for (AppStartTask task : sorted) {
                task.prepareDependencies(task.getDependenciesSnapshot().size());
                if (task.isRunOnMainThread()) {
                    mainTasks.add(task);
                } else {
                    backgroundTasks.add(task);
                    if (task.needWait()) {
                        awaitedTasks.add(task.getClass());
                    }
                }
            }
            completion = new CountDownLatch(awaitedTasks.size());
        }
        // Never hold the configuration lock while invoking application code.
        for (AppStartTask task : backgroundTasks) {
            try {
                task.runOnExecutor().execute(new AppStartTaskRunnable(task, this));
            } catch (Throwable e) {
                // Kotlin implementations can throw checked exceptions from either call.
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                finishTask(task, e);
                if (e instanceof Error) {
                    throw (Error) e;
                }
            }
        }
        for (AppStartTask task : mainTasks) {
            new AppStartTaskRunnable(task, this).run();
        }
        return this;
    }

    /** Shared budget for dependency waits and await(); running work is not cancelled. */
    public long getRemainingWaitMillis() {
        return Math.max(0, waitTimeoutMillis - (SystemClock.elapsedRealtime() - startTime));
    }

    public void setNotifyChildren(AppStartTask task) {
        List<Class<? extends AppStartTask>> dependentClasses = children.get(task.getClass());
        if (dependentClasses != null) {
            for (Class<? extends AppStartTask> dependent : dependentClasses) {
                tasks.get(dependent).notifyDependency(task.getFailure());
            }
        }
    }

    public void markAppStartTaskFinish(AppStartTask task) {
        finishTask(task, null);
    }

    public void finishTask(AppStartTask task, Throwable failure) {
        if (!task.finish(failure)) {
            return;
        }
        setNotifyChildren(task);
        if (awaitedTasks.contains(task.getClass())) {
            completion.countDown();
        }
        if (showLog) {
            AppStartTaskLogUtil.showLog("Task " + task.getClass().getSimpleName()
                    + (failure == null ? " completed" : " failed: " + failure), failure);
        }
    }

    public void await() {
        if (completion == null) {
            throw new IllegalStateException("Call start() successfully before await()");
        }
        try {
            waitTimedOut = !completion.await(getRemainingWaitMillis(), TimeUnit.MILLISECONDS);
            if (showLog) {
                AppStartTaskLogUtil.showLog("Startup wait " + (waitTimedOut ? "timed out" : "completed")
                        + " after " + (SystemClock.elapsedRealtime() - startTime) + " ms", null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean isWaitTimedOut() {
        return waitTimedOut;
    }
}
