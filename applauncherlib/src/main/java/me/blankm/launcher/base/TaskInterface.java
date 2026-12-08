package me.blankm.launcher.base;

import android.os.Process;


import me.blankm.launcher.task.AppStartTask;

import java.util.List;
import java.util.concurrent.Executor;

import androidx.annotation.IntRange;


/**
 * 启动任务的调度策略契约，描述优先级、执行器、前置依赖和启动等待要求。
 * <p>
 * Copyright (C), 1999-2025
 * <p>
 *
 * @author qfmeng6@163.com
 * @date 2025/12/27 13:32
 * <p>
 * <p>
 * @version:
 * @revise:
 */
public interface TaskInterface {
    /**
     * 后台工作线程的系统优先级，数值越小优先级越高；不用于拓扑排序。
     */
    @IntRange(from = Process.THREAD_PRIORITY_FOREGROUND, to = Process.THREAD_PRIORITY_LOWEST)
    int priority();

    /**
     * 后台任务的执行器；主线程任务不通过此执行器分发。
     */
    Executor runOnExecutor();

    /**
     * 直接前置任务的具体 Class；全部成功后才能执行本任务，null 代表无依赖。
     */
    List<Class<? extends AppStartTask>> getDependsTaskList();

    /**
     * 是否计入调度器 await 的后台等待集合；等待受共享预算限制，主线程任务不计入。
     */
    boolean needWait();


}
