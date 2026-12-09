package me.blankm.launcher.model;

import java.util.concurrent.TimeUnit;

import me.blankm.launcher.task.AppStartTask;

/**
 * 任务耗时的不可变快照，使用单调时钟纳秒计量。三个阶段相加等于总耗时：
 * 等待前置、就绪后等待线程/主线程顺序、进入执行包装后到收尾。
 * 未结束的任务以查询时刻为截止点；未就绪就失败的任务只计依赖等待。
 */
public final class TaskExecutionStats {
    private final Class<? extends AppStartTask> taskClass;
    private final long dependencyWaitNanos;
    private final long queueWaitNanos;
    private final long executionNanos;
    private final boolean finished;
    private final boolean successful;

    public TaskExecutionStats(Class<? extends AppStartTask> taskClass, long dependencyWaitNanos,
            long queueWaitNanos, long executionNanos, boolean finished, boolean successful) {
        this.taskClass = taskClass;
        this.dependencyWaitNanos = dependencyWaitNanos;
        this.queueWaitNanos = queueWaitNanos;
        this.executionNanos = executionNanos;
        this.finished = finished;
        this.successful = successful;
    }

    public Class<? extends AppStartTask> getTaskClass() { return taskClass; }
    public long getDependencyWaitNanos() { return dependencyWaitNanos; }
    public long getQueueWaitNanos() { return queueWaitNanos; }
    public long getExecutionNanos() { return executionNanos; }
    public long getTotalNanos() { return dependencyWaitNanos + queueWaitNanos + executionNanos; }
    public long getDependencyWaitMillis() { return TimeUnit.NANOSECONDS.toMillis(dependencyWaitNanos); }
    public long getQueueWaitMillis() { return TimeUnit.NANOSECONDS.toMillis(queueWaitNanos); }
    public long getExecutionMillis() { return TimeUnit.NANOSECONDS.toMillis(executionNanos); }
    public long getTotalMillis() { return TimeUnit.NANOSECONDS.toMillis(getTotalNanos()); }
    public boolean isFinished() { return finished; }
    public boolean isSuccessful() { return successful; }
}
