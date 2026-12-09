# AppStartFaster

[![](https://jitpack.io/v/Blankyn/AppStartFaster.svg)](https://jitpack.io/#Blankyn/AppStartFaster)

**AppStartFaster**：包含两部分，一部分是冷启动任务分发，一部分是Multdex冷启动优化  

**冷启动速度优化分析详解**：[冷启动优化原理分析](Android冷启动优化.md)    

- **启动器**：将初始化任务组织成有向无环图，按依赖关系执行。CPU 密集任务使用 CPU 定容池，阻塞等待较多的任务使用 IO 定容池；两者均有并发上限和有界队列。应结合真实任务的墙钟时间、CPU 时间及首帧表现评估启动收益。
- **Multdex** ：5.0以下开新进程Activity去加载dex，其实就是为了第一时间显示第一个Activity，属于伪优化，其实在加载dex过程中，Multdex先将dex压缩成了zip，然后又解压zip，而他是可以直接去加载dex的，这里多了一个压缩又解压的过程，所以其实真正的优化应该是避免先解压再压缩。

**示例**：Demo中模拟了5个启动任务，且他们的依赖关系为如下所示，每个任务都模拟耗时300ms
<img src="image/demo1.jpeg">
**运行结果**：拿Android Studio的模拟器试的，开启 `setShowLog(true)` 后可在 Android Studio Logcat 中查看日志，如下所示（这个结果的场景是只有主线程的任务是阻塞的，其他任务不阻塞。如需要要保证某个任务阻塞，下文会介绍用法）
<img src="image/demo2.jpg">

# 使用   
* [初步配置](#初步配置)
    * [引入](#引入)
    * [自定义启动任务](#自定义启动任务继承AppStartTask重写关键方法别的方法不用管也不要动为任务调度准备的)
    * [配置任务调度器参数](#配置任务调度器参数即AppStartTaskDispatcher的配置方法)
* [启动任务](#启动任务在Application的oncreate中调用Demo有完整的测试AppStartTask细节请看代码)
* [反馈与建议](#反馈与建议)    
# 初步配置
## 引入
Step 1. Add it in your root build.gradle at the end of repositories：

	allprojects {
		repositories {
			...
			maven { url 'https://jitpack.io' }
		}
	}
Step 2. Add the dependency

	dependencies {
	        implementation 'com.github.Blankyn:AppStartFaster:1.0.0'
            implementation 'androidx.appcompat:appcompat:1.3.1'
	}
 ## 自定义启动任务，继承AppStartTask，重写关键方法，别的方法不用管，也不要动，为任务调度准备的

 ### abstract必须重写的方法
| 方法      |参数或返回值  | 作用  |
| :-------- | :--------| :--: |
| run| void  |  这里写你要执行的任务代码  |
| isRunOnMainThread| 返回boolean  |  是否运行在主线程  |

### 根据实际需求选择重写的方法
| 方法      |参数或返回值  | 作用  |
| :-------- | :--------| :--: |
| getDependsTaskList| 返回 List<Class<? extends AppStartTask>> |  这个方法用于构造图，这里返回当前任务需要依赖的任务，只有依赖任务执行完，当前任务才执行，如果没有，返回null  |
| priority| 返回int  |  这个代表当前线程的优先级，优先级高不一定会优先执行，而是获得cpu时间片的几率会变高，默认返回Process.THREAD_PRIORITY_BACKGROUND |
| runOnExecutor| 返回 Executor |  在isRunOnMainThread返回false的情况下起作用，决定当前任务在哪个线程池执行，需要使用Systrace确定wallTime和cpuTime，占cpuTime多建议的使用cpu线程池：TaskExecutorManager.getInstance().getCPUThreadPoolExecutor() ，默认返回TaskExecutorManager.getInstance().getIOThreadPoolExecutor()  |
| needWait| 返回boolean  |  这个方法决定了你的这个任务是否是需要等待执行完的，需结合启动管理器AppStartTaskDispatcher.await方法使用  |

## 配置任务调度器参数，即AppStartTaskDispatcher的配置方法

| 方法      |参数或返回值  | 作用  |
| :-------- | :--------| :--: |
| setContext| 返回AppStartTaskDispatcher  |  设置Application的context，用于判断是否在主进程，此方法必须先于其他方法调用 |
| setShowLog| 返回AppStartTaskDispatcher |  是否输出日志，需使用者自行控制，默认为false，设为true可以看到任务的执行顺序，执行情况等信息 |
| setAllTaskWaitTimeOut| 返回AppStartTaskDispatcher |  阻塞等待所有非主线程AppStartTask中needWait返回true的任务的保护时间，即最多等待时间，超过这个时间不再阻塞，只在调用了await方法后生效  |
| addAppStartTask| 返回AppStartTaskDispatcher  |  添加任务  |
| start| 返回AppStartTaskDispatcher  |  开始执行任务  |
| await| void |  阻塞等待所有非主线程AppStartTask中needWait返回true的任务  |

# 启动任务，在Application的oncreate中调用，Demo有完整的测试AppStartTask，细节请看代码
## add顺序无所谓，不影响图的关系，注意await()会阻塞等待所有非主线程AppStartTask中needWait返回true的任务，所以需要按需使用，主线程的任务本来就是阻塞的，所以，如果不需要等待非主线程任务的执行，则不用重写AppStartTask的needWait方法，也不用调用AppStartTaskDispatcher.await()方法。
```java
AppStartTaskDispatcher.getInstance()
                .setContext(this)
		.setShowLog(true)
		.setAllTaskWaitTimeOut(5000)
                .addAppStartTask(new TestAppStartTaskTwo())
                .addAppStartTask(new TestAppStartTaskFour())
                .addAppStartTask(new TestAppStartTaskFive())
                .addAppStartTask(new TestAppStartTaskThree())
                .addAppStartTask(new TestAppStartTaskOne())
                .start()
                .await();
```
## 调度与失败处理

- 调度器和任务实例均为一次性使用。重复调用 `start()`，或启动后添加任务、修改 Context/超时，会抛出 `IllegalStateException`。需要独立调度时使用 `AppStartTaskDispatcher.createInstance()`。
- `getDependsTaskList()` 在任务构造完成后首次调度时读取一次并冻结，可以返回子类实例字段。每个依赖都必须注册，重复任务、重复依赖和依赖环会在执行前被拒绝。
- `setAllTaskWaitTimeOut()` 以毫秒设置从 `start()` 开始计算的共享等待预算，默认 10000 毫秒；主线程和后台线程的依赖等待、后续 `await()` 共用该预算。超时会跳过尚未满足依赖的任务，不会中断已经执行的 `run()`。主线程任务自身的 `run()` 仍应保持简短，不能依赖此配置终止阻塞操作。
- 获取执行器、提交任务或任务执行抛出异常（包括 Kotlin 实现抛出的 `IOException` 等受检异常）、依赖失败或等待中断/超时，都会记录失败并阻止后继任务执行。非致命提交异常不会中断后续独立任务的分发；`InterruptedException` 会保留当前线程的中断标记。严重的 `Error` 在记录结果并通知后继后继续抛出，终止当前分发流程。
- 可通过任务的 `isFinished()`、`isSuccessful()`、`getFailure()` 查询结果，通过调度器的 `isWaitTimedOut()` 查询最近一次 `await()` 是否超时。`await()` 超时返回不代表所有任务完成；等待线程被中断时会保留中断标记。
- 主线程任务不修改 UI 线程优先级，后台任务结束时恢复线程原有优先级。`setContext()` 使用 Application Context 查询进程，调度器不保存 Context 引用。

## 线程池与 Demo 生命周期

- 默认 CPU 池并发数为 `max(2, min(CPU核数 - 1, 5))`，IO 池为 `max(4, min(CPU核数 * 2 + 1, 16))`。每个池最多排队 128 个任务，线程空闲 5 秒可回收。
- 队列已满或池已关闭时抛出 `RejectedExecutionException`，调度器记录该任务失败并通知后继，不创建回退线程池，也不在提交者线程执行后台任务。共享线程池不应被业务任务关闭。
- 后台任务仅在前置全部成功后提交，不占用工作线程等待依赖；主线程任务仍在 `start()` 内同步执行。未就绪任务由共享定时器执行依赖超时收尾，即使未调用 `await()` 也会结束等待。已就绪排队或已运行的任务不因依赖预算到期被强制取消。
- MultiDex 加载使用辅助进程内共享的安装控制器，只持有 Application Context。页面重建、暂停或恢复复用已有任务和结果；新的加载页面或 singleTask 的新 Intent 可发起下一轮请求，失败后可重试。停止时解绑回调并关闭对话框，安装继续完成。
- 辅助安装成功或失败都会在工作线程尝试删除等待标记，再由主线程发布结果；工作已结束而结果尚未消费时，新请求也能正常启动，旧回调不会覆盖新状态或清理新标记。页面完成后退出，由系统管理辅助进程。删除了原有 3 秒模拟等待。
- 启动页仅在前台安排 500 毫秒跳转；暂停和销毁时移除回调，恢复后重新计时，且同一实例最多跳转一次。

## 启动耗时统计

`dispatcher.getTaskStats()` 按拓扑顺序返回不可变快照，也可用 `getTaskStats(YourTask.class)` 查询单个任务。快照包含：

- `getDependencyWaitMillis()`：从本次启动到全部前置成功的等待时间；无依赖任务为 0，未就绪就失败的任务计到失败时刻。
- `getQueueWaitMillis()`：依赖就绪后到进入执行阶段的时间，包含执行器排队或主线程顺序等待。
- `getExecutionMillis()`：进入任务执行包装后到收尾的时间，含线程优先级设置/恢复的少量开销。
- `getTotalMillis()`：三个阶段总和；纳秒 getter 可避免各阶段毫秒取整产生的差值。
- `isFinished()` / `isSuccessful()`：快照时的终态和成功标记；未完成快照以查询时刻计算，不会随后变化。

开启 `setShowLog(true)` 时，每个完成任务会输出这三个阶段和总耗时，失败仍保留异常堆栈。未就绪节点被跳过时不会查询执行器；`runOnExecutor()` 可能在前置任务的完成线程调用，实现应线程安全。Demo 的 300 毫秒睡眠用于演示依赖关系，实际性能收益需要用业务初始化任务测量。

# 反馈与建议
- 邮箱：<heyannuo@qq.com>

# License
```
 Copyright 2021, blankm

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
```
---------

   
