package me.blankm.launcher.util;

import android.util.Log;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;

/**
 * Copyright (C), 1999-2025
 * <p>
 * @author qfmeng6@163.com
 * @date 2025/12/27 13:37
 * <p>
 * @description:
 * <p>
 * @version:
 * @revise:
 *
 */
public class AppStartTaskLogUtil {
    private static final String TAG="AppStartTask: ";
    public static void showLog(String log, Throwable failure) {
        if (failure == null) {
            Log.d(TAG, log);
        } else {
            Log.e(TAG, log, failure);
        }
    }
    public static void showLog(String log){
        if (AppStartTaskDispatcher.getInstance().isShowLog()){
            Log.e(TAG,log);
        }
    }
}
