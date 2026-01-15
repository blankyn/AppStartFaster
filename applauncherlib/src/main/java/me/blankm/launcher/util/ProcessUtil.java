package me.blankm.launcher.util;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;

import java.util.List;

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
public class ProcessUtil {
    //是否在主进程
    public static boolean isMainProcess(Context context){
        return context.getPackageName().equals(getProcessName(context));
    }
    public static String getProcessName(Context context){
        ActivityManager activityManager = (ActivityManager) context
                .getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> appProcesses = activityManager
                .getRunningAppProcesses();

        int myPid = Process.myPid();

        if(appProcesses == null || appProcesses.isEmpty()){
            return null;
        }

        for (ActivityManager.RunningAppProcessInfo appProcess : appProcesses) {
            if (appProcess.processName.equals(context.getPackageName())) {
                if (appProcess.pid == myPid){
                    return appProcess.processName;
                }
            }
        }
        return null;
    }
}
