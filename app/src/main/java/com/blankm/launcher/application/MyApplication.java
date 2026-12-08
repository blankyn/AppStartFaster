package com.blankm.launcher.application;

import android.app.Application;
import android.content.Context;

import com.blankm.launcher.multidex.MultidexUtils;
import com.blankm.launcher.test.TestAppStartTaskFive;
import com.blankm.launcher.test.TestAppStartTaskFour;
import com.blankm.launcher.test.TestAppStartTaskOne;
import com.blankm.launcher.test.TestAppStartTaskThree;
import com.blankm.launcher.test.TestAppStartTaskTwo;

import me.blankm.launcher.dispatcher.AppStartTaskDispatcher;


/**
 * Demo 的应用入口，连接旧版 MultiDex 加载演示和启动任务调度演示。
 * attachBaseContext 早于 onCreate，用于按虚拟机能力选择 dex 加载路径；
 * onCreate 仅在默认主进程注册初始化任务，避免子进程重复执行业务初始化。
 */
public class MyApplication extends Application {
    /**
     * 启动五个具有依赖关系的模拟任务，打开日志便于观察实际提交与完成顺序。
     */
    @Override
    public void onCreate() {
        super.onCreate();
        if (MultidexUtils.isMainProcess(this)){
        // 故意打乱注册顺序以演示拓扑排序；后台任务默认 needWait=false，await 不等待它们全部完成。
        AppStartTaskDispatcher.getInstance()
                .setContext(this)
                .setShowLog(true)
                .setAllTaskWaitTimeOut(1000)
                .addAppStartTask(new TestAppStartTaskTwo(this))
                .addAppStartTask(new TestAppStartTaskFour(this))
                .addAppStartTask(new TestAppStartTaskFive(this))
                .addAppStartTask(new TestAppStartTaskThree(this))
                .addAppStartTask(new TestAppStartTaskOne(this))
                .start()
                .await();
        }
    }

    /**
     * 在应用创建初期选择 dex 路径；当前演示的备用分支仅构造 Activity 对象进行预热。
     */
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        boolean isMainProcess = MultidexUtils.isMainProcess(base);
        // 虚拟机不具备原生多 dex 能力时，由独立进程提前准备缓存，再由主进程安装。
        if (isMainProcess && !MultidexUtils.isVMMultidexCapable()){
            MultidexUtils.loadMultiDex(base);
        }else {
            MultidexUtils.preNewActivity();
        }
    }
}
