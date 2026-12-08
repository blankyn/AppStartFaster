package me.blankm.launcher.executor;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程级共享启动线程池。CPU 与 IO 池均限制线程数和排队数量，空闲线程可以回收。
 * <p>拒绝时直接抛出 RejectedExecutionException，由调度器记录失败并通知后继；
 * 不使用 CallerRunsPolicy，避免在提交任务的 UI 线程执行后台初始化或等待依赖。
 * 调度器不关闭共享池，业务也不应在任务执行期间关闭它们。
 */
public class TaskExecutorManager {
    private static final int CPU_COUNT = Runtime.getRuntime().availableProcessors();
    private static final int CPU_THREADS = Math.max(2, Math.min(CPU_COUNT - 1, 5));
    private static final int IO_THREADS = Math.max(4, Math.min(CPU_COUNT * 2 + 1, 16));
    private static final int QUEUE_CAPACITY = 128;
    private static final int KEEP_ALIVE_SECONDS = 5;
    private static volatile TaskExecutorManager instance;

    private final ThreadPoolExecutor cpuExecutor;
    private final ThreadPoolExecutor ioExecutor;

    public static TaskExecutorManager getInstance() {
        if (instance == null) {
            synchronized (TaskExecutorManager.class) {
                if (instance == null) {
                    instance = new TaskExecutorManager();
                }
            }
        }
        return instance;
    }

    private TaskExecutorManager() {
        this(CPU_THREADS, IO_THREADS, QUEUE_CAPACITY);
    }

    /** 包内可配置构造用于隔离测试，不允许测试关闭进程共享实例。 */
    TaskExecutorManager(int cpuThreads, int ioThreads, int queueCapacity) {
        cpuExecutor = createPool(cpuThreads, queueCapacity, "app-start-cpu-");
        ioExecutor = createPool(ioThreads, queueCapacity, "app-start-io-");
    }

    private static ThreadPoolExecutor createPool(int threads, int capacity, final String prefix) {
        final ThreadFactory defaults = Executors.defaultThreadFactory();
        final AtomicInteger sequence = new AtomicInteger();
        ThreadFactory namedFactory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = defaults.newThread(runnable);
                thread.setName(prefix + sequence.incrementAndGet());
                return thread;
            }
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads,
                KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(capacity),
                namedFactory, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** 获取 CPU 定容池；所有任务仍应按依赖拓扑顺序提交。 */
    public ThreadPoolExecutor getCPUThreadPoolExecutor() {
        return cpuExecutor;
    }

    /** 获取 IO 定容池；队列已满或线程池关闭时明确拒绝，不创建额外工作线程。 */
    public ExecutorService getIOThreadPoolExecutor() {
        return ioExecutor;
    }
}
