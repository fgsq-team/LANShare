package com.fgsqw.lanshare.stream;

import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;

import java.net.Socket;

/**
 * 接收端会话的交接处：TCP 线程完成 V5 握手后把连接放这里，观看界面取走并接管解码。
 * <p>UI 可能还没起来（进程刚被拉起），所以暂存要一直保留到界面真正取走为止；
 * 界面消失时调用 {@link #detach()} 清空。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class ScreenCastPending {

    private static Socket socket;
    private static CustomDataInputStream in;
    private static CustomDataOutputStream out;
    private static String deviceName;
    private static long lastPutAt;

    private ScreenCastPending() {
    }

    public static synchronized void put(Socket s, CustomDataInputStream i,
                                        CustomDataOutputStream o, String name) {
        // 上一条还没被界面取走的连接说明观看页没起来（或刚被系统拦了后台启动），
        // 直接丢掉，否则它会在后台滞留，等旧界面 onDestroy 时被 detach() 误关成新会话的 socket
        if (socket != null && socket != s) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        socket = s;
        in = i;
        out = o;
        deviceName = name;
        lastPutAt = android.os.SystemClock.elapsedRealtime();
    }

    /**
     * 最近是否已有新会话到达：旧会话收尾时据此不再弹"投屏已结束"，
     * 避免上一轮的提示盖在刚打开的新观看页上，被误认为"一发起就报错"。
     */
    public static synchronized boolean recentSession(long withinMs) {
        return lastPutAt > 0
                && android.os.SystemClock.elapsedRealtime() - lastPutAt < withinMs;
    }

    public static synchronized boolean has() {
        return socket != null;
    }

    public static synchronized String deviceName() {
        return deviceName;
    }

    /** 取走当前连接，取走后这里清空，避免界面重建拿到已经用过的流 */
    public static synchronized Object[] take() {
        if (socket == null) {
            return null;
        }
        Object[] data = new Object[]{socket, in, out, deviceName};
        socket = null;
        in = null;
        out = null;
        deviceName = null;
        return data;
    }

    /**
     * 界面退出时调用：只关掉"属于自己那次会话"的残留连接。
     * <p>旧观看页的 onDestroy 可能晚于新会话的 put()，如果不校验身份，
     * 它会把新会话刚放进来、还没被取走的连接关掉，接收端立刻读到 EOF →
     * 弹出"对方已结束投屏"并把新界面 finish 掉。</p>
     *
     * @param expected 该界面 attachSession 时取走的 socket；为 null 时行为同 {@link #detach()}
     */
    public static synchronized void detach(Socket expected) {
        if (expected != null && socket != expected) {
            return;
        }
        detach();
    }

    /** 界面退出时调用：把还没被取走的连接关掉 */
    public static synchronized void detach() {
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        socket = null;
        in = null;
        out = null;
        deviceName = null;
    }
}
