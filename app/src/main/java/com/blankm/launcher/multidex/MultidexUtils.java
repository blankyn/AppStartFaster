package com.blankm.launcher.multidex;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.util.Log;


import com.blankm.launcher.ui.MainActivity;
import com.blankm.launcher.ui.loadmultidex.LoadMultiDexActivity;
import com.blankm.launcher.ui.splash.SplashActivity;

import java.io.File;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import androidx.multidex.MultiDex;

/**
 * 旧版多 dex 启动演示工具，与 applauncherlib 的任务调度逻辑相互独立。
 * 通过缓存目录中的标记文件协调主进程和 :multi_dex 子进程，子进程安装结束后删除标记。
 * 主进程等待标记消失后仍需调用 MultiDex.install，因为两个进程各有自己的 ClassLoader。
 */
public class MultidexUtils {
    private static final String TAG="MultidexUtils";
    //是否在主进程
    /**
     * 判断当前 PID 是否为包名对应的主进程；无法查询时返回 false。
     */
    public static boolean isMainProcess(Context context){
        return context.getPackageName().equals(getProcessName(context));
    }
    /**
     * 从系统进程列表匹配包名和当前 PID；子进程名称不等于包名，因而返回 null。
     */
    public static String getProcessName(Context context){
        ActivityManager activityManager = (ActivityManager) context
                .getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> appProcesses = activityManager
                .getRunningAppProcesses();

        int myPid = Process.myPid();

        if(appProcesses == null || appProcesses.size() == 0){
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
    /**
     * 读取当前虚拟机版本字符串，并复用版本解析方法判断其原生多 dex 能力。
     */
    public static boolean isVMMultidexCapable(){
        return isVMMultidexCapable(System.getProperty("java.vm.version"));
    }
    // 沿用 MultiDex 的虚拟机版本判断规则；按 java.vm.version 判断，不直接比较系统 API 级别。
    /**
     * 解析 major.minor[.patch] 版本；大于 2 或 2.1 及以上视为具备原生多 dex 能力。
     * 无法解析或字符串为空时按不支持处理。
     */
    public static boolean isVMMultidexCapable(String versionString) {
        boolean isMultidexCapable = false;
        if (versionString != null) {
            Matcher matcher = Pattern.compile("(\\d+)\\.(\\d+)(\\.\\d+)?").matcher(versionString);
            if (matcher.matches()) {
                try {
                    int major = Integer.parseInt(matcher.group(1));
                    int minor = Integer.parseInt(matcher.group(2));
                    isMultidexCapable = major > 2 || major == 2 && minor >= 1;
                } catch (NumberFormatException var5) {
                }
            }
        }
        Log.i("MultiDex", "VM with version " + versionString + (isMultidexCapable ? " has multidex support" : " does not have multidex support"));
        return isMultidexCapable;
    }

    /**
     * 创建标记、拉起独立加载页面、等待缓存准备，然后为当前主进程安装 dex。
     * 调用发生在主进程早期初始化期间，加载页面需在清单中配置为独立进程。
     */
    public static void loadMultiDex(Context context) {
        newTempFile(context); //创建临时文件
        //启动另一个进程去加载MultiDex
        Intent intent = new Intent(context, LoadMultiDexActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        //检查MultiDex是否安装完（安装完会删除临时文件）
        checkUntilLoadDexSuccess(context);
        //另一个进程以及加载 MultiDex，有缓存了，所以主进程再加载就很快了。
        //为什么主进程要再加载，因为每个进程都有一个ClassLoader
        long startTime = System.currentTimeMillis();
        MultiDex.install(context);
        Log.d(TAG, "第二次 MultiDex.install 结束，耗时: " + (System.currentTimeMillis() - startTime));
        preNewActivity();
    }
    //创建一个临时文件，MultiDex install 成功后删除
    /**
     * 在应用缓存目录创建 load_dex.tmp，作为两个进程共享的未完成标记。
     * 现有文件会直接复用；创建异常仅打印日志，调用者不会收到成功/失败返回值。
     */
    public static void newTempFile(Context context) {
        try {
            File file = new File(context.getCacheDir().getAbsolutePath(), "load_dex.tmp");
            if (!file.exists()) {
                Log.d(TAG, "newTempFile: ");
                file.createNewFile();
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }
    /**
     * 轮询加载标记，直到子进程删除文件或等待次数超过 400。
     * 每轮睡眠 100 毫秒，总等待约 40 秒；返回不代表一定安装成功，随后仍会尝试安装。
     * 此方法是同步阻塞的演示流程，不能作为普通界面异步加载接口。
     * @param context 用于定位两个进程共享的应用缓存目录
     */
    public static void checkUntilLoadDexSuccess(Context context) {
        File file = new File(context.getCacheDir().getAbsolutePath(), "load_dex.tmp");
        int i = 0;
        int waitTime = 100; //睡眠时间
        try {
            Log.d(TAG, "checkUntilLoadDexSuccess: >>> ");
            while (file.exists()) {
                Thread.sleep(waitTime);
                i++;
                Log.d(TAG, "checkUntilLoadDexSuccess: sleep count = " + i);
                if (i > 400) {
                    Log.d(TAG, "checkUntilLoadDexSuccess: 超时，等待时间： " + (waitTime * i));
                    break;
                }
            }
            Log.d(TAG, "checkUntilLoadDexSuccess: 轮循结束，等待时间 " +(waitTime * i));

        }catch (Exception e){
            e.printStackTrace();
        }

    }

    /**
     * 演示提前构造 Activity 对象的耗时；实际页面生命周期仍必须由 Android 框架管理。
     */
    public static void preNewActivity() {
        long startTime = System.currentTimeMillis();
        // 这里只执行 Java 对象构造，不会创建窗口、触发 onCreate 或完成 Android 组件启动。
        SplashActivity splashActivity = new SplashActivity();
        MainActivity mainActivity = new MainActivity();
        Log.d(TAG, "preNewActivity 耗时: " + (System.currentTimeMillis() - startTime));
    }
}

