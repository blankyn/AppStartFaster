package me.blankm.launcher.dispatcher;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import me.blankm.launcher.model.TaskExecutionStats;
import me.blankm.launcher.runnable.AppStartTaskRunnable;
import me.blankm.launcher.task.AppStartTask;
import me.blankm.launcher.util.AppStartTaskLogUtil;
import me.blankm.launcher.util.AppStartTaskSortUtil;
import me.blankm.launcher.util.ProcessUtil;

/**
 * 一次性启动调度器：后台任务仅在前置全部成功后提交，不占用工作线程等待依赖。
 * 主线程任务仍在 start 内按拓扑顺序同步执行；图状态变更串行化，用户代码在锁外执行。
 * 普通失败跳过后继但允许独立分支继续；严重 Error 记录结果后继续抛出。
 */
public class AppStartTaskDispatcher {
    private static final long DEFAULT_WAIT_MILLIS = 10000;
    private static volatile AppStartTaskDispatcher instance;
    private boolean contextSet;
    private boolean mainProcess;
    private boolean started;
    private volatile boolean showLog;
    private volatile boolean waitTimedOut;
    private long startTime;
    private long startNanos;
    private long waitTimeoutMillis = DEFAULT_WAIT_MILLIS;
    private CountDownLatch completion;
    private final List<AppStartTask> registeredTasks = new ArrayList<>();
    private final HashMap<Class<? extends AppStartTask>, AppStartTask> tasks = new HashMap<>();
    private final HashMap<Class<? extends AppStartTask>, List<Class<? extends AppStartTask>>> children = new HashMap<>();
    private final Set<Class<? extends AppStartTask>> awaitedTasks = new HashSet<>();
    private final Object graphLock = new Object();
    private final HashMap<Class<? extends AppStartTask>, Node> nodes = new HashMap<>();
    private final List<Node> sortedNodes = new ArrayList<>();
    private int waitingDependencies;
    private ScheduledFuture<?> dependencyTimeout;
    // 同步执行器可能内联完成父任务；用线程内队列展开后继，避免深链递归提交溢出栈。
    private final ThreadLocal<ArrayDeque<Node>> submissions = new ThreadLocal<>();

    private static final class Node {
        final AppStartTask task;
        final boolean main;
        final boolean awaited;
        final long createdAt;
        int remaining;
        boolean submitted;
        boolean completed;
        long readyAt = -1;
        long executionAt = -1;
        long finishedAt = -1;

        Node(AppStartTask task, long createdAt, boolean main, boolean awaited) {
            this.task = task;
            this.main = main;
            this.awaited = awaited;
            this.createdAt = createdAt;
            remaining = task.getDependenciesSnapshot().size();
            if (remaining == 0) { readyAt = createdAt; }
        }
    }

    private static final class Result {
        final Node node;
        final Throwable failure;
        final boolean onlyWhileWaiting;
        Result(Node node, Throwable failure, boolean onlyWhileWaiting) {
            this.node = node;
            this.failure = failure;
            this.onlyWhileWaiting = onlyWhileWaiting;
        }
    }

    /** 单个共享定时线程不执行业务任务；取消后 purge，避免长预算保留已结束的调度器。 */
    private static final class Deadlines {
        static final ScheduledThreadPoolExecutor EXECUTOR = create();
        private static ScheduledThreadPoolExecutor create() {
            ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
                @Override public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "app-start-deadline");
                    thread.setDaemon(true);
                    return thread;
                }
            });
            executor.setKeepAliveTime(5, TimeUnit.SECONDS);
            executor.allowCoreThreadTimeOut(true);
            return executor;
        }
    }

    private AppStartTaskDispatcher() { }
    /** 创建独立的一次性调度器；不同实例也不能共享已准备过的任务对象。 */
    public static AppStartTaskDispatcher createInstance() { return new AppStartTaskDispatcher(); }
    /** 获取进程共享实例；任务和配置在第一次 start 后冻结。 */
    public static AppStartTaskDispatcher getInstance() {
        if (instance == null) {
            synchronized (AppStartTaskDispatcher.class) {
                if (instance == null) { instance = new AppStartTaskDispatcher(); }
            }
        }
        return instance;
    }

    /** 只保存进程判断结果，不持有调用方 Context。 */
    public synchronized AppStartTaskDispatcher setContext(Context context) {
        requireNotStarted();
        if (context == null || context.getApplicationContext() == null) {
            throw new IllegalArgumentException("Application Context must not be null");
        }
        mainProcess = ProcessUtil.isMainProcess(context.getApplicationContext());
        contextSet = true;
        return this;
    }

    /** 共享预算从 start 开始；0 使用默认 10 秒，不限制已经进入 run 的执行时间。 */
    public synchronized AppStartTaskDispatcher setAllTaskWaitTimeOut(long timeoutMillis) {
        requireNotStarted();
        if (timeoutMillis < 0) { throw new IllegalArgumentException("Timeout must not be negative"); }
        waitTimeoutMillis = timeoutMillis == 0 ? DEFAULT_WAIT_MILLIS : timeoutMillis;
        return this;
    }

    public AppStartTaskDispatcher setShowLog(boolean enabled) { showLog = enabled; return this; }
    public boolean isShowLog() { return showLog; }

    /** 注册任务；依赖必须显式注册，重复类型、重复前置和环在 start 中统一校验。 */
    public synchronized AppStartTaskDispatcher addAppStartTask(AppStartTask task) {
        requireNotStarted();
        if (task == null) { throw new IllegalArgumentException("Task must not be null"); }
        registeredTasks.add(task);
        return this;
    }

    private void requireNotStarted() {
        if (started) { throw new IllegalStateException("Dispatcher can only be started once"); }
    }

    /**
     * 校验整张图并初始化所有依赖锁后才运行用户代码。
     * 主线程任务同步执行；后台根节点先提交，其余后台节点由前置完成事件驱动提交。
     */
    public AppStartTaskDispatcher start() {
        List<Node> mainTasks = new ArrayList<>();
        List<Node> ready = new ArrayList<>();
        synchronized (this) {
            requireNotStarted();
            if (!contextSet) { throw new IllegalStateException("Call setContext() before start()"); }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                throw new IllegalStateException("start() must be called on the main thread");
            }
            started = true;
            startTime = SystemClock.elapsedRealtime();
            startNanos = System.nanoTime();
            if (!mainProcess) { completion = new CountDownLatch(0); return this; }
            List<AppStartTask> sorted = AppStartTaskSortUtil.getSortResult(registeredTasks, tasks, children);
            List<Node> prepared = new ArrayList<>();
            // 可覆盖的策略方法在图锁外读取一次，后续工作线程只使用冻结后的节点属性。
            for (AppStartTask task : sorted) {
                task.prepareDependencies(task.getDependenciesSnapshot().size());
                boolean main = task.isRunOnMainThread();
                prepared.add(new Node(task, startNanos, main, !main && task.needWait()));
            }
            synchronized (graphLock) {
                for (Node node : prepared) {
                    AppStartTask task = node.task;
                    nodes.put(task.getClass(), node);
                    sortedNodes.add(node);
                    if (node.remaining > 0) { waitingDependencies++; }
                    if (node.main) { mainTasks.add(node); }
                    else {
                        if (node.awaited) { awaitedTasks.add(task.getClass()); }
                        if (node.remaining == 0) { node.submitted = true; ready.add(node); }
                    }
                }
                completion = new CountDownLatch(awaitedTasks.size());
                if (waitingDependencies > 0) {
                    dependencyTimeout = Deadlines.EXECUTOR.schedule(new Runnable() {
                        @Override public void run() { expireWaitingTasks(); }
                    }, getRemainingWaitMillis(), TimeUnit.MILLISECONDS);
                }
            }
        }
        // 避免在配置锁或图锁内调用 Executor、任务代码或日志回调。
        if (showLog) {
            StringBuilder order = new StringBuilder("Task order:");
            for (Node node : sortedNodes) { order.append(' ').append(node.task.getClass().getSimpleName()); }
            AppStartTaskLogUtil.showLog(order.toString(), null);
        }
        submitReady(ready);
        for (Node node : mainTasks) {
            if (!node.task.isFinished()) { new AppStartTaskRunnable(node.task, this).run(); }
        }
        return this;
    }

    public long getRemainingWaitMillis() {
        return Math.max(0, waitTimeoutMillis - (SystemClock.elapsedRealtime() - startTime));
    }

    private TimeoutException timeout(Node node) {
        return new TimeoutException("Dependency wait timed out: " + node.task.getClass().getName());
    }

    /** 定时器只终结尚未就绪的节点；就绪后排队或已经运行的任务不被强制取消。 */
    private void expireWaitingTasks() {
        ArrayDeque<Result> expired = new ArrayDeque<>();
        synchronized (graphLock) {
            dependencyTimeout = null;
            for (Node node : sortedNodes) {
                if (!node.completed && node.remaining > 0) { expired.add(new Result(node, timeout(node), true)); }
            }
        }
        complete(expired);
    }

    private void submitReady(List<Node> ready) {
        if (ready.isEmpty()) { return; }
        ArrayDeque<Node> queue = submissions.get();
        if (queue != null) { queue.addAll(ready); return; }
        queue = new ArrayDeque<>(ready);
        submissions.set(queue);
        try {
            Node node;
            while ((node = queue.poll()) != null) {
                if (node.task.isFinished()) { continue; }
                try {
                    node.task.runOnExecutor().execute(new AppStartTaskRunnable(node.task, this));
                } catch (Throwable failure) {
                    if (failure instanceof InterruptedException) { Thread.currentThread().interrupt(); }
                    finishTask(node.task, failure);
                    if (failure instanceof Error) { throw (Error) failure; }
                }
            }
        } finally {
            submissions.remove();
        }
    }

    /** 包装器进入执行阶段；与超时/失败收尾竞争时只允许未完成且已就绪的节点运行。 */
    public boolean onExecutionStart(AppStartTask task) {
        synchronized (graphLock) {
            Node node = requireNode(task);
            if (node.completed) { return false; }
            if (node.remaining != 0) { throw new IllegalStateException("Task dependencies are not ready"); }
            node.executionAt = System.nanoTime();
            return true;
        }
    }

    private Node requireNode(AppStartTask task) {
        Node node = nodes.get(task.getClass());
        if (node == null || node.task != task) { throw new IllegalArgumentException("Task is not registered here"); }
        return node;
    }

    /** 兼容入口：仅允许对已有终态的任务推进后继，重复调用不会重复释放计数。 */
    public void setNotifyChildren(AppStartTask task) {
        if (!task.isFinished()) { throw new IllegalStateException("Task has not finished"); }
        finishTask(task, task.getFailure());
    }

    public void markAppStartTaskFinish(AppStartTask task) { finishTask(task, null); }

    /** 成功、提交拒绝、执行失败、依赖失败共用幂等收尾；用队列传播失败，避免深图递归。 */
    public void finishTask(AppStartTask task, Throwable failure) {
        ArrayDeque<Result> results = new ArrayDeque<>();
        synchronized (graphLock) { results.add(new Result(requireNode(task), failure, false)); }
        complete(results);
    }

    private void complete(ArrayDeque<Result> results) {
        List<Node> ready = new ArrayList<>();
        List<Result> logs = new ArrayList<>();
        ScheduledFuture<?> cancel = null;
        synchronized (graphLock) {
            Result result;
            while ((result = results.poll()) != null) {
                Node node = result.node;
                if (node.completed || (result.onlyWhileWaiting && node.remaining == 0)) { continue; }
                if (node.remaining > 0) {
                    waitingDependencies--;
                    // 唤醒正在 start 内等待该节点依赖的主线程包装器。
                    node.task.notifyDependency(result.failure);
                }
                node.task.finish(result.failure);
                node.completed = true;
                node.finishedAt = System.nanoTime();
                Throwable failure = node.task.getFailure();
                if (awaitedTasks.contains(node.task.getClass())) { completion.countDown(); }
                if (showLog) { logs.add(new Result(node, failure, false)); }
                for (Class<? extends AppStartTask> childClass : children.get(node.task.getClass())) {
                    Node child = nodes.get(childClass);
                    if (child.completed) { continue; }
                    child.task.notifyDependency(failure);
                    if (failure != null) {
                        results.add(new Result(child, new IllegalStateException(
                                "Dependency failed for " + childClass.getName(), failure), false));
                    } else if (--child.remaining == 0) {
                        waitingDependencies--;
                        if (getRemainingWaitMillis() == 0) {
                            results.add(new Result(child, timeout(child), false));
                        } else {
                            child.readyAt = System.nanoTime();
                            if (!child.main && !child.submitted) { child.submitted = true; ready.add(child); }
                        }
                    }
                }
            }
            if (waitingDependencies == 0 && dependencyTimeout != null) {
                cancel = dependencyTimeout;
                dependencyTimeout = null;
            }
        }
        if (cancel != null) { cancel.cancel(false); Deadlines.EXECUTOR.purge(); }
        for (Result log : logs) {
            TaskExecutionStats stats = snapshot(log.node, log.node.finishedAt);
            AppStartTaskLogUtil.showLog("Task " + stats.getTaskClass().getSimpleName()
                    + " dependency=" + stats.getDependencyWaitMillis() + "ms queue=" + stats.getQueueWaitMillis()
                    + "ms execution=" + stats.getExecutionMillis() + "ms total=" + stats.getTotalMillis()
                    + "ms success=" + stats.isSuccessful(), log.failure);
        }
        submitReady(ready);
    }

    /** 获取拓扑顺序的不可变耗时快照，不暴露调度中的可变节点。 */
    public List<TaskExecutionStats> getTaskStats() {
        synchronized (graphLock) {
            long now = System.nanoTime();
            List<TaskExecutionStats> result = new ArrayList<>();
            for (Node node : sortedNodes) { result.add(snapshot(node, now)); }
            return Collections.unmodifiableList(result);
        }
    }

    /** 查询单个已初始化节点的不可变快照，未知类型或启动前查询会抛出参数异常。 */
    public TaskExecutionStats getTaskStats(Class<? extends AppStartTask> taskClass) {
        synchronized (graphLock) {
            Node node = nodes.get(taskClass);
            if (node == null) { throw new IllegalArgumentException("Unknown task class"); }
            return snapshot(node, System.nanoTime());
        }
    }

    private TaskExecutionStats snapshot(Node node, long now) {
        long end = node.finishedAt >= 0 ? node.finishedAt : now;
        long dependenciesEnd = node.readyAt >= 0 ? node.readyAt : end;
        long queueEnd = node.executionAt >= 0 ? node.executionAt : end;
        return new TaskExecutionStats(node.task.getClass(), dependenciesEnd - node.createdAt,
                node.readyAt < 0 ? 0 : queueEnd - node.readyAt,
                node.executionAt < 0 ? 0 : end - node.executionAt,
                node.completed, node.completed && node.task.isSuccessful());
    }

    /** 只等待 needWait=true 的后台任务；超时不强制中断已开始执行的业务代码。 */
    public void await() {
        if (completion == null) { throw new IllegalStateException("Call start() successfully before await()"); }
        try {
            waitTimedOut = !completion.await(getRemainingWaitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
    }

    public boolean isWaitTimedOut() { return waitTimedOut; }
}
