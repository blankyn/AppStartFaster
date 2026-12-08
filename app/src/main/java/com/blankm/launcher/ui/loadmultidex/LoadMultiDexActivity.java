package com.blankm.launcher.ui.loadmultidex;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Intent;
import android.os.Bundle;

/**
 * 独立进程中的加载页，只展示安装状态，不持有或创建安装线程。
 * 页面停止时解绑并关闭对话框，重建后订阅共享任务，不会重复安装或被后台结果操作窗口。
 */
public class LoadMultiDexActivity extends Activity {
    private ProgressDialog progressDialog;
    private MultiDexLoadController controller;
    private final MultiDexLoadController.Listener listener = new MultiDexLoadController.Listener() {
        @Override
        public void onStateChanged(MultiDexLoadController.State state, Throwable failure) {
            if (state == MultiDexLoadController.State.RUNNING) {
                showLoadingDialog();
            } else if (state == MultiDexLoadController.State.SUCCEEDED
                    || state == MultiDexLoadController.State.FAILED) {
                dismissLoadingDialog();
                setResult(state == MultiDexLoadController.State.SUCCEEDED ? RESULT_OK : RESULT_CANCELED);
                finish();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        controller = getLoadController();
        // 配置变化恢复已有任务；全新的加载页面代表一轮新请求。
        controller.start(getApplicationContext(), savedInstanceState == null);
    }

    /** singleTask 页面可能被新请求复用，这条路径同样需要启动新一轮准备。 */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        controller.start(getApplicationContext(), true);
    }

    /** 包内覆盖点供设备测试注入受控安装器，生产使用进程级单例。 */
    MultiDexLoadController getLoadController() {
        return MultiDexLoadController.getInstance();
    }

    @Override
    protected void onStart() {
        super.onStart();
        controller.addListener(listener);
    }

    @Override
    protected void onStop() {
        controller.removeListener(listener);
        dismissLoadingDialog();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        controller.removeListener(listener);
        dismissLoadingDialog();
        super.onDestroy();
    }

    private void showLoadingDialog() {
        if (progressDialog == null && !isFinishing()) {
            progressDialog = new ProgressDialog(this);
            progressDialog.setProgressStyle(ProgressDialog.STYLE_SPINNER);
            progressDialog.setMessage("加载中 ...");
            progressDialog.setCancelable(false);
            progressDialog.show();
        }
    }

    private void dismissLoadingDialog() {
        if (progressDialog != null) {
            progressDialog.dismiss();
            progressDialog = null;
        }
    }
}
