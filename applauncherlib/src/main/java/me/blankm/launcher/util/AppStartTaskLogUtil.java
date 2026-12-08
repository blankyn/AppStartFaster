package me.blankm.launcher.util;

import android.util.Log;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;

/**
 * 启动诊断日志适配器；支持带失败堆栈的调度日志及旧单例日志入口。
 * <p>
 * Copyright (C), 1999-2025
 * <p>
 * @author qfmeng6@163.com
 * @date 2025/12/27 13:37
 * <p>
 * <p>
 * @version:
 * @revise:
 *
 */
public class AppStartTaskLogUtil {
    private static final String TAG="AppStartTask: ";
    /**
     * 输出普通调度信息或异常堆栈。调用方负责检查自己的日志开关，避免独立调度器依赖单例配置。
     */
    public static void showLog(String log, Throwable failure) {
        if (failure == null) {
            Log.d(TAG, log);
        } else {
            Log.e(TAG, log, failure);
        }
    }
    /**
     * 兼容旧版的单例日志入口，只有全局单例开启日志时输出。
     */
    public static void showLog(String log){
        if (AppStartTaskDispatcher.getInstance().isShowLog()){
            Log.e(TAG,log);
        }
    }
}
