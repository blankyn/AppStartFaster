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
 * 可声明依赖关系的启动任务基类，每个实例只能由调度器启动一次。
 * <p>子类实现 run 与 isRunOnMainThread，其余策略可按需覆盖。构造阶段不读取子类配置，
 * 依赖快照和等待锁由调度器在构造完成后建立。任务结果通过 volatile 字段跨线程发布。
 */
public abstract class AppStartTask implements TaskInterface {
    protected Application application;
    // 只在图校验后初始化；每个前置成功释放一次，任一前置失败则提前释放全部等待。
    private CountDownLatch dependencies;
    // 首次读取后复制并冻结，确保排序所用依赖与运行时锁计数一致。
    private List<Class<? extends AppStartTask>> dependencySnapshot;
    // 前置失败和本任务失败分别记录，以便保留依赖异常链。
    private volatile Throwable dependencyFailure;
    private volatile Throwable failure;
    private volatile boolean finished;

    /**
     * 保存业务初始化所需的 Application；此处不调用任何子类可覆盖的方法。
     */
    public AppStartTask(Application application) {
        this.application = application;
    }

    /**
     * 首次调度时读取一次子类依赖并冻结；必须在子类构造完成后调用。
     * 返回不可修改的副本，调用方之后修改原列表不会改变已经建立的图。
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
     * 图校验完成后由调度器建立依赖计数锁。
     * @param count 快照中的前置任务数，无依赖时为 0
     * @throws IllegalStateException 同一任务实例已经准备或运行过
     */
    public final synchronized void prepareDependencies(int count) {
        if (dependencies != null) {
            throw new IllegalStateException("Task instances cannot be reused: " + getClass().getName());
        }
        dependencies = new CountDownLatch(count);
    }

    /**
     * 在给定预算内等待所有前置成功。
     * @param timeoutMillis 剩余等待毫秒数，0 表示仅检查当前状态
     * @return 所有前置已完成时为 true，仅因超时返回时为 false
     * @throws InterruptedException 等待线程被中断，由上层决定终止并恢复标记
     * @throws IllegalStateException 未准备依赖或任一前置失败；失败原因作为 cause 保留
     */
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
     * 保留旧接口的无限预算等待入口，正常调度使用带超时的 awaitDependencies。
     * 被中断后恢复标记并抛出异常，防止调用方把中断误当成依赖完成。
     */
    public void waitToNotify() {
        try {
            awaitDependencies(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dependency wait interrupted", e);
        }
    }

    /**
     * 兼容旧接口的前置成功通知；正常使用由调度器按依赖边调用。
     */
    public void Notify() {
        notifyDependency(null);
    }

    /**
     * 通知一个前置任务的结果。成功递减依赖计数；失败记录首个原因并唤醒等待者。
     * @param cause 前置失败原因，null 表示该前置成功
     */
    public final synchronized void notifyDependency(Throwable cause) {
        if (cause != null) {
            if (dependencyFailure == null) {
                dependencyFailure = cause;
            }
            // 前置一旦失败，继续等其余前置没有意义；先发布原因，再释放锁让等待者跳过执行。
            while (dependencies.getCount() > 0) {
                dependencies.countDown();
            }
        } else {
            dependencies.countDown();
        }
    }

    /**
     * 原子发布终态。首次完成返回 true，重复收尾返回 false 并保留最初结果。
     * 先写入失败原因再写 volatile 完成标记，保证读到完成的线程也能读取结果。
     * @param cause null 为成功，否则为本任务或依赖链的失败原因
     */
    public final synchronized boolean finish(Throwable cause) {
        if (finished) {
            return false;
        }
        failure = cause;
        finished = true;
        return true;
    }

    /**
     * 返回是否已发布终态，成功、失败和依赖跳过均可能完成。
     */
    public final boolean isFinished() {
        return finished;
    }

    /**
     * 仅在任务已结束且没有失败原因时返回 true；尚未运行也返回 false。
     */
    public final boolean isSuccessful() {
        return finished && failure == null;
    }

    /**
     * 返回已记录的失败原因；null 也可能表示尚未结束，应结合 isFinished 判断。
     */
    public final Throwable getFailure() {
        return failure;
    }

    /**
     * 默认以后台线程优先级运行；数值不是任务排序权重，主线程任务不应用此设置。
     */
    @Override
    public int priority() {
        return Process.THREAD_PRIORITY_BACKGROUND;
    }

    /**
     * 实际初始化逻辑。应同步完成自己代表的工作，返回后调度器即通知后继。
     * 若内部另开异步操作，调度器不会自动等待这些操作；主线程实现应保持简短。
     */
    public abstract void run();

    /**
     * 默认使用 IO 定容线程池；CPU 密集任务可覆盖为 CPU 池。
     * 就绪后才查询执行器，可能由前置任务的完成线程调用；实现应线程安全且避免 UI 操作。
     */
    @Override
    public Executor runOnExecutor() {
        return TaskExecutorManager.getInstance().getIOThreadPoolExecutor();
    }

    /**
     * 返回直接前置的具体任务类型，默认无依赖。所有前置必须一并注册且不能重复。
     */
    @Override
    public List<Class<? extends AppStartTask>> getDependsTaskList() {
        return null;
    }

    /**
     * 默认不计入全局 await。即使不等待本任务，后继仍必须等待本任务成功。
     */
    @Override
    public boolean needWait() {
        return false;
    }

    /**
     * 声明是否由 start 在 UI 线程同步运行；false 时由 runOnExecutor 提交执行。
     */
    public abstract boolean isRunOnMainThread();
}
