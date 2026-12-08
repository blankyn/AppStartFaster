package me.blankm.launcher.executor;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 进程级共享执行器，提供 CPU 定容池和 IO 缓存池；调度器不负责关闭这些共享池。
 * <p>
 * Copyright (C), 1999-2025
 * <p>
 *
 * @author qfmeng6@163.com
 * @date 2025/12/27 13:36
 * <p>
 * <p>
 * @version:
 * @revise:
 */
public class TaskExecutorManager {

    private static volatile TaskExecutorManager sTaskExecutorManager;
    //CPU 密集型任务的线程池
    private ThreadPoolExecutor mCPUThreadPoolExecutor;
    // IO 密集型任务的线程池
    private ExecutorService mIOThreadPoolExecutor;
    //CPU 核数
    private static final int CPU_COUNT = Runtime.getRuntime().availableProcessors();
    // CPU 并发限制在 2 到 5 之间；CPU 数量较少时仍保留至少 2 个工作线程。
    private static final int CORE_POOL_SIZE = Math.max(2, Math.min(CPU_COUNT - 1, 5));
    //线程池线程数的最大值
    private static final int MAXIMUM_POOL_SIZE = CORE_POOL_SIZE;
    //线程空置回收时间
    private static final int KEEP_ALIVE_SECONDS = 5;
    // 默认无界队列：CPU 池达到并发上限后排队，而不是继续增加线程。
    private final BlockingQueue<Runnable> mPoolWorkQueue = new LinkedBlockingQueue<>();
    // 拒绝时创建新的缓存池执行任务。无界队列在普通负载下通常不会因容量触发拒绝，
    // 但线程池关闭等状态仍会触发；当前回退策略没有区分这些原因。
    private final RejectedExecutionHandler mHandler = new RejectedExecutionHandler() {
        @Override
        public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
            Executors.newCachedThreadPool().execute(r);
        }
    };

    /**
     * 双重检查创建共享线程池管理器，volatile 保证其内部线程池完成初始化后再发布。
     */
    public static TaskExecutorManager getInstance() {
        if (sTaskExecutorManager == null) {
            synchronized (TaskExecutorManager.class) {
                if (sTaskExecutorManager == null) {
                    sTaskExecutorManager = new TaskExecutorManager();
                }
            }
        }
        return sTaskExecutorManager;
    }

    // 创建共享池；CPU 池允许核心线程空闲回收，IO 池按需创建并复用线程。
    private TaskExecutorManager() {
        mCPUThreadPoolExecutor = new ThreadPoolExecutor(
                CORE_POOL_SIZE, MAXIMUM_POOL_SIZE, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                mPoolWorkQueue, Executors.defaultThreadFactory(), mHandler);
        mCPUThreadPoolExecutor.allowCoreThreadTimeOut(true);
        mIOThreadPoolExecutor = Executors.newCachedThreadPool(Executors.defaultThreadFactory());
    }

    /**
     * 获取定容 CPU 池。适合持续计算的初始化，限制并发以减少与 UI 线程争抢时间片。
     */
    public ThreadPoolExecutor getCPUThreadPoolExecutor() {
        return mCPUThreadPoolExecutor;
    }

    /**
     * 获取 IO 缓存池。适合较多阻塞等待的初始化；无固定并发上限，任务数量应由业务控制。
     */
    public ExecutorService getIOThreadPoolExecutor() {
        return mIOThreadPoolExecutor;
    }
}
