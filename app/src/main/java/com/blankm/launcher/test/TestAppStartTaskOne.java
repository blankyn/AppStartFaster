package com.blankm.launcher.test;

import android.app.Application;
import android.util.Log;



import java.util.List;

import me.blankm.launcher.task.AppStartTask;

/**
 * 启动任务 One 的演示实现。无前置依赖，在主线程执行，是其余示例任务依赖链的起点。
 * run 中的 300 毫秒睡眠只模拟耗时，不代表实际 CPU 负载；所有后台示例默认不计入 await。
 */
public class TestAppStartTaskOne extends AppStartTask {

    /**
     * 传入 Application 供真实业务初始化使用；本示例仅模拟耗时。
     */
    public TestAppStartTaskOne(Application application) {
        super(application);
    }

    /**
     * 模拟同步初始化；只有本方法返回后，调度器才会通知依赖此任务的后继。
     */
    @Override
    public void run() {
        // 记录包含睡眠的墙钟耗时，方便从日志对照依赖顺序和并行分支。
        long start = System.currentTimeMillis();
        try {
            Thread.sleep(300);
        }catch (Exception e){
        }
        Log.i("Task:","TestAppStartTaskOne执行耗时: "+(System.currentTimeMillis()-start));
    }

    /**
     * 声明前置任务类型，依赖必须注册到同一调度器；返回顺序不决定前置完成顺序。
     */
    @Override
    public List<Class<? extends AppStartTask>> getDependsTaskList() {
        return null;
    }

    /**
     * 选择当前示例的执行线程；主线程任务随 start 同步完成，后台任务由执行器调度。
     */
    @Override
    public boolean isRunOnMainThread() {
        return true;
    }


}
