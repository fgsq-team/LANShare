package com.fgsqw.lanshare.utils;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.fgsqw.lanshare.toast.T;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

public class ThreadUtils {

    private static final String TAG = "ThreadUtils";

    // 全局默认20可用个线程
    public static final ExecutorService EXECUTOR_SERVICE = Executors.newFixedThreadPool(20);

    /**
     * 文件字节流的派发器：群发时最多 4 台同时在传，同一台设备始终按提交顺序串行。
     * <p>4 这个数是权衡出来的，不是拍的：局域网总带宽是共享的，再多开并行也只是把同一份带宽切得更碎，
     * 而每台并发都要吃一份读盘缓冲和逐字节混淆的 CPU，手机端再往上加只会互相拖慢。真正的收益在于
     * 后一台不必等前一台传完——原来单条消费线程排队时，对方界面上会长时间显示「传输中」却一点进度没有。</p>
     */
    public static final SerialPerKeyExecutor SEND_EXECUTOR = new SerialPerKeyExecutor(4);

    public static void run(Runnable task, boolean isView) {
        if (isView) {
            try {
                // 此处更新UI时会闪退待解决
                Handler handler = new Handler(Looper.getMainLooper());
                handler.post(task);
            } catch (Exception e) {
                e.printStackTrace();
            }
        } else {
            EXECUTOR_SERVICE.submit(task);
            int activeCount = ((ThreadPoolExecutor) EXECUTOR_SERVICE).getActiveCount();
//            Log.i(TAG, "activeThreadCount:" + activeCount);
        }

    }

    public static void threadUi(Runnable task) {
        run(task, true);
    }

    /**
     * 创建并直接启动线程
     *
     */
    public static void runThread(Runnable task) {
        run(task, false);
    }

    /**
     * 关闭线程池
     */
    public static void shutdown() {
        EXECUTOR_SERVICE.shutdown();
    }
}
