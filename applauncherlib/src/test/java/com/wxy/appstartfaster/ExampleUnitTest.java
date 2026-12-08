package com.wxy.appstartfaster;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 本地 JVM 测试的模板冒烟用例，仅验证 JUnit 基础运行环境，不覆盖 Android 启动调度。
 *
 * @see <a href="http://d.android.com/tools/testing">Testing documentation</a>
 */
public class ExampleUnitTest {
    /**
     * 验证测试框架能够执行基本断言；核心调度回归位于库模块的 StartupDispatcherTest。
     */
    @Test
    public void addition_isCorrect() {
        assertEquals(4, 2 + 2);
    }
}