package me.blankm.launcher.runnable;

import android.os.Looper;
import android.os.Process;

import java.util.concurrent.TimeoutException;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;
import me.blankm.launcher.task.AppStartTask;

/**
 * 单个任务的执行包装：等待依赖、设置后台优先级、运行任务并统一收尾。
 * <p>实际执行线程由调用者或 Executor 决定，因此通过 Looper 判断当前是否为 UI 线程。
 * 普通异常记录为失败；严重 Error 在 finally 发布失败结果后继续抛出。
 */
public class AppStartTaskRunnable implements Runnable {
    private final AppStartTask task;
    private final AppStartTaskDispatcher dispatcher;

    /**
     * 绑定已准备好依赖锁的任务及所属调度器；构造期间不执行任务。
     */
    public AppStartTaskRunnable(AppStartTask task, AppStartTaskDispatcher dispatcher) {
        this.task = task;
        this.dispatcher = dispatcher;
    }

    /**
     * 等待全部前置成功后执行一次任务；中断与超时都会记录失败并阻止后继执行。
     */
    @Override
    public void run() {
        boolean background = Looper.myLooper() != Looper.getMainLooper();
        // 线程池会复用工作线程，必须记录并恢复原始优先级；主线程全程不修改。
        int originalPriority = Process.getThreadPriority(Process.myTid());
        Throwable failure = null;
        try {
            // 依赖超时或失败时不进入 run，避免读取尚未初始化或初始化失败的资源。
            if (!task.awaitDependencies(dispatcher.getRemainingWaitMillis())) {
                throw new TimeoutException("Dependency wait timed out: " + task.getClass().getName());
            }
            // 就绪调度的后台任务在这里不会阻塞；主线程任务仍使用依赖锁维持同步 start 语义。
            if (!dispatcher.onExecutionStart(task)) { return; }
            if (background) {
                Process.setThreadPriority(task.priority());
            }
            task.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = e;
        } catch (Error e) {
            failure = e;
            throw e;
        } catch (Throwable e) {
            // Kotlin 可从无 throws 声明的 run 抛出受检异常，不能仅捕获 RuntimeException。
            failure = e;
        } finally {
            try {
                if (background) {
                    Process.setThreadPriority(originalPriority);
                }
            } finally {
                // 即使优先级恢复失败，也尝试完成计数和依赖通知；最终结果只发布一次。
                dispatcher.finishTask(task, failure);
            }
        }
    }
}
