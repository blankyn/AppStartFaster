package com.wxy.appstartfaster;

import android.content.Context;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

/**
 * 在设备或模拟器运行的包名冒烟用例，确认获取的是被测应用 Context。
 *
 * @see <a href="http://d.android.com/tools/testing">Testing documentation</a>
 */
@RunWith(AndroidJUnit4.class)
public class ExampleInstrumentedTest {
    /**
     * 核对安装后的目标包名，避免将测试 APK 上下文误当成业务应用上下文。
     */
    @Test
    public void useAppContext() {
        // getTargetContext 指向被测目标；库模块的设备测试目标是生成的测试宿主 APK。
        Context appContext = InstrumentationRegistry.getInstrumentation().getTargetContext();

        assertEquals("me.blankm.launcher.test", appContext.getPackageName());
    }
}
