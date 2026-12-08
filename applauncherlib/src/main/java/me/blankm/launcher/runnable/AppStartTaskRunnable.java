package me.blankm.launcher.runnable;

import android.os.Looper;
import android.os.Process;

import java.util.concurrent.TimeoutException;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;
import me.blankm.launcher.task.AppStartTask;

public class AppStartTaskRunnable implements Runnable {
    private final AppStartTask task;
    private final AppStartTaskDispatcher dispatcher;

    public AppStartTaskRunnable(AppStartTask task, AppStartTaskDispatcher dispatcher) {
        this.task = task;
        this.dispatcher = dispatcher;
    }

    @Override
    public void run() {
        boolean background = Looper.myLooper() != Looper.getMainLooper();
        int originalPriority = Process.getThreadPriority(Process.myTid());
        Throwable failure = null;
        try {
            if (!task.awaitDependencies(dispatcher.getRemainingWaitMillis())) {
                throw new TimeoutException("Dependency wait timed out: " + task.getClass().getName());
            }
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
            // JVM callers such as Kotlin can throw checked exceptions from run().
            failure = e;
        } finally {
            try {
                if (background) {
                    Process.setThreadPriority(originalPriority);
                }
            } finally {
                dispatcher.finishTask(task, failure);
            }
        }
    }
}
