package me.blankm.launcher.util.model;

/**
 * 保存节点剩余入度的旧版数据模型；当前排序实现直接使用 Integer 计数，保留此类兼容已有调用。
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
public class TaskSortModel {
    private int in;

    /**
     * 建立入度记录，in 表示仍需满足的前置任务数。
     */
    public TaskSortModel(int in) {
        this.in = in;
    }

    /**
     * 读取剩余入度；0 代表该节点可以进入拓扑排序的就绪队列。
     */
    public int getIn() {
        return in;
    }

    /**
     * 更新剩余入度；此模型自身不做同步或负数校验，调用方负责维护。
     */
    public void setIn(int in) {
        this.in = in;
    }

}
