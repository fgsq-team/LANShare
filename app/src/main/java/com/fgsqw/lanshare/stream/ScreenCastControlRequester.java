package com.fgsqw.lanshare.stream;

import com.fgsqw.lanshare.App;
import android.content.Context;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.activity.ScreenCastViewerActivity;
import com.fgsqw.lanshare.constants.LCmd;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.toast.T;

import java.io.IOException;
import java.net.Socket;
import java.util.List;

/**
 * “投屏到此设备”的发起端：向目标设备发出查看并控制目标设备的请求，
 * 只有对方明确同意后，才把同一条连接交给观看界面接收对方推过来的画面。
 *
 * <p>注意这里不发ScreenCastSender的裸流：发起方是要看画面、控制对方的那一端，
 * 推流端在对方（被控方）同意后由 FileServerV5 拉起 ScreenCastSender。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class ScreenCastControlRequester {

    private static volatile boolean requesting;

    private ScreenCastControlRequester() {
    }

    public static boolean isRequesting() {
        return requesting;
    }

    public static void start(Context context, Device target) {
        if (requesting) {
            T.s(R.string.screen_cast_control_request_waiting);
            return;
        }
        requesting = true;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                connect(app, target);
            } finally {
                requesting = false;
            }
        }, "screen-cast-request").start();
    }

    private static void connect(Context context, Device target) {
        LANService service = LANService.getInstance();
        if (service == null) {
            T.s(R.string.lan_not_device);
            return;
        }
        Socket socket = null;
        try {
            socket = service.createSocket(target);
            socket.setTcpNoDelay(true);
            CustomDataInputStream in = new CustomDataInputStream(socket.getInputStream());
            CustomDataOutputStream out = new CustomDataOutputStream(socket.getOutputStream());

            Device self = service.getDeviceManager().getDevice(target);
            if (self == null) {
                List<Device> selfDevices = service.getSelfDevices();
                if (!selfDevices.isEmpty()) {
                    self = selfDevices.get(0);
                }
            }
            if (self == null) {
                throw new IOException(App.getResString(R.string.local_device_info_failed));
            }

            // V5 握手（TcpServerManager 会先读魔法数和设备 JSON，再分发 FS_SCREEN_SHARE）
            out.writeInt(LCmd.NEW_VERSION_5);
            out.writeString(self.toJsonObject().toJSONString());
            out.writeInt(LCmd.FS_SCREEN_SHARE);
            JSONObject config = new JSONObject();
            config.put("audio", true);
            config.put("name", self.getDevName());
            config.put("highQuality", true);
            out.writeString(config.toJSONString());
            out.flush();

            int resp = in.readInt();
            if (resp != LCmd.FS_AGREE) {
                T.s(R.string.screen_cast_control_request_rejected);
                close(socket);
                return;
            }

            // 对方已同意：这条连接改成接收它的画面。观看页从 ScreenCastPending 取走连接。
            // devMode 一并带上：观看页要在收到第一帧状态之前就知道对面是电脑还是手机，
            // 否则悬浮菜单会先闪一版安卓导航键再换成鼠标指针。
            ScreenCastPending.put(socket, in, out, target.getDevName());
            ScreenCastViewerActivity.open(service, target.getDevName(), true, target.getDevMode());
        } catch (Exception e) {
            close(socket);
            String msg = e.getMessage();
            T.s(context.getString(R.string.screen_cast_connect_failed) + (msg == null ? "" : msg));
        }
    }

    private static void close(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
