package me.blankm.launcher.util;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;

import java.util.List;

/**
 * 根据进程列表、包名和当前 PID 判断是否位于应用默认主进程。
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
public class ProcessUtil {
    //是否在主进程
    /**
     * 仅当查询到的进程名等于应用包名时返回 true；进程信息不可用时返回 false。
     */
    public static boolean isMainProcess(Context context){
        return context.getPackageName().equals(getProcessName(context));
    }
    /**
     * 返回当前 PID 对应的默认主进程名称。
     * <p>此实现额外要求进程名等于包名，因此子进程（如 :multi_dex）返回 null，
     * 并非通用的任意进程名查询器。进程列表为空或没有匹配项也返回 null。
     */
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
