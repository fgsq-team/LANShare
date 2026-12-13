package com.fgsqw.lanshare.stream;

import android.content.Context;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.httpserver.websocket.WebSocketServer;
import com.fgsqw.lanshare.activity.CameraCaptureActivity;
import com.fgsqw.lanshare.activity.ScreenCaptureActivity;
import com.fgsqw.lanshare.constants.WSCmd;
import com.fgsqw.lanshare.service.CameraCaptureService;
import com.fgsqw.lanshare.service.ScreenCaptureService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 实时流的分发中心：管理 WebSocket 客户端，并把编码器产出的 fMP4 片段推送给它们。
 * 投屏和远程相机各用一个实例，每个客户端有独立的发送队列，客户端慢的时候丢帧而不是阻塞编码线程。
 *
 * @author fgsq
 * @version 1.0
 */
public final class StreamManager {

    /** 二进制消息首字节：init segment */
    public static final byte TYPE_INIT = 1;
    /** 二进制消息首字节：media segment */
    public static final byte TYPE_FRAGMENT = 2;
    /** 二进制消息首字节：音频 init segment */
    public static final byte TYPE_AUDIO_INIT = 3;
    /** 二进制消息首字节：音频 media segment */
    public static final byte TYPE_AUDIO_FRAGMENT = 4;

    public static final String STATUS_IDLE = "idle";
    public static final String STATUS_STARTING = "starting";
    public static final String STATUS_STREAMING = "streaming";
    public static final String STATUS_STOPPED = "stopped";
    public static final String STATUS_ERROR = "error";

    private static final StreamManager SCREEN = new StreamManager(WSCmd.SCREEN_STATUS, false);
    private static final StreamManager CAMERA = new StreamManager(WSCmd.CAMERA_STATUS, true);

    private final int statusCmd;
    private final boolean camera;
    private final List<Client> clients = new ArrayList<>();

    private volatile boolean capturing;
    private volatile String status = STATUS_IDLE;
    private volatile String message;
    private volatile String mimeType;
    private volatile int width;
    private volatile int height;
    private volatile int rotate;
    private volatile int session;
    private volatile boolean front;
    private volatile byte[] initSegment;
    /** 视频首帧 PTS（微秒），音频时间轴以它为 0 点；0 表示尚未产出视频帧 */
    private volatile long basePtsUs;
    /** 网页远程控制开关：仅投屏实例有意义，随状态一起推送给网页端 */
    private volatile boolean controlEnabled;
    private volatile boolean audioActive;
    private volatile String audioMime;
    private volatile byte[] audioInit;

    private StreamManager(int statusCmd, boolean camera) {
        this.statusCmd = statusCmd;
        this.camera = camera;
    }

    public static StreamManager getScreen() {
        return SCREEN;
    }

    public static StreamManager getCamera() {
        return CAMERA;
    }

    public boolean isCapturing() {
        return capturing;
    }

    /** 状态监听：应用内提示条据此显示“网页端正在查看…”并通过它停止推流 */
    public interface Listener {
        void onStreamStatus(boolean camera, String status);
    }

    private final java.util.concurrent.CopyOnWriteArrayList<Listener> listeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addListener(Listener listener) {
        listeners.addIfAbsent(listener);
        listener.onStreamStatus(camera, status);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            listener.onStreamStatus(camera, status);
        }
    }

    public boolean isFront() {
        return front;
    }

    public synchronized Client addClient(WebSocketServer socket) {
        Client client = new Client(socket, this::removeClient);
        clients.add(client);
        sendStatus(client);
        byte[] init = initSegment;
        if (capturing && init != null) {
            client.send(withType(TYPE_INIT, init), true);
        }
        byte[] aInit = audioInit;
        if (audioActive && aInit != null) {
            client.send(withType(TYPE_AUDIO_INIT, aInit), true);
        }
        return client;
    }

    public synchronized void removeClient(Client client) {
        if (clients.remove(client)) {
            client.close();
        }
    }

    /**
     * 网页端请求开始：已经在推流则直接推送状态，否则拉起手机端的授权界面。
     */
    public void requestStart(Context context) {
        if (capturing) {
            broadcastStatus(STATUS_STREAMING, null);
            return;
        }
        broadcastStatus(STATUS_STARTING, null);
        if (camera) {
            CameraCaptureActivity.start(context, front);
        } else {
            ScreenCaptureActivity.start(context);
        }
    }

    public void requestStop(Context context) {
        if (camera) {
            CameraCaptureService.stop(context);
        } else {
            ScreenCaptureService.stop(context);
        }
    }

    /**
     * 切换前后摄像头：只在正在推流时生效，否则只记住选择，下次开始时使用。
     */
    public void requestSwitchCamera(Context context) {
        front = !front;
        if (capturing) {
            CameraCaptureService.switchCamera(context, front);
        } else {
            broadcastStatus(status, message);
        }
    }

    /**
     * 网页端开关声音。低版本安卓没有系统内录能力，服务侧会拒绝并回一条 audio=false 的状态。
     */
    public void requestAudio(Context context, boolean on) {
        if (camera) {
            return;
        }
        if (capturing) {
            ScreenCaptureService.setAudio(context, on);
        } else {
            broadcastStatus(status, message);
        }
    }

    public boolean isControlEnabled() {
        return controlEnabled;
    }

    /**
     * 远程控制状态变化：重新推一条状态，网页按钮和主界面提示条都会同步。
     */
    public synchronized void setControlEnabled(boolean enabled) {
        controlEnabled = enabled;
        // 取消授权时值没变也要推一次，网页端才能从「开启中」回到「关」
        broadcastStatus(status, message);
    }

    public long getBasePtsUs() {
        return basePtsUs;
    }

    /**
     * 记录本会话视频首帧 PTS，只接受第一次设置（音频时间轴要对齐到同一零点）。
     */
    public void setBasePtsUs(long ptsUs) {
        if (basePtsUs <= 0 && ptsUs > 0) {
            basePtsUs = ptsUs;
        }
    }

    public synchronized void onAudioStarted(String mime, byte[] initSegment) {
        this.audioActive = true;
        this.audioMime = mime;
        this.audioInit = initSegment;
        for (Client client : clients) {
            sendStatus(client);
            if (initSegment != null) {
                client.send(withType(TYPE_AUDIO_INIT, initSegment), true);
            }
        }
    }

    public synchronized void onAudioFrame(byte[] fragment) {
        if (!audioActive) {
            return;
        }
        // 音频片段都很小，按关键帧待遇入队，慢客户端也尽量不丢音
        byte[] data = withType(TYPE_AUDIO_FRAGMENT, fragment);
        for (Client client : clients) {
            client.send(data, true);
        }
    }

    public synchronized void onAudioStopped() {
        audioActive = false;
        audioMime = null;
        audioInit = null;
        // 总是回一条状态，网页端收到后才能把“声音：开”纠正回来
        broadcastStatus(status, message);
    }

    public synchronized void onCaptureStarted(int width, int height, int rotate,
                                              String mimeType, byte[] initSegment) {
        this.capturing = true;
        this.width = width;
        this.height = height;
        this.rotate = rotate;
        this.mimeType = mimeType;
        this.initSegment = initSegment;
        this.status = STATUS_STREAMING;
        this.message = null;
        this.session++;
        this.basePtsUs = 0;
        this.audioActive = false;
        this.audioMime = null;
        this.audioInit = null;
        for (Client client : clients) {
            sendStatus(client);
            client.send(withType(TYPE_INIT, initSegment), true);
        }
        notifyListeners();
    }

    public synchronized void onFrame(byte[] fragment, boolean keyFrame) {
        if (!capturing) {
            return;
        }
        byte[] data = withType(TYPE_FRAGMENT, fragment);
        for (Client client : clients) {
            client.send(data, keyFrame);
        }
    }

    public synchronized void onCaptureStopped() {
        capturing = false;
        initSegment = null;
        mimeType = null;
        basePtsUs = 0;
        audioActive = false;
        audioMime = null;
        audioInit = null;
        broadcastStatus(STATUS_STOPPED, null);
    }

    public synchronized void onCaptureError(String message) {
        capturing = false;
        initSegment = null;
        mimeType = null;
        basePtsUs = 0;
        audioActive = false;
        audioMime = null;
        audioInit = null;
        broadcastStatus(STATUS_ERROR, message);
    }

    private void broadcastStatus(String status, String message) {
        this.status = status;
        this.message = message;
        for (Client client : clients) {
            sendStatus(client);
        }
        notifyListeners();
    }

    private void sendStatus(Client client) {
        JSONObject object = new JSONObject();
        object.put("cmd", statusCmd);
        object.put("status", status);
        object.put("session", session);
        if (camera) {
            object.put("front", front);
        }
        if (message != null) {
            object.put("message", message);
        }
        if (!camera) {
            object.put("audio", audioActive);
            object.put("control", controlEnabled);
            String amime = audioMime;
            if (amime != null) {
                object.put("amime", amime);
            }
        }
        String mime = mimeType;
        if (mime != null) {
            object.put("mime", mime);
            object.put("width", width);
            object.put("height", height);
            object.put("rotate", rotate);
        }
        client.sendText(object.toJSONString());
    }

    private static byte[] withType(byte type, byte[] payload) {
        byte[] data = new byte[payload.length + 1];
        data[0] = type;
        System.arraycopy(payload, 0, data, 1, payload.length);
        return data;
    }

    /**
     * 单个流客户端：自带发送线程与队列，避免编码线程被慢连接拖住。
     * 状态文本和二进制片段共用一个队列，保证 init 片段一定排在 streaming 状态之后；
     * 文本只入队不在调用线程里写 socket，因为服务的 onDestroy 在主线程执行。
     */
    public static final class Client {
        private static final int QUEUE_SIZE = 8;
        private static final int QUEUE_HARD_LIMIT = 32;

        private final WebSocketServer socket;
        private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        private final Thread sender;
        private final OnClosedListener onClosed;
        private volatile boolean closed;

        Client(WebSocketServer socket, OnClosedListener onClosed) {
            this.socket = socket;
            this.onClosed = onClosed;
            sender = new Thread(this::loop, "stream-ws-send");
            sender.setDaemon(true);
            sender.start();
        }

        void send(byte[] data, boolean keyFrame) {
            if (closed) {
                return;
            }
            int size = queue.size();
            if (size >= QUEUE_HARD_LIMIT) {
                // 连接基本卡死，连关键帧一起丢，避免内存无限增长
                return;
            }
            if (!keyFrame && size >= QUEUE_SIZE) {
                return;
            }
            queue.offer(data);
        }

        void sendText(String text) {
            if (closed) {
                return;
            }
            queue.offer(text);
        }

        private void loop() {
            try {
                while (!closed) {
                    Object item = queue.take();
                    if (item instanceof String) {
                        socket.sendString((String) item);
                    } else {
                        socket.sendBinary((byte[]) item);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // 连接已断开
            } finally {
                close();
            }
        }

        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            queue.clear();
            sender.interrupt();
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            onClosed.onClosed(this);
        }
    }

    private interface OnClosedListener {
        void onClosed(Client client);
    }
}
