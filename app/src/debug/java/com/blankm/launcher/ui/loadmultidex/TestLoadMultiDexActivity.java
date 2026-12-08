package com.blankm.launcher.ui.loadmultidex;

/** 仅调试构建提供的设备测试宿主，复用真实生命周期并注入可控安装任务。 */
public class TestLoadMultiDexActivity extends LoadMultiDexActivity {
    static MultiDexLoadController testController;
    @Override MultiDexLoadController getLoadController() {
        if (testController == null) { throw new IllegalStateException("Test controller not set"); }
        return testController;
    }
}
