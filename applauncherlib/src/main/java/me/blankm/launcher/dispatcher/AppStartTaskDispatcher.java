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

/**
 * 启动任务的一次性调度入口，负责依赖图校验、线程分发、失败传播及启动等待。
 * <p>配置完成后在主线程调用 start；调度器与注册的任务实例均不能再次启动。
 * 后台任务先提交，再同步执行主线程任务，避免主线程先等待尚未提交的依赖。
 * 任务失败会阻止其后继执行，但普通异常不阻断独立任务的分发；严重 Error 继续抛出。
 */
public class AppStartTaskDispatcher {
    // 从 start 开始累计的共享等待预算，不是单个任务 run 方法的执行超时。
    private static final long DEFAULT_WAIT_MILLIS = 10000;
    private static volatile AppStartTaskDispatcher instance;
    // 仅记录 Context 已校验和主进程判断结果，避免单例保留调用方 Context。
    private boolean contextSet;
    private boolean mainProcess;
    // 任务类型是图节点的唯一标识，每种具体 Class 只允许注册一个实例。
    private final HashMap<Class<? extends AppStartTask>, AppStartTask> tasks = new HashMap<>();
    // 反向邻接表：前置任务类型 -> 直接后继类型，用于完成时定向通知。
    private final HashMap<Class<? extends AppStartTask>, List<Class<? extends AppStartTask>>> children = new HashMap<>();
    private final List<AppStartTask> registeredTasks = new ArrayList<>();
    private final List<AppStartTask> mainTasks = new ArrayList<>();
    private final List<AppStartTask> backgroundTasks = new ArrayList<>();
    // 用 Class 而非任务对象判定等待成员，避免子类 equals/hashCode 合并任务或运行后变化。
    private final Set<Class<? extends AppStartTask>> awaitedTasks = new HashSet<>();
    // 只统计 needWait=true 的后台任务；成功、失败或跳过均需要释放对应计数。
    private CountDownLatch completion;
    // 使用单调时钟度量预算，避免用户修改系统日期影响等待时间。
    private long startTime;
    private long waitTimeoutMillis = DEFAULT_WAIT_MILLIS;
    private boolean started;
    private volatile boolean showLog;
    private volatile boolean waitTimedOut;

    private AppStartTaskDispatcher() {
    }

    /**
     * 创建独立的一次性调度器，不覆盖全局单例。
     * 适用于相互隔离的启动任务组及测试；不同调度器之间也不能复用同一任务实例。
     */
    public static AppStartTaskDispatcher createInstance() {
        return new AppStartTaskDispatcher();
    }

    /**
     * 获取进程内共享的启动调度器，使用 volatile 与双重检查安全发布实例。
     */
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

    /**
     * 在启动前校验 Context，并用 Application Context 判断是否位于主进程。
     * 只保存判断结果，不保存 Context 引用。
     *
     * @param context 已附加到 Application 的有效上下文
     * @return 当前调度器，支持链式配置
     */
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

    /**
     * 配置从 start 开始计算的总等待预算。
     *
     * @param timeoutMillis 非负毫秒数；0 使用默认 10 秒，负数被拒绝
     * @return 当前调度器
     */
    public synchronized AppStartTaskDispatcher setAllTaskWaitTimeOut(long timeoutMillis) {
        requireNotStarted();
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("Timeout must not be negative");
        }
        waitTimeoutMillis = timeoutMillis == 0 ? DEFAULT_WAIT_MILLIS : timeoutMillis;
        return this;
    }

    /**
     * 控制本调度器的诊断日志；允许启动后切换，不改变调度行为。
     */
    public AppStartTaskDispatcher setShowLog(boolean showLog) {
        this.showLog = showLog;
        return this;
    }

    /**
     * 返回日志开关；volatile 使工作线程能够看到最新配置。
     */
    public boolean isShowLog() {
        return showLog;
    }

    /**
     * 注册尚未启动的任务。添加顺序不决定依赖执行顺序，图校验在 start 中完成。
     *
     * @param task 非空且未被其他调度器启动过的任务实例
     * @return 当前调度器
     */
    public synchronized AppStartTaskDispatcher addAppStartTask(AppStartTask task) {
        requireNotStarted();
        if (task == null) {
            throw new IllegalArgumentException("Task must not be null");
        }
        registeredTasks.add(task);
        return this;
    }

    /**
     * 拒绝重复启动及启动后修改关键配置；调用方通过配置锁串行化状态检查。
     */
    private void requireNotStarted() {
        if (started) {
            throw new IllegalStateException("Dispatcher can only be started once");
        }
    }

    /**
     * 在主线程校验依赖图、冻结任务配置并启动调度。
     * <p>先提交后台任务，再在当前线程同步执行主线程任务。主线程任务等待依赖时
     * 同样使用共享预算，但其 run 本身无法被该预算抢占。
     *
     * @return 当前调度器，可继续调用 await 等待指定后台任务
     * @throws IllegalStateException 未配置 Context、重复启动或在非主线程调用
     */
    public AppStartTaskDispatcher start() {
        synchronized (this) {
            requireNotStarted();
            if (!contextSet) {
                throw new IllegalStateException("Call setContext() before start()");
            }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                throw new IllegalStateException("start() must be called on the main thread");
            }
            // 从此冻结注册表和超时配置；图校验失败也不能复用本调度器重试。
            started = true;
            startTime = SystemClock.elapsedRealtime();
            // 非主进程不分发任务，仍初始化零计数锁，使链式 start().await() 可以返回。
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
            // 先为所有节点准备依赖锁，再允许任意执行器运行任务，防止通知未初始化节点。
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
        // 执行用户代码时释放配置锁，避免任务尝试修改配置时阻塞完成通知和主线程。
        for (AppStartTask task : backgroundTasks) {
            try {
                task.runOnExecutor().execute(new AppStartTaskRunnable(task, this));
            } catch (Throwable e) {
                // 获取执行器与 execute 均可能由 Kotlin 实现，并抛出 Java 签名未声明的受检异常。
                // 保留当前提交线程的取消信号；后续在该线程等待的任务也会感知中断。
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                // 与 Runnable 内的完成通知共用幂等入口，兼容同步执行器已经收尾的情况。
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

    /**
     * 返回共享预算的剩余毫秒数，最小为 0。
     * 依赖等待与 await 共用该预算；不会强制中断已进入 run 的任务。
     */
    public long getRemainingWaitMillis() {
        return Math.max(0, waitTimeoutMillis - (SystemClock.elapsedRealtime() - startTime));
    }

    /**
     * 把当前任务的成功或失败通知直接后继，不负责修改当前任务结果。
     * 由 finishTask 在结果发布后调用；业务代码不应自行重复调用以免提前释放依赖。
     */
    public void setNotifyChildren(AppStartTask task) {
        List<Class<? extends AppStartTask>> dependentClasses = children.get(task.getClass());
        if (dependentClasses != null) {
            for (Class<? extends AppStartTask> dependent : dependentClasses) {
                tasks.get(dependent).notifyDependency(task.getFailure());
            }
        }
    }

    /**
     * 兼容旧版的成功完成入口。正常调度由 Runnable 自动收尾，业务代码无需调用。
     */
    public void markAppStartTaskFinish(AppStartTask task) {
        finishTask(task, null);
    }

    /**
     * 幂等发布任务结果、通知后继，并释放该任务在全局等待锁中的计数。
     * 提交失败与执行结束共用此入口；重复通知不会重复扣减全局计数。
     *
     * @param task    已注册并完成依赖准备的任务
     * @param failure null 表示成功，非 null 为执行、提交或依赖等待失败原因
     */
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

    /**
     * 等待被标记为 needWait 的后台任务进入终态，最多等待剩余共享预算。
     * 失败或跳过也属于完成，因此正常返回不等于全部成功，应结合任务结果查询。
     * 中断时保留线程中断标记并返回；超时不会取消仍在运行的任务。
     */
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

    /**
     * 查询最近一次未被中断的 await 是否因预算耗尽返回；不代表任何任务的成功状态。
     */
    public boolean isWaitTimedOut() {
        return waitTimedOut;
    }
}
