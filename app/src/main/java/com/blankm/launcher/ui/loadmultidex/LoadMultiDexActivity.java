package com.blankm.launcher.ui.loadmultidex;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.io.File;

import androidx.multidex.MultiDex;

/**
 * 在 :multi_dex 独立进程运行的加载页，负责准备旧版 MultiDex 缓存。
 * <p>恢复页面时启动工作线程，安装后删除共享标记并退出自身进程。
 * 代码保留 3 秒模拟耗时；onResume 每次调用都会新建线程，不包含重复加载去重。
 */
public class LoadMultiDexActivity extends Activity {
    private ProgressDialog progressDialog;
    private static final String TAG = "LoadMultiDexActivity";
    /**
     * 由框架创建独立进程中的加载页；实际安装操作安排在 onResume。
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
    }
    /**
     * 启动名为 multi_dex 的工作线程，并在当前 UI 线程展示不可取消的加载提示。
     */
    @Override
    protected void onResume() {
        super.onResume();
        Thread thread = new Thread() {
            @Override
            public void run() {
                loadMultiDex();
            }
        };
        thread.setName("multi_dex");
        thread.start();
        showLoadingDialog();
    }
    /**
     * 工作线程执行安装和模拟等待，然后调用收尾逻辑；输出耗时包含模拟睡眠。
     */
    private void loadMultiDex(){
        Log.d(TAG, "MultiDex.install 开始: ");
        long startTime = System.currentTimeMillis();
        MultiDex.install(LoadMultiDexActivity.this);
        try {
            // Demo 额外等待 3 秒以展示加载页面，这段时间并非真实 MultiDex 安装耗时。
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
        Log.d(TAG, "MultiDex.install 结束，耗时: " + (System.currentTimeMillis() - startTime));
        aftetMultiDex();
    }
    /**
     * 删除标记、关闭对话框和页面，然后终止当前辅助进程。
     * 保留历史拼写的方法名；当前由加载工作线程调用，未额外切回 UI 线程。
     */
    private void aftetMultiDex() {
        // 先解除主进程的轮询等待，再结束只负责缓存准备的辅助进程。
        deleteTempFile(this);
        //将这个进程杀死
        Log.d(TAG, "aftetMultiDex: ");
        if (progressDialog!=null){
            if (progressDialog.isShowing()){
                progressDialog.dismiss();
            }
            progressDialog=null;
        }
        finish();
        Process.killProcess(Process.myPid());
    }
    /**
     * 删除与主进程约定的缓存标记；当前实现未检查 delete 返回值，异常仅打印。
     */
    private void deleteTempFile(Context context) {
        try {
            File file = new File(context.getCacheDir().getAbsolutePath(), "load_dex.tmp");
            if (file.exists()) {
                file.delete();
                Log.d(TAG, "deleteTempFile: ");
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }
    /**
     * 首次显示时创建旋转进度对话框，阻止用户主动取消当前加载演示。
     */
    private void showLoadingDialog(){
        if (progressDialog == null) {
            progressDialog = new ProgressDialog(this);
            progressDialog.setProgressStyle(ProgressDialog.STYLE_SPINNER);
        }
        progressDialog.setMessage("加载中 ...");
        progressDialog.setCancelable(false);
        progressDialog.show();
    }

    /**
     * 页面销毁时释放对话框引用；当前演示未在这里取消正在进行的加载线程。
     */
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (progressDialog!=null){
            if (progressDialog.isShowing()){
                progressDialog.dismiss();
            }
            progressDialog=null;
        }
    }
}
