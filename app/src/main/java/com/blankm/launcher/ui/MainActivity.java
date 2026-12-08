package com.blankm.launcher.ui;

import androidx.appcompat.app.AppCompatActivity;

import android.os.Bundle;

import com.blankm.launcher.R;

/**
 * Demo 的最终展示页面，用于确认启动过渡完成，不承担启动任务调度职责。
 */
public class MainActivity extends AppCompatActivity {

    /**
     * 加载最小示例布局；初始化任务由 Application 统一注册。
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
    }
}
