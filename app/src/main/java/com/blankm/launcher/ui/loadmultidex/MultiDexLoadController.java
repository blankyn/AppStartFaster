package com.blankm.launcher.ui.loadmultidex;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import androidx.multidex.MultiDex;

/**
 * 辅助进程内共享的安装控制器，每轮请求合并为一次安装。工作线程不持有 Activity Context。
 * 页面可在前台订阅、停止时解绑；配置变化不会重新安装，安装不依赖页面存活而取消。
 * 工作线程完成标记清理后，由主线程发布对应请求的终态；新请求可重试，页面重建复用结果。
 */
class MultiDexLoadController {
    enum State { IDLE, RUNNING, SUCCEEDED, FAILED }

    interface Installer {
        void install(Context context) throws Exception;
    }

    interface Listener {
        void onStateChanged(State state, Throwable failure);
    }

    private static final String TAG = "MultiDexLoad";
    private static final class Holder {
        static final MultiDexLoadController INSTANCE = new MultiDexLoadController(createExecutor(),
                new Installer() {
                    @Override public void install(Context context) { MultiDex.install(context); }
                });
    }

    static MultiDexLoadController getInstance() { return Holder.INSTANCE; }

    private final java.util.concurrent.Executor executor;
    private final Installer installer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    private State state = State.IDLE;
    private Throwable failure;
    // 每轮请求递增，防止迟到的旧回调结束新任务或删除新请求的标记。
    private long generation;
    // 只保护工作完成与下一轮请求的交接，不在安装期间持锁。
    private final Object completionLock = new Object();
    private boolean workFinished;

    MultiDexLoadController(java.util.concurrent.Executor executor, Installer installer) {
        this.executor = executor;
        this.installer = installer;
    }

    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(1), new ThreadFactory() {
                    @Override public Thread newThread(Runnable runnable) {
                        return new Thread(runnable, "demo-multidex");
                    }
                }, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** 所有状态和订阅操作限制在主线程，回调也在该线程串行执行。 */
    private void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("MultiDex controller must be used on the main thread");
        }
    }

    void addListener(Listener listener) {
        requireMainThread();
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
        listener.onStateChanged(state, failure);
    }

    void removeListener(Listener listener) {
        requireMainThread();
        listeners.remove(listener);
    }

    /** 发起新请求；已有运行中的安装时合并，上一轮结束后可重新执行。 */
    void start(Context context) {
        start(context, true);
    }

    /** 页面重建传 false：有当前任务或结果就复用，进程重建后 IDLE 仍会正常安装。 */
    void start(Context context, boolean newRequest) {
        requireMainThread();
        if (context == null || context.getApplicationContext() == null) {
            throw new IllegalArgumentException("Application Context is required");
        }
        final Context application = context.getApplicationContext();
        final long request;
        synchronized (completionLock) {
            if (state == State.RUNNING && (!newRequest || !workFinished)) { return; }
            if (state != State.IDLE && !newRequest) { return; }
            // 工作线程已清理标记但主线程回调尚未消费时，新请求也必须获得独立代号。
            request = ++generation;
            workFinished = false;
        }
        failure = null;
        state = State.RUNNING;
        publish();
        try {
            executor.execute(new Runnable() {
                @Override public void run() {
                    Throwable problem = null;
                    try {
                        installer.install(application);
                    } catch (Throwable error) {
                        problem = error;
                        if (error instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                    } finally {
                        final Throwable result = finishWork(application, request, problem);
                        mainHandler.post(new Runnable() {
                            @Override public void run() { complete(request, result); }
                        });
                    }
                    if (problem instanceof Error) {
                        // 标记已经清理，即使严重错误终止进程也不会遗留主进程的等待文件。
                        throw (Error) problem;
                    }
                }
            });
        } catch (Throwable error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            complete(request, finishWork(application, request, error));
            if (error instanceof Error) { throw (Error) error; }
        }
    }

    /** 正常安装在工作线程清理文件；提交失败时由提交线程做相同收尾。 */
    private Throwable finishWork(Context application, long request, Throwable problem) {
        synchronized (completionLock) {
            if (request != generation || workFinished) { return problem; }
            Throwable result = releaseMarker(application, problem);
            workFinished = true;
            return result;
        }
    }

    /** 标记表示辅助准备尚未结束；失败也释放标记，让主进程直接尝试自己的安装。 */
    private Throwable releaseMarker(Context application, Throwable problem) {
        try {
            File marker = new File(application.getCacheDir(), "load_dex.tmp");
            if (marker.exists() && !marker.delete() && problem == null) {
                return new IOException("Cannot delete MultiDex loading marker");
            }
        } catch (RuntimeException error) {
            if (problem == null) { return error; }
        }
        return problem;
    }

    private void complete(long request, Throwable problem) {
        requireMainThread();
        if (request != generation || state != State.RUNNING) { return; }
        failure = problem;
        state = failure == null ? State.SUCCEEDED : State.FAILED;
        if (failure != null) { Log.e(TAG, "MultiDex preparation failed", failure); }
        publish();
    }

    private void publish() {
        final long publishedGeneration = generation;
        final State publishedState = state;
        final Throwable publishedFailure = failure;
        for (Listener listener : new ArrayList<>(listeners)) {
            // 监听者可能在收到终态后同步发起新请求，此时不能再发布上一轮快照。
            if (publishedGeneration != generation) { break; }
            if (listeners.contains(listener)) {
                listener.onStateChanged(publishedState, publishedFailure);
            }
        }
    }
}
