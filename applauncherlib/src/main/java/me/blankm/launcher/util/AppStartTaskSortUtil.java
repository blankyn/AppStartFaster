package me.blankm.launcher.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import me.blankm.launcher.task.AppStartTask;

/**
 * 以任务 Class 为节点构建依赖图，并通过 Kahn 算法产生拓扑顺序。
 * 排序用于初始化依赖图及主线程遍历顺序；后台由前置完成事件驱动提交，主线程保留依赖等待。
 */
public class AppStartTaskSortUtil {
    /**
     * 校验冻结后的依赖图并返回拓扑有序任务。
     * @param startTasks 所有显式注册的任务
     * @param tasks 输出索引，任务 Class 映射到唯一实例；方法开始时会清空
     * @param children 输出反向邻接表，前置任务映射到直接后继；方法开始时会清空
     * @return 包含全部节点的拓扑序；互不依赖的节点不保证固定完成顺序
     * @throws IllegalArgumentException 重复任务、缺失或重复依赖、依赖环
     * <p>平均时间和空间复杂度为 O(V + E)，V 为任务数，E 为依赖边数。
     */
    public static List<AppStartTask> getSortResult(List<AppStartTask> startTasks,
            HashMap<Class<? extends AppStartTask>, AppStartTask> tasks,
            HashMap<Class<? extends AppStartTask>, List<Class<? extends AppStartTask>>> children) {
        List<AppStartTask> sorted = new ArrayList<>();
        HashMap<Class<? extends AppStartTask>, Integer> inDegrees = new HashMap<>();
        Deque<Class<? extends AppStartTask>> ready = new ArrayDeque<>();
        tasks.clear();
        children.clear();
        // 第一遍收集所有节点和入度，使依赖任务不受注册先后影响。
        for (AppStartTask task : startTasks) {
            Class<? extends AppStartTask> type = task.getClass();
            if (tasks.containsKey(type)) {
                throw new IllegalArgumentException("Duplicate task: " + type.getName());
            }
            tasks.put(type, task);
            children.put(type, new ArrayList<Class<? extends AppStartTask>>());
            int count = task.getDependenciesSnapshot().size();
            inDegrees.put(type, count);
            if (count == 0) {
                ready.offer(type);
            }
        }
        // 第二遍验证每条依赖边，再建立前置到后继的索引，避免缺失前置导致空指针。
        for (AppStartTask task : startTasks) {
            Set<Class<? extends AppStartTask>> unique = new HashSet<>();
            for (Class<? extends AppStartTask> dependency : task.getDependenciesSnapshot()) {
                if (!tasks.containsKey(dependency)) {
                    throw new IllegalArgumentException("Missing dependency " + dependency
                            + " for " + task.getClass().getName());
                }
                if (!unique.add(dependency)) {
                    throw new IllegalArgumentException("Duplicate dependency " + dependency
                            + " for " + task.getClass().getName());
                }
                children.get(dependency).add(task.getClass());
            }
        }
        // 每次移除入度为 0 的节点，递减它的后继入度；归零的后继才进入就绪队列。
        while (!ready.isEmpty()) {
            Class<? extends AppStartTask> type = ready.poll();
            sorted.add(tasks.get(type));
            for (Class<? extends AppStartTask> child : children.get(type)) {
                int remaining = inDegrees.get(child) - 1;
                inDegrees.put(child, remaining);
                if (remaining == 0) {
                    ready.offer(child);
                }
            }
        }
        // 未能输出全部节点说明剩余子图中有环；在真正提交任务前拒绝整张图。
        if (sorted.size() != startTasks.size()) {
            throw new IllegalArgumentException("Task graph contains a dependency cycle");
        }
        return sorted;
    }
}
