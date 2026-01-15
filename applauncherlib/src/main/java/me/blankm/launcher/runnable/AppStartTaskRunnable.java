package me.blankm.launcher.runnable;

import android.os.Process;

import me.blankm.launcher.task.AppStartTask;
import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;

/**
 * Copyright (C), 1999-2025
 * <p>
 * @author qfmeng6@163.com
 * @date 2025/12/27 13:36
 * <p>
 * @description:
 * <p>
 * @version:
 * @revise:
 *
 */
public class AppStartTaskRunnable implements Runnable {
    private final AppStartTask appStartTask;
    private final AppStartTaskDispatcher appStartTaskDispatcher;

    public AppStartTaskRunnable(AppStartTask appStartTask, AppStartTaskDispatcher appStartTaskDispatcher) {
        this.appStartTask = appStartTask;
        this.appStartTaskDispatcher = appStartTaskDispatcher;
    }

    @Override
    public void run() {
        Process.setThreadPriority(appStartTask.priority());
        appStartTask.waitToNotify();
        appStartTask.run();
        appStartTaskDispatcher.setNotifyChildren(appStartTask);
        appStartTaskDispatcher.markAppStartTaskFinish(appStartTask);
    }
}
