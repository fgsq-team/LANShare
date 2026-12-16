package com.fgsqw.lanshare.stream;

import com.fgsqw.lanshare.R;
import android.content.Context;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.constants.ScreenCastProtocol;
import com.fgsqw.lanshare.input.RemoteKeyboard;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;
import com.fgsqw.lanshare.service.ScreenCaptureService;
import com.fgsqw.lanshare.service.TouchController;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedList;

/**
 * 软件内投屏的推流端（被控方）：在对方发起请求并得到本机用户同意后，
 * 把本机屏幕以 H.264 视频 + AAC 音频裸流推给发起方，并接收/注入对方回传的触控。
 *
 * <p>连接本身由发起方（观看端）建立，V5 握手与“同意/拒绝”在 FileServerV5 里完成；
 * 对方同意后这条连接直接交给本类，所以这里不再自己建连。</p>
 *
 * <p>这条链路照搬浏览器投屏里真正起作用的三点，而不是照搬“网页”：
 * <ol>
 *   <li><b>编码档位</b>和网页一致：I 帧 1 秒、码率受控，编码器不会因为 120Hz 输入而满负荷；</li>
 *   <li><b>批量写</b>：一帧一次 {@code write+flush} 在高帧率下就是几百个小包，
 *       抖动全在这里；这里把队列里已经到的帧攒成一批、一次 flush；</li>
 *   <li><b>落后就丢整段</b>：发送队列堆到 200ms 以上，说明网络或对端已经跟不上，
 *       直接把已排队的视频帧全丢、只等下一个 IDR（并立刻向编码器要一个），
 *       宁可闪一下也不让延迟越积越大——网页端 MSE 也是这么做的。</li>
 * </ol>
 *
 * <p>多出来的 H.264/AAC 帧头只有 8 字节，比 fMP4 的 moof 小得多，所以同码率下
 * 有效载荷更高，延迟更低。</p>
 *
 * @author fgsq
 * @version 3.0
 */
public final class ScreenCastSender {

    /** 队列里最多攒多少帧还能保持“实时”（60fps 约 200ms）；超过就说明链路跟不上了 */
    private static final int QUEUE_SOFT_LIMIT = 12;
    /** 硬上限：配置帧和音频不能被视频挤掉，到这个量才强制丢最旧的 */
    private static final int QUEUE_HARD_LIMIT = 48;
    /** 一次 flush 前最多拼多少帧 / 多少字节，避免长时间占着连接导致控制帧发不出去 */
    private static final int BATCH_MAX_FRAMES = 64;
    private static final int BATCH_MAX_BYTES = 512 * 1024;
    /** 请求关键帧的限流间隔：编码器抖动时别把请求刷爆 */
    private static final long KEY_REQUEST_INTERVAL_MS = 500;
    /** 反向帧上限：触摸 JSON 只有一两百字节，超过这个数就是协议错位，直接断开会话 */
    private static final int MAX_CONTROL_FRAME = 64 * 1024;

    private static volatile ScreenCastSender current;

    private final Device target;
    private final Socket socket;
    private final CustomDataInputStream in;
    private final CustomDataOutputStream out;
    /** 握着这条会话的对端是谁（备注名 + IP），给"谁在控制本机"的明细用 */
    private final String peerLabel;

    private volatile boolean running = true;
    private volatile boolean skipUntilKey;
    private long lastKeyRequestAt;
    /** 反向控制可用状态推给接收端，按状态变化 + 3 秒节流，避免每个 TOUCH 帧都回一条 */
    private final Object castStatusLock = new Object();
    private boolean lastCastStatusSent;
    private long lastCastStatusAt;

    private final Object queueLock = new Object();
    /** 用 LinkedList：音频帧要插到排队中的视频帧之前，ArrayDeque 不支持按下标插入 */
    private final LinkedList<Frame> queue = new LinkedList<>();
    /** 写 socket 必须串行：批量发送线程和 close() 里的结束帧会并发 */
    private final Object writeLock = new Object();

    private Thread sendThread;
    private Thread reader;
    /** 反向帧的帧头 / 载荷复用缓冲：触摸帧 60~120Hz，每帧新建只会喂给 GC */
    private final byte[] header = new byte[8];
    private byte[] controlPayload = new byte[256];

    private int droppedSinceLog;
    private int sentFrames;
    private long sentAt;
    /** 诊断：音频帧是否真的进了发送队列，每秒一行 */
    private int audioFrames;
    private long audioLogAt;
    /** 本轮会话是否已经真的开始推流；用来区分"上一轮采集的停止事件" */
    private volatile boolean sawStreaming;

    private final StreamManager.Listener streamListener = new StreamManager.Listener() {
        @Override
        public void onStreamStatus(boolean camera, String status) {
            // 用户在通知栏停掉投屏时，对端也要立刻结束，别留一条空连接
            if (!running || current != ScreenCastSender.this) {
                return;
            }
            // begin() 里注册的监听会立刻收到"上一轮采集服务 onDestroy"补发的 stopped，
            // 那是旧会话的收尾（startForegroundService(ACTION_STOP) 是异步的），
            // 不能让它把刚握手完的新连接关掉。只有本轮采集真正 streaming 过，
            // 后续的 stopped/error 才代表用户停了本轮投屏。
            if (StreamManager.STATUS_STREAMING.equals(status)) {
                sawStreaming = true;
                return;
            }
            if (!sawStreaming) {
                return;
            }
            if (StreamManager.STATUS_STOPPED.equals(status)
                    || StreamManager.STATUS_ERROR.equals(status)) {
                close(false);
            }
        }
    };

    /**
     * 编码线程直接把裸帧交给这里（走 StreamManager 的 RawSink 通道），
     * 和网页端的 fMP4 消费互不影响：两边可以同时看。
     */
    private final StreamManager.RawSink rawSink = new StreamManager.RawSink() {
        @Override
        public void onVideoConfig(int width, int height, byte[] annexB) {
            ByteBuffer payload = ByteBuffer.allocate(8 + annexB.length);
            payload.putInt(width).putInt(height).put(annexB);
            enqueue(new Frame(ScreenCastProtocol.TYPE_VIDEO_CONFIG, payload.array(), true));
        }

        @Override
        public void onVideoFrame(byte[] annexB, boolean keyFrame, long ptsUs) {
            ByteBuffer payload = ByteBuffer.allocate(9 + annexB.length);
            payload.put((byte) (keyFrame ? 1 : 0)).putLong(ptsUs).put(annexB);
            enqueue(new Frame(ScreenCastProtocol.TYPE_VIDEO_FRAME, payload.array(), keyFrame));
        }

        @Override
        public void onAudioConfig(int sampleRate, int channels, byte[] asc) {
            byte[] config = asc == null ? new byte[0] : asc;
            ByteBuffer payload = ByteBuffer.allocate(8 + config.length);
            payload.putInt(sampleRate).putInt(channels).put(config);
            enqueue(new Frame(ScreenCastProtocol.TYPE_AUDIO_CONFIG, payload.array(), true));
            android.util.Log.d("ScreenCastSender", "audio config rate=" + sampleRate
                    + " ch=" + channels + " asc=" + config.length);
        }

        @Override
        public void onAudioFrame(byte[] aac, long ptsUs) {
            ByteBuffer payload = ByteBuffer.allocate(8 + aac.length);
            payload.putLong(ptsUs).put(aac);
            enqueue(new Frame(ScreenCastProtocol.TYPE_AUDIO_FRAME, payload.array(), true));
            audioFrames++;
            long now = android.os.SystemClock.elapsedRealtime();
            if (audioLogAt == 0) {
                audioLogAt = now;
            } else if (now - audioLogAt >= 1000) {
                android.util.Log.d("ScreenCastSender", "audio fps="
                        + (audioFrames * 1000 / (now - audioLogAt)) + " last=" + aac.length + "B");
                audioFrames = 0;
                audioLogAt = now;
            }
        }
    };

    private ScreenCastSender(Device target, Socket socket,
                             CustomDataInputStream in, CustomDataOutputStream out) {
        this.target = target;
        this.socket = socket;
        this.in = in;
        this.out = out;
        // 对端展示名在握手时就定下来：控制帧是 60~120Hz，"谁在控制本机"每次都重新拼
        // 字符串纯属浪费，而且会话期间对面也不会变成另一台机器
        this.peerLabel = TouchController.peerLabel(target == null ? null : target.getDevName(),
                target == null ? null : peerIp(target, socket));
        try {
            socket.setTcpNoDelay(true);
            // 发送缓冲区开大一点：高码率下 write 不该被内核窗口卡住
            socket.setSendBufferSize(1024 * 1024);
        } catch (Exception ignored) {
        }
    }

    /** 握手里的 IP 优先，缺了就退回这条连接的真实地址：明细不能只留个名字 */
    private static String peerIp(Device target, Socket socket) {
        String ip = target.getDevIP();
        if (ip != null && ip.length() > 0) {
            return ip;
        }
        try {
            java.net.InetAddress addr = socket.getInetAddress();
            return addr == null ? null : addr.getHostAddress();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 被控方同意后由 V5 服务线程调用：直接接管已经完成握手和确认的连接。
     * 推流端自己不再建连；录屏授权由 begin() 拉起系统界面让用户确认。
     * <p>流由本类自己按方向包装，调用方只需要给出 socket。</p>
     */
    public static void startAccepted(Device controller, Socket socket) throws IOException {
        if (current != null) {
            com.fgsqw.lanshare.toast.T.s(R.string.cast_running_stop_first);
            socket.close();
            return;
        }
        // 批量发送靠这层缓冲合并小写入；flush 由发送线程一批一次
        CustomDataOutputStream out = new CustomDataOutputStream(
                new BufferedOutputStream(socket.getOutputStream(), 256 * 1024));
        // 反向的控制通道（触摸帧）也必须缓冲：CustomDataInputStream.readInt 是逐字节读，
        // 裸 socket 流上一个触摸帧光读帧头就要 8 次 recv，100Hz × 三指时收包线程
        // 自己被 syscall 拖慢，内核收窗收缩，触摸就会在观看端队列里堆积成"延迟涌出"。
        // CustomDataInputStream 自己不留预读数据，所以在这里换一层包装是安全的。
        CustomDataInputStream controlIn = new CustomDataInputStream(
                new BufferedInputStream(socket.getInputStream(), 16 * 1024));
        ScreenCastSender sender = new ScreenCastSender(controller, socket, controlIn, out);
        current = sender;
        sender.begin();
    }

    /** 连接接管后：挂上裸流、开收反转帧，然后拉起录屏授权 */
    private void begin() {
        StreamManager.getScreen().setRawSink(rawSink);
        StreamManager.getScreen().addListener(streamListener);

        sendThread = new Thread(this::sendLoop, "screen-cast-send");
        sendThread.setDaemon(true);
        sendThread.start();

        reader = new Thread(this::readLoop, "screen-cast-control");
        reader.setDaemon(true);
        reader.start();

        // 会话一建立就把控制状态告诉对端。只在"已经能控制"时主动报：刚连上还不能控制是
        // 常态（要等对方真的开始触摸才申请），这时候推一条 false 只会让观看端误报"对方
        // 没开无障碍"，白闪一条提示。
        if (TouchController.get().isControlActive()) {
            sendControlStatus(true);
        }
        // 录屏授权：上一次会话若还在保活窗口内，直接复用那条 MediaProjection，
        // 用户不用再点一次系统弹窗；否则拉起授权页由用户手动确认。
        Context context = App.getInstance();
        if (context != null && ScreenCaptureService.resume(context, true)) {
            android.util.Log.d("ScreenCastSender", "reuse idle media projection");
        } else if (context != null) {
            com.fgsqw.lanshare.activity.ScreenCaptureActivity.start(context, true);
        }
    }

    // ==================== 发送 ====================

    /**
     * 入队。视频帧是唯一可以丢的类型，音频和配置帧必须送到。
     * 一旦开始丢视频，就必须丢到下一个关键帧，否则参考链断在半路，画面会一直花。
     */
    private void enqueue(Frame frame) {
        boolean needKey = false;
        synchronized (queueLock) {
            if (!running) {
                return;
            }
            if (frame.type == ScreenCastProtocol.TYPE_VIDEO_FRAME) {
                if (skipUntilKey) {
                    if (!frame.key) {
                        droppedSinceLog++;
                        needKey = true;
                    } else {
                        skipUntilKey = false;
                    }
                }
                if (!needKey && queue.size() >= QUEUE_SOFT_LIMIT) {
                    // 链路已经落后：整段丢掉，从下一个 IDR 重新开始，延迟立刻回到实时
                    dropQueuedVideo();
                    if (!frame.key) {
                        skipUntilKey = true;
                        droppedSinceLog++;
                        needKey = true;
                    }
                }
                if (needKey) {
                    // 记为一次发送侧丢帧，编码线程据此下调码率，避免反复触发
                    StreamManager.getScreen().reportDroppedFrames(1);
                }
            }
            if (needKey) {
                requestKeyFrame();
            } else {
                while (queue.size() >= QUEUE_HARD_LIMIT) {
                    queue.pollFirst();
                }
                if (frame.type == ScreenCastProtocol.TYPE_AUDIO_FRAME) {
                    // 视音频共用一条 TCP，视频帧动辄几十~几百 KB，音频帧只有几百字节。
                    // 音频老老实实排在视频后面会被队头阻塞：一个大视频帧没发完，
                    // 声音就只能等着，且高码率下每次抖动都会把这个差值固化下来。
                    // 这里把音频插到"所有已排队的视频帧之前、配置帧之后"，
                    // 既保证 AAC 帧之间顺序不变，也让声音优先出门。
                    int at = queue.size();
                    for (int i = 0; i < queue.size(); i++) {
                        if (queue.get(i).type == ScreenCastProtocol.TYPE_VIDEO_FRAME) {
                            at = i;
                            break;
                        }
                    }
                    queue.add(at, frame);
                } else {
                    queue.offerLast(frame);
                }
                queueLock.notifyAll();
            }
        }
        if (needKey) {
            requestKeyFrame();
        }
    }

    private void dropQueuedVideo() {
        Iterator<Frame> it = queue.iterator();
        while (it.hasNext()) {
            Frame f = it.next();
            if (f.type == ScreenCastProtocol.TYPE_VIDEO_FRAME) {
                it.remove();
                droppedSinceLog++;
            }
        }
    }

    /** 让编码器立刻吐一个 IDR：自然关键帧间隔是 1 秒，干等就是明显的一卡 */
    private void requestKeyFrame() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastKeyRequestAt < KEY_REQUEST_INTERVAL_MS) {
            return;
        }
        lastKeyRequestAt = now;
        StreamManager.getScreen().requestSyncFrame();
    }

    private void sendLoop() {
        try {
            while (running) {
                Frame first;
                synchronized (queueLock) {
                    while (running && queue.isEmpty()) {
                        queueLock.wait(200);
                    }
                    first = queue.pollFirst();
                }
                if (first == null) {
                    continue;
                }
                synchronized (writeLock) {
                    writeFrame(first);
                    int frames = 1;
                    int bytes = first.wireSize;
                    // 把同一瞬间到的帧攒成一次写：60fps 下通常 2~4 帧，一次 flush
                    while (frames < BATCH_MAX_FRAMES && bytes < BATCH_MAX_BYTES) {
                        Frame next;
                        synchronized (queueLock) {
                            next = queue.pollFirst();
                        }
                        if (next == null) {
                            break;
                        }
                        writeFrame(next);
                        frames++;
                        bytes += next.wireSize;
                    }
                    out.flush();
                }
                logSend(first);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // 对端断开：读线程也会收到 EOF，统一由它收尾
        } finally {
            if (running) {
                close(false);
            }
        }
    }

    private void writeFrame(Frame frame) throws IOException {
        out.writeInt(frame.type);
        out.writeInt(frame.payload.length);
        out.write(frame.payload, 0, frame.payload.length);
    }

    /** 每秒一行：send fps 和丢弃数，和接收端的 recv/decode fps 对照就能定位瓶颈 */
    private void logSend(Frame last) {
        sentFrames++;
        long now = android.os.SystemClock.elapsedRealtime();
        if (sentAt == 0) {
            sentAt = now;
            return;
        }
        if (now - sentAt >= 1000) {
            android.util.Log.d("ScreenCastSender", "send fps="
                    + (sentFrames * 1000 / (now - sentAt)) + " drop=" + droppedSinceLog
                    + " queue=" + queue.size() + " last=" + last.payload.length + "B");
            sentFrames = 0;
            droppedSinceLog = 0;
            sentAt = now;
        }
    }

    // ==================== 反向控制 ====================

    /**
     * 控制状态变化后推给观看端（开关翻转、服务绑定/解绑、会话结束）。
     * <p>报的是"此刻能不能被控制"，不是"有没有这个能力"：用户点了停止之后能力还在，
     * 但观看端必须知道手指已经不会被注入了。</p>
     */
    public static void pushControlStatus() {
        ScreenCastSender sender = current;
        if (sender != null) {
            sender.sendControlStatus(TouchController.get().isControlActive());
        }
    }

    /** 把"能不能控制"推给接收端：状态翻转立刻发，同状态 3 秒最多一次 */
    private void sendControlStatus(boolean enabled) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (castStatusLock) {
            if (enabled == lastCastStatusSent && now - lastCastStatusAt < 3000) {
                return;
            }
            lastCastStatusSent = enabled;
            lastCastStatusAt = now;
        }
        JSONObject json = new JSONObject();
        json.put("enabled", enabled);
        // 本机输入模型：安卓没有光标，观看端据此知道该走"手指=触摸"，不要给鼠标指针那一档。
        // 与网页状态帧（StreamManager.sendStatus 的 input 字段）同名同值。
        json.put("input", "touch");
        // 键盘通道：输入法接管才谈得上组合键与方向键，只剩无障碍时只能改焦点输入框。
        // 与网页状态帧的 kb 字段同名同值，观看端据此提示用户去切输入法。
        json.put("kb", RemoteKeyboard.status(App.getInstance()));
        byte[] payload = json.toJSONString().getBytes(StandardCharsets.UTF_8);
        enqueue(new Frame(ScreenCastProtocol.TYPE_CONTROL_STATUS, payload, false));
    }

    /**
     * 现在到底能不能注入，并把结果如实推回观看端。
     *
     * <p>收包线程在触摸帧上是 60~120Hz，这里绝不能有跨进程调用：{@code isControlActive}
     * 是纯内存判断，{@code requestCastControl} 只在还没就绪时才会去查系统无障碍设置
     * （内部自带节流和冷静期），就绪后直接短路。</p>
     */
    private boolean controlReady() {
        TouchController tc = TouchController.get();
        // 就绪时 requestCastControl 会在第一个分支里直接返回 true，顺带把"谁在摸"对齐到
        // 这台设备（控制可能是网页端先开起来的），所以按键、文字这些没有触摸的帧也跟得上
        boolean active = tc.requestCastControl(App.getInstance());
        sendControlStatus(active);
        return active;
    }

    private void readLoop() {
        try {
            while (running) {
                // 帧头一次读满 8 字节：CustomDataInputStream.readInt 是逐字节的，
                // 在触摸帧这个频率上没必要为它掏 8 次系统调用
                readFully(in, header, header.length);
                int type = bigEndianInt(header, 0);
                int length = bigEndianInt(header, 4);
                if (length < 0 || length > MAX_CONTROL_FRAME) {
                    break;
                }
                if (controlPayload.length < length) {
                    controlPayload = new byte[Math.max(length, controlPayload.length * 2)];
                }
                readFully(in, controlPayload, length);
                if (type == ScreenCastProtocol.TYPE_TOUCH && length > 0) {
                    if (controlReady()) {
                        try {
                            TouchController.get().handleCastTouch(JSONObject.parseObject(
                                    new String(controlPayload, 0, length, StandardCharsets.UTF_8)));
                        } catch (Exception ignored) {
                        }
                    }
                } else if (type == ScreenCastProtocol.TYPE_KEY && length > 0) {
                    // 金刚键和触摸走同一个开关：没无障碍时按键同样该被挡掉，
                    // 并把真实状态推回对端，免得点了没反应还不知道为什么
                    if (controlReady()) {
                        try {
                            TouchController.get().handleKey(JSONObject.parseObject(
                                            new String(controlPayload, 0, length, StandardCharsets.UTF_8))
                                    .getString("key"));
                        } catch (Exception ignored) {
                        }
                    }
                } else if ((type == ScreenCastProtocol.TYPE_TEXT
                        || type == ScreenCastProtocol.TYPE_KEY_EVENT) && length > 0) {
                    // 键盘：字段与网页 20/21 号命令逐字相同，所以执行体直接复用 RemoteKeyboard
                    // （输入法优先、无障碍节点兜底），这里只管开关和状态回推
                    if (controlReady()) {
                        try {
                            JSONObject data = JSONObject.parseObject(
                                    new String(controlPayload, 0, length, StandardCharsets.UTF_8));
                            Context context = App.getInstance();
                            if (type == ScreenCastProtocol.TYPE_TEXT) {
                                RemoteKeyboard.sendText(context, data.getString("text"));
                            } else {
                                RemoteKeyboard.onKeyEvent(context, data);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                } else if (type == ScreenCastProtocol.TYPE_KEY_FRAME_REQUEST) {
                    // 对端漏帧：立刻给它一个 IDR，别让它干等自然关键帧
                    StreamManager.getScreen().requestSyncFrame();
                } else if (type == ScreenCastProtocol.TYPE_AUDIO_MUTE && length > 0) {
                    // 对端点了静音：停掉系统内录与 AAC 编码，省 128kbps 上行和一颗常驻编码器。
                    // 重新打开走 applyAudio 那条幂等路径，它会再发一次 TYPE_AUDIO_CONFIG，
                    // 对端拿新的 AudioSpecificConfig 重建解码器。
                    try {
                        boolean on = JSONObject.parseObject(
                                        new String(controlPayload, 0, length, StandardCharsets.UTF_8))
                                .getBooleanValue("enabled");
                        ScreenCaptureService.setAudio(App.getInstance(), on);
                        android.util.Log.d("ScreenCastSender", "audio by peer on=" + on);
                    } catch (Exception ignored) {
                    }
                } else if (type == ScreenCastProtocol.TYPE_STOP) {
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        close(false);
    }

    private static void readFully(java.io.InputStream in, byte[] target, int length)
            throws IOException {
        int offset = 0;
        while (offset < length) {
            int read = in.read(target, offset, length - offset);
            if (read < 0) {
                throw new IOException("EOF");
            }
            offset += read;
        }
    }

    /** 协议里的 int 是 DataOutputStream.writeInt 的大端序 */
    private static int bigEndianInt(byte[] b, int at) {
        return ((b[at] & 0xff) << 24) | ((b[at + 1] & 0xff) << 16)
                | ((b[at + 2] & 0xff) << 8) | (b[at + 3] & 0xff);
    }

    /**
     * 结束会话并停掉采集。
     */
    public void close(boolean notifyPeer) {
        if (!running) {
            return;
        }
        running = false;
        synchronized (queueLock) {
            queue.clear();
            queueLock.notifyAll();
        }
        if (notifyPeer) {
            try {
                synchronized (writeLock) {
                    out.writeInt(ScreenCastProtocol.TYPE_STOP);
                    out.writeInt(0);
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }
        boolean wasCurrent = current == this;
        // 只有仍代表当前会话时才动全局资源：旧会话的 readLoop 可能晚到，
        // 盲目 setRawSink(null) / stop 采集服务会把刚建立的新会话一起拆掉
        if (wasCurrent) {
            StreamManager.getScreen().setRawSink(null);
            TouchController.get().resetCastGestures();
        }
        StreamManager.getScreen().removeListener(streamListener);
        if (reader != null) {
            reader.interrupt();
        }
        if (sendThread != null) {
            sendThread.interrupt();
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        if (wasCurrent) {
            current = null;
            Context context = App.getInstance();
            if (context != null) {
                // 会话结束不等于用户不要再投：是否保留录屏授权由保活设置决定
                ScreenCaptureService.releaseSession(context);
            }
        }
    }

    public static boolean isActive() {
        return current != null;
    }

    public static Device currentTarget() {
        ScreenCastSender sender = current;
        return sender == null ? null : sender.target;
    }

    /** 当前投屏会话的对端展示名；没有会话返回 null */
    public static String currentPeerLabel() {
        ScreenCastSender sender = current;
        return sender == null ? null : sender.peerLabel;
    }

    /** 一个待发送的协议帧 */
    private static final class Frame {
        final int type;
        final byte[] payload;
        final boolean key;
        /** 上线后的字节数：类型 4 + 长度 4 + 载荷 */
        final int wireSize;

        Frame(int type, byte[] payload, boolean key) {
            this.type = type;
            this.payload = payload;
            this.key = key;
            this.wireSize = 8 + payload.length;
        }
    }
}
