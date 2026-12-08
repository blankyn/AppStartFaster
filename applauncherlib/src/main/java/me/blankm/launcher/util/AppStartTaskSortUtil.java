package me.blankm.launcher.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import me.blankm.launcher.task.AppStartTask;

public class AppStartTaskSortUtil {
    /** Validates and topologically sorts the frozen dependency graph. */
    public static List<AppStartTask> getSortResult(List<AppStartTask> startTasks,
            HashMap<Class<? extends AppStartTask>, AppStartTask> tasks,
            HashMap<Class<? extends AppStartTask>, List<Class<? extends AppStartTask>>> children) {
        List<AppStartTask> sorted = new ArrayList<>();
        HashMap<Class<? extends AppStartTask>, Integer> inDegrees = new HashMap<>();
        Deque<Class<? extends AppStartTask>> ready = new ArrayDeque<>();
        tasks.clear();
        children.clear();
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
        if (sorted.size() != startTasks.size()) {
            throw new IllegalArgumentException("Task graph contains a dependency cycle");
        }
        return sorted;
    }
}
