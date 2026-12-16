package com.fgsqw.lanshare.stream;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.App;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.constants.ScreenCastProtocol;
import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 软件内投屏的接收端会话：从一条已经完成 V5 握手的 TCP 连接读裸流，
 * 直接交给 MediaCodec 硬解并渲染到 {@link Surface}，音频交给 AudioTrack。
 * <p>与网页端最大的差别：这里没有任何主动缓冲。收到一帧解一帧、解完立即送显示，
 * 端到端只受采集、编码、网络和解码本身限制，理论上是这套采集管线的延迟下限。</p>
 * <p>同一条连接反向写触控事件，供发送端注入手势。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class ScreenCastReceiver {

    private static final String VIDEO_MIME = "video/avc";
    private static final String AUDIO_MIME = "audio/mp4a-latm";

    private final Socket socket;
    private final CustomDataInputStream in;
    private final CustomDataOutputStream out;

    private volatile boolean running = true;
    private Surface surface;
    private int videoWidth;
    private int videoHeight;
    private byte[] videoConfig;
    private int audioSampleRate = 48000;
    private int audioChannels = 2;

    private MediaCodec videoDecoder;
    private MediaCodec audioDecoder;
    private AudioTrack audioTrack;
    /** ByteBuffer 输出模式下由我们自己把 YUV 画到界面的 Surface */
    private GlYuvRenderer glRenderer;
    /** 界面 TextureView 的实际显示尺寸：GL 要把整帧缩放到这里，不能用码流尺寸 */
    private volatile int renderW;
    private volatile int renderH;

    private Thread readThread;
    private Thread audioThread;
    /**
     * 音频单独一个线程：{@code AudioTrack.write} 是阻塞的，会在读取线程里按播放速度卡住，
     * 一旦音频写慢了几十毫秒，后面的视频帧就全被拖住。音频解耦出去后读取线程只做视频，
     * 画面延迟不再受声音影响；队列满就丢旧帧，宁可声音卡一下也不能让音画越差越远。
     */
    private final java.util.concurrent.LinkedBlockingQueue<AudioFrame> audioQueue =
            new java.util.concurrent.LinkedBlockingQueue<>();
    /** 4 帧 AAC ≈ 85ms。旧值 16 帧≈340ms，光这个队列就能让声音比画面慢小半秒 */
    private static final int AUDIO_QUEUE_LIMIT = 4;
    private final Object audioLock = new Object();
    /** 最近一帧视频的发送端时间戳：音视频共用发送端 MONOTONIC 基准，用来做音画对齐 */
    private volatile long latestVideoPtsUs;
    /** 音频比画面允许落后的上限，超过就丢掉旧声音往前追 */
    private static final long AUDIO_SYNC_TOLERANCE_US = 120_000L;
    /** AudioTrack 缓冲水位上限，超过就 flush 追赶（正常低延迟缓冲约 20~50ms） */
    private static final long AUDIO_LAG_CATCHUP_MS = 120L;
    private static final long AUDIO_CATCHUP_INTERVAL_MS = 500L;
    private long lastCatchUpAt;
    private long audioWrittenFrames;
    private int audioSyncDropped;
    private long audioLagMs;
    /** 音质诊断：非阻塞写被截断次数、削波样本数、相邻样本突变数 */
    private int audioShortWrites;
    private long audioClipSamples;
    private long audioTotalSamples;
    private long audioJumps;

    /**
     * 反向写（触控、关键帧请求、结束帧）也从界面线程解耦：UI 线程只入队，绝不做 socket 写，
     * 否则轻则掉帧重则直接 NetworkOnMainThreadException。
     * <p>队列用自身做锁：界面线程入队，写线程一次取空、攒一批一次性发出。</p>
     */
    private final java.util.ArrayDeque<OutFrame> outQueue = new java.util.ArrayDeque<>();
    /** 队列里还压着多少帧触摸采样，触摸的积压判定只看它，不被别的帧干扰 */
    private int outTouchDepth;
    /**
     * 触摸积压上限（帧）。
     * <p>8 帧约等于 130ms 的原始采样。正常网络下永远碰不到：写线程一有东西就发，
     * 队列基本是空的。真攒到这里，说明 socket 已经堵住或者对端处理不过来，
     * 继续堆只会让被控端在"你已经松手之后"才收到那串过期点，
     * 摸起来就是拖影和事后滑动 —— 这时候扔最旧的 move 才是对的。</p>
     */
    private static final int OUT_TOUCH_LIMIT = 8;
    /** 整条反向队列的硬上限，防止对端断线后无限涨内存 */
    private static final int OUT_QUEUE_HARD_LIMIT = 512;
    /** 一次 write 最多攒几帧、攒多少字节：攒批只为少几次 syscall，绝不为了攒而等 */
    private static final int WRITE_BATCH_FRAMES = 32;
    private static final int WRITE_BATCH_BYTES = 256 * 1024;
    /** 写线程空转时的唤醒间隔，正常靠入队 notify，这里只是兜底 */
    private static final int WRITE_WAKE_MS = 30;
    private Thread writerThread;

    /** 首帧关键帧前的帧要丢掉，否则解码器会直接报错 */
    private boolean videoStarted;
    private boolean audioStarted;
    /** 诊断：AAC 帧是否真的解出来写进 AudioTrack，每秒一行；peak 用于区分静音帧 */
    private int audioPlayedFrames;
    private long audioLogAt;
    private int audioPeak;
    /**
     * 参考链断了（漏掉过 P 帧 / 输入缓冲不够）就置位，之后只等下一个关键帧再喂，
     * 否则一路都是花的。硬丢中间的 P 帧比丢整段到关键帧更难看。
     */
    private boolean needKeyFrame;
    private int fpsFrames;
    /** 真正提交给显示层的帧数：和 fpsFrames（喂进解码的帧）对照，
     *  两者差得多就说明卡在排期/显示，而不是收包或解码 */
    private int shownFrames;
    private long lastFpsAt;
    /**
     * 解码器输出侧诊断计数，每秒随 fps 一行打出：
     * dqOut=拿到有效输出缓冲的次数，dqTry=TRY_AGAIN_LATER 次数，
     * dqEmpty=info.size<=0 的次数（Surface 输出模式下这很正常，不能当空帧丢）。
     * 用来一锤定音区分"解码器不吐帧"和"我们自己把帧丢了"。
     */
    private int dqOutFrames;
    private int dqTryFrames;
    private int dqEmptyFrames;
    private int dqInFailFrames;
    /** 输出帧 PTS 落后本机时钟的最大量，以及 releaseOutputBuffer 的最大耗时 */
    private long maxPtsGapUs;
    private long maxReleaseMs;
    /** 收帧/丢帧统计，供每秒一行的日志使用 */
    private int recvFrames;
    private long recvAt;
    private int droppedFrames;
    private int skippedFrames;
    private long lastKeyRequestAt;

    /** 是否打过 PTS 基准日志；PTS 用帧到达时刻，需要保证单调不减 */
    private boolean ptsBaseSet;
    private long remotePtsBaseUs;
    private long lastMediaPtsUs;
    /** 上一帧输出 PTS，用于统计解码器实际吐帧间隔 */
    private long lastOutPtsUs;
    private final MediaCodec.BufferInfo outputInfo = new MediaCodec.BufferInfo();
    private long audioBasePtsUs;
    private long audioPlayedUs;
    private long audioInputPtsUs;

    private final OnStateListener listener;

    public interface OnStateListener {
        void onSize(int width, int height);

        void onError(String message);

        void onStopped();

        /** 发送端无障碍服务（反向控制能力）是否可用，供观看页提示用户 */
        default void onControlState(boolean enabled) {
        }

        /**
         * 发送端的指针输入模型：{@code "touch"} / {@code "cursor"}，老版本不发这个字段。
         * <p>观看页拿它区分"对面是手机还是电脑"——{@code cursor} 才有鼠标指针（触摸板）模式，
         * 安卓导航键那排按钮则相反只在 {@code touch} 时才显示。</p>
         */
        default void onInputModel(String model) {
        }
    }

    public ScreenCastReceiver(Socket socket, CustomDataInputStream in, CustomDataOutputStream out,
                              OnStateListener listener) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.listener = listener;
    }

    /**
     * 界面尺寸（TextureView 的显示尺寸）变化时同步给 GL 渲染器。
     * 不这么做的话 GL 按码流原始像素画，超出 view 的部分直接被屏幕裁掉。
     */
    public void setRenderSize(int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        renderW = w;
        renderH = h;
        GlYuvRenderer r = glRenderer;
        if (r != null) {
            r.setViewportSize(w, h);
        }
        android.util.Log.d("ScreenCastReceiver", "render size " + w + "x" + h
                + " video=" + videoWidth + "x" + videoHeight);
    }

    /** 由界面在 TextureView 的 SurfaceTexture 就绪时调用 */
    public void attachSurface(Surface surface) {
        this.surface = surface;
        android.util.Log.d("ScreenCastReceiver", "surface attached valid="
                + (surface != null && surface.isValid()) + " config="
                + (videoConfig == null ? -1 : videoConfig.length) + " size="
                + videoWidth + "x" + videoHeight);
        tryStartVideo();
    }

    /**
     * 界面离开前台时释放视频解码器，但保留连接和读取线程：
     * 回来时 Surface 重建，按缓存的 SPS/PPS 重新 configure，画面接着来。
     */
    public void detachSurface() {
        releaseVideo();
        this.surface = null;
    }

    public void start() {
        try {
            // 裸流是实时帧：Nagle 攒包会多出几十毫秒，并且把一帧拆两段到达
            socket.setTcpNoDelay(true);
            socket.setReceiveBufferSize(512 * 1024);
        } catch (Exception ignored) {
        }
        audioThread = new Thread(this::audioLoop, "screen-cast-audio");
        audioThread.start();
        writerThread = new Thread(this::writeLoop, "screen-cast-recv-out");
        writerThread.start();
        readThread = new Thread(this::readLoop, "screen-cast-recv");
        readThread.start();
    }

    /** 反向帧只在 UI 线程入队，真正的写在这里做 */
    private void writeLoop() {
        java.util.ArrayList<OutFrame> batch = new java.util.ArrayList<>();
        try {
            while (true) {
                synchronized (outQueue) {
                    while (outQueue.isEmpty()) {
                        if (!running) {
                            return;   // 会话结束且没有待发的帧
                        }
                        outQueue.wait(WRITE_WAKE_MS);
                    }
                    int bytes = 0;
                    while (!outQueue.isEmpty() && batch.size() < WRITE_BATCH_FRAMES
                            && bytes < WRITE_BATCH_BYTES) {
                        OutFrame f = outQueue.pollFirst();
                        if (f.staleDropable) {
                            outTouchDepth--;
                        }
                        batch.add(f);
                        bytes += f.data.length;
                    }
                }
                // 攒到的这批一次发出去：一帧一次 syscall 时，触摸是几十毫秒一个的
                // 小包，光 syscall 就把写线程 own 住了，结束帧还得排在尾巴后面等
                synchronized (out) {
                    for (int i = 0, n = batch.size(); i < n; i++) {
                        out.write(batch.get(i).data);
                    }
                    out.flush();
                }
                batch.clear();
                synchronized (outQueue) {
                    if (!running && outQueue.isEmpty()) {
                        return;   // 停止前投进来的帧（含结束帧）已经全部发出去了
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // 对端已经断了，读线程那边会收到 EOF 并收尾
        }
    }

    private void enqueueOut(int type, byte[] payload) {
        enqueueOut(type, payload, false);
    }

    /**
     * 投递一帧反向数据。
     *
     * @param touchMove 这帧是否只是"手指移动"的采样点。是的话，写线程追不上时允许丢掉
     *                  队列里最旧的同类帧；begin/end 永不参与丢弃 —— 少一个抬手点
     *                  等于被控端有一根手指永远按着，那比丢一个中间点严重得多。
     */
    private void enqueueOut(int type, byte[] payload, boolean touchMove) {
        ByteBuffer frame = ByteBuffer.allocate(8 + payload.length);
        frame.putInt(type).putInt(payload.length).put(payload);
        OutFrame f = new OutFrame(frame.array(), touchMove);
        synchronized (outQueue) {
            while (outQueue.size() >= OUT_QUEUE_HARD_LIMIT) {
                // 硬上限（只有对端断掉才会走到）：先扔最旧的 move，没有了就丢队头
                if (!dropOldestMoveLocked()) {
                    OutFrame gone = outQueue.pollFirst();
                    if (gone != null && gone.staleDropable) {
                        outTouchDepth--;
                    }
                }
            }
            if (touchMove) {
                while (outTouchDepth >= OUT_TOUCH_LIMIT) {
                    if (!dropOldestMoveLocked()) {
                        return;   // 队列里只剩 begin/end，宁可不发这帧也不能挖洞
                    }
                }
                outTouchDepth++;
            }
            outQueue.offerLast(f);
            outQueue.notifyAll();
        }
    }

    /** 丢掉队列里最旧的一帧可丢弃 move，没有则返回 false（调用方需持有 outQueue 锁） */
    private boolean dropOldestMoveLocked() {
        for (java.util.Iterator<OutFrame> it = outQueue.iterator(); it.hasNext(); ) {
            if (it.next().staleDropable) {
                it.remove();
                outTouchDepth--;
                return true;
            }
        }
        return false;
    }

    private void readLoop() {
        try {
            while (running) {
                int type = in.readInt();
                int length = in.readInt();
                if (length < 0 || length > 32 * 1024 * 1024) {
                    throw new IOException("非法帧长度 " + length);
                }
                byte[] payload = new byte[length];
                readFully(in, payload);
                dispatch(type, payload);
            }
        } catch (Exception e) {
            if (running) {
                String msg = e.getMessage();
                // EOFException 没有 message，对端关连接就是这种情况；别让用户以为是解码出错
                notifyError(msg == null || msg.isEmpty() ? App.getResString(R.string.cast_peer_ended) : msg);
            }
        } finally {
            release();
            if (listener != null) {
                listener.onStopped();
            }
        }
    }

    private void dispatch(int type, byte[] payload) throws Exception {
        ByteBuffer buffer = ByteBuffer.wrap(payload);
        switch (type) {
            case ScreenCastProtocol.TYPE_VIDEO_CONFIG: {
                int w = buffer.getInt();
                int h = buffer.getInt();
                byte[] config = new byte[buffer.remaining()];
                buffer.get(config);
                // 分辨率变了（发送端旋转屏幕会重发配置）必须重建解码器，否则画面直接花掉
                if (videoDecoder != null && (w != videoWidth || h != videoHeight)) {
                    releaseVideo();
                }
                videoWidth = w;
                videoHeight = h;
                videoConfig = config;
                android.util.Log.d("ScreenCastReceiver", "config " + describeNals(config));
                if (listener != null) {
                    listener.onSize(w, h);
                }
                tryStartVideo();
                break;
            }
            case ScreenCastProtocol.TYPE_VIDEO_FRAME: {
                boolean keyFrame = buffer.get() != 0;
                long ptsUs = buffer.getLong();
                byte[] annexB = new byte[buffer.remaining()];
                buffer.get(annexB);
                latestVideoPtsUs = ptsUs;
                logFrameShape(annexB, keyFrame, ptsUs);
                logRecvFrame();
                feedVideo(annexB, keyFrame, ptsUs);
                break;
            }
            case ScreenCastProtocol.TYPE_AUDIO_CONFIG: {
                audioSampleRate = buffer.getInt();
                audioChannels = buffer.getInt();
                byte[] asc = new byte[buffer.remaining()];
                buffer.get(asc);
                startAudio(asc);
                break;
            }
            case ScreenCastProtocol.TYPE_AUDIO_FRAME: {
                long ptsUs = buffer.getLong();
                byte[] aac = new byte[buffer.remaining()];
                buffer.get(aac);
                // 只入队，不在这里解码：让读取线程永远只被视频占用
                if (audioStarted && aac.length > 0) {
                    if (audioQueue.size() >= AUDIO_QUEUE_LIMIT) {
                        // 丢最旧的：实时流宁可跳一下声音，也不能让音画越差越远
                        audioQueue.poll();
                    }
                    audioQueue.offer(new AudioFrame(aac, ptsUs));
                }
                break;
            }
            case ScreenCastProtocol.TYPE_CONTROL_STATUS: {
                JSONObject status = JSONObject.parseObject(
                        new String(payload, StandardCharsets.UTF_8));
                boolean enabled = status != null && status.getBooleanValue("enabled");
                String model = status == null ? null : status.getString("input");
                android.util.Log.d("ScreenCastReceiver", "control status enabled=" + enabled
                        + " input=" + model);
                if (listener != null) {
                    listener.onControlState(enabled);
                    if (model != null && model.length() > 0) {
                        listener.onInputModel(model);
                    }
                }
                break;
            }
            case ScreenCastProtocol.TYPE_STOP:
                running = false;
                break;
            default:
                // 未知帧直接跳过，向前兼容后续版本的扩展
                break;
        }
    }

    private int frameShapeCount;
    private long lastFrameRemotePtsUs;

    /**
     * 诊断：打印收到的裸帧结构，用来对比不同发送端编码器吐出的 NAL 格式。
     * 每 20 帧一行：长度、是否关键帧、远端 PTS 间隔、前 12 字节、所有 NAL 的类型。
     * 如果前缀不是 00 00 00 01 / 00 00 01，说明编码器给的是 AVCC 长度前缀而不是 Annex-B，
     * 解码器会认不出 NAL，表现为输入照收、输出缓冲永远不吐。
     */
    private void logFrameShape(byte[] data, boolean keyFrame, long ptsUs) {
        if (frameShapeCount++ % 20 != 0) {
            return;
        }
        long gap = lastFrameRemotePtsUs > 0 ? ptsUs - lastFrameRemotePtsUs : 0;
        lastFrameRemotePtsUs = ptsUs;
        android.util.Log.d("ScreenCastReceiver", "frame len=" + data.length
                + " key=" + keyFrame + " pts=" + ptsUs + " gapUs=" + gap
                + " " + describeNals(data));
    }

    /** 列出起始码位置和各 NAL 类型，另附头部 hex 便于判断是不是 Annex-B */
    private static String describeNals(byte[] data) {
        StringBuilder hex = new StringBuilder("head=");
        for (int i = 0; i < Math.min(12, data.length); i++) {
            hex.append(String.format("%02x", data[i] & 0xff));
        }
        StringBuilder nals = new StringBuilder("nals=");
        int count = 0;
        for (int i = 0; i + 3 < data.length && count < 12; ) {
            boolean four = data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1;
            boolean three = !four && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1;
            if (!four && !three) {
                i++;
                continue;
            }
            int pos = i + (four ? 4 : 3);
            if (pos < data.length) {
                nals.append('[').append(i).append(':')
                        .append(data[pos] & 0x1f).append(']');
                count++;
            }
            i = pos + 1;
        }
        if (count == 0) {
            nals.append("NO_START_CODE");
        }
        return hex + " " + nals;
    }

    /** 每秒报一次收到的帧率：和发送端 send fps 对照，一眼看出是网络还是解码的问题 */
    private void logRecvFrame() {
        recvFrames++;
        long now = SystemClock.elapsedRealtime();
        if (recvAt == 0) {
            recvAt = now;
            return;
        }
        if (now - recvAt >= 1000) {
            android.util.Log.d("ScreenCastReceiver", "recv fps="
                    + (recvFrames * 1000 / (now - recvAt)) + " drop=" + droppedFrames
                    + " skip=" + skippedFrames);
            recvFrames = 0;
            droppedFrames = 0;
            skippedFrames = 0;
            recvAt = now;
        }
    }

    /** 高通私有低延迟解码开关，官方 QCOM V4L2 扩展里注册过，c2.qti.* / OMX.qcom.* 才认 */
    private static final String QTI_LOW_LATENCY = "vendor.qti-ext-dec-low-latency.enable";
    /** 用最朴素的 MediaFormat 配置解码器，不加任何厂商/低延迟参数 */
    private static final boolean MINIMAL_FORMAT = true;
    /**
     * 高通在 /vendor/etc/media_codecs.xml 里为实时场景单独注册的低延迟解码器
     * （别名 OMX.qcom.video.decoder.avc.low_latency）。普通的 c2.qti.avc.decoder
     * 是给"播放"用的，会攒帧并按 1~2 秒节奏吐输出缓冲；投屏必须用这个实现，
     * 光靠 MediaFormat 的低延迟参数改不掉播放器的排期策略。
     */
    private static final String FORCED_DECODER = "c2.qti.avc.decoder.low_latency";

    /** 视频参数和 Surface 都齐了才能建解码器；每次重连都要重建 */
    private synchronized void tryStartVideo() {
        if (videoDecoder != null || surface == null || videoConfig == null || videoWidth <= 0) {
            return;
        }
        boolean vendor = true;
        try {
            videoDecoder = openDecoder(true);
        } catch (Exception e) {
            // 私有参数被整个 format 拒绝时，撤掉它按同一套参数重建（QCOM 官方建议的回退）
            android.util.Log.w("ScreenCastReceiver", "qti low-latency rejected: " + e);
            releaseVideo();
            vendor = false;
            try {
                videoDecoder = openDecoder(false);
            } catch (Exception e2) {
                notifyError(App.getResString(R.string.cast_video_decoder_failed, e2.getMessage()));
                return;
            }
        }
        android.util.Log.d("ScreenCastReceiver", "decoder start name=" + videoDecoder.getName()
                + " size=" + videoWidth + "x" + videoHeight
                + " surfaceValid=" + (surface != null && surface.isValid())
                + " vendorLL=" + vendor
                + " accepted=" + (videoDecoder.getInputFormat().containsKey(QTI_LOW_LATENCY)));
        logDecoderColor();
    }

    private MediaCodec openDecoder(boolean vendor) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(VIDEO_MIME, videoWidth, videoHeight);
        // 标准 AVC 解码器期望 csd-0=SPS、csd-1=PPS，各自带起始码。
        // 发送端给的是拼在一起的 Annex-B，且部分编码器（c2.qti.avc.encoder）会一次输出
        // 两套参数集：SPS,SPS,PPS,PPS。旧写法固定取 nals[0]/nals[1]，会把第二个 SPS
        // 当成 PPS，解码器拿不到真正的 PPS，表现为输入 60fps、输出缓冲每秒只吐 1 帧
        // （正是"一秒一帧"）。这里按 NAL 类型挑，多余的重复参数集直接忽略。
        java.util.List<byte[]> nals = splitAnnexB(videoConfig);
        byte[] sps = null;
        byte[] pps = null;
        for (byte[] nal : nals) {
            if (nal.length == 0) {
                continue;
            }
            int type = nal[0] & 0x1f;
            if (type == 7 && sps == null) {
                sps = withStartCode(nal);
            } else if (type == 8 && pps == null) {
                pps = withStartCode(nal);
            }
        }
        android.util.Log.d("ScreenCastReceiver", "decoder csd nals=" + nals.size()
                + " sps=" + (sps == null ? -1 : sps.length)
                + " pps=" + (pps == null ? -1 : pps.length));
        if (sps != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            if (pps != null) {
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            }
        } else {
            // 没解析出 SPS：整段交回去，让解码器自己尽力处理
            format.setByteBuffer("csd-0", ByteBuffer.wrap(videoConfig));
        }
        // 关键：解码器不接管任何 Surface，输出普通 ByteBuffer。
        // configure(format, surface, ...) 在部分 120Hz MIUI/高通设备上会被厂商 render
        // 排期扣住输出缓冲（每秒只吐 1 帧），所有低延迟参数/显示模式开关都压不住它。
        // ByteBuffer 模式下 dequeueOutputBuffer 立即返回、releaseOutputBuffer 立即归还，
        // 画面改由 GlYuvRenderer 自己按到达节奏画到界面的 Surface。
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        // 实验：此前为了"低延迟"陆续塞进来的 KEY_LOW_LATENCY / KEY_PRIORITY /
        // KEY_OPERATING_RATE(32767) / KEY_FRAME_RATE / max-fps-to-decoder / vendor 私有 key，
        // 在 c2.qti.avc.decoder 上反而让输出缓冲被扣住（dqOut=0，每秒只吐 1 帧）。
        // 这一轮全部撤掉，用最朴素的 format 验证是不是参数组合把厂商解码器
        // 推进了攒帧/排期模式。
        if (!MINIMAL_FORMAT) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            setIntQuietly(format, MediaFormat.KEY_PRIORITY, 0);
            setFloatQuietly(format, MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
            setIntQuietly(format, MediaFormat.KEY_FRAME_RATE, 60);
            setIntQuietly(format, "max-fps-to-decoder", 60);
            if (vendor) {
                setIntQuietly(format, QTI_LOW_LATENCY, 1);
            }
        }
        // 这里绝对不要写 KEY_COLOR_STANDARD / KEY_COLOR_TRANSFER / KEY_COLOR_RANGE。
        // 它们对解码器不是"怎么解"的输入参数，而是给输出 buffer 打 dataspace，
        // SurfaceFlinger 会再按这个 dataspace 做一次色彩转换：码流明明声明 limited，
        // 这里强制 FULL，白就被推成青绿、亮部直接饱和，而系统 UI 不受影响。
        // 列出所有 AVC 解码器，方便对照哪个实现有攒帧问题
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (info.isEncoder()) {
                continue;
            }
            for (String t : info.getSupportedTypes()) {
                if (t.equalsIgnoreCase(VIDEO_MIME)) {
                    android.util.Log.d("ScreenCastReceiver", "avc decoder: " + info.getName());
                }
            }
        }
        MediaCodec codec = null;
        if (!FORCED_DECODER.isEmpty()) {
            try {
                codec = MediaCodec.createByCodecName(FORCED_DECODER);
            } catch (Exception e) {
                // 别的机型没有这个高通专用实现，必须回退到系统默认解码器
                android.util.Log.w("ScreenCastReceiver", "low latency decoder unavailable: " + e);
            }
        }
        if (codec == null) {
            codec = MediaCodec.createDecoderByType(VIDEO_MIME);
        }
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            return codec;
        } catch (Exception e) {
            codec.release();
            throw e;
        }
    }

    private static void setIntQuietly(MediaFormat format, String key, int value) {
        try {
            format.setInteger(key, value);
        } catch (Throwable ignored) {
        }
    }

    private static void setFloatQuietly(MediaFormat format, String key, float value) {
        try {
            format.setFloat(key, value);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 打印解码器实际生效的色彩参数，和发送端 {@link H264SpsParser} 的输出对照。
     * 两边只要有一项不一致，就说明码流声明和播放端理解对不上，色差就是这么来的。
     */
    private void logDecoderColor() {
        try {
            MediaFormat in = videoDecoder.getInputFormat();
            MediaFormat out = videoDecoder.getOutputFormat();
            android.util.Log.d("ScreenCastReceiver", "decoder in  " + colorOf(in));
            android.util.Log.d("ScreenCastReceiver", "decoder out " + colorOf(out));
        } catch (Exception e) {
            android.util.Log.d("ScreenCastReceiver", "读取解码器色彩参数失败: " + e);
        }
    }

    private static String colorOf(MediaFormat format) {
        if (format == null) {
            return "null";
        }
        return "size=" + format.getInteger("width", -1) + "x" + format.getInteger("height", -1)
                + " color-standard=" + valueOf(format, MediaFormat.KEY_COLOR_STANDARD)
                + " color-transfer=" + valueOf(format, MediaFormat.KEY_COLOR_TRANSFER)
                + " color-range=" + valueOf(format, MediaFormat.KEY_COLOR_RANGE)
                + " color-format=" + valueOf(format, MediaFormat.KEY_COLOR_FORMAT);
    }

    private static String valueOf(MediaFormat format, String key) {
        try {
            if (!format.containsKey(key)) {
                return "未设置";
            }
            Object value = format.getInteger(key);
            return String.valueOf(value);
        } catch (Exception e) {
            return "?";
        }
    }

    /** 按 4/3 字节起始码切出每个 NAL，忽略空块 */
    private static java.util.List<byte[]> splitAnnexB(byte[] data) {
        java.util.List<byte[]> nals = new java.util.ArrayList<>();
        if (data == null) {
            return nals;
        }
        int start = -1;
        int i = 0;
        while (i + 3 < data.length) {
            boolean fourByte = data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1;
            boolean threeByte = !fourByte && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1;
            if (fourByte || threeByte) {
                if (start >= 0) {
                    int len = i - start;
                    if (len > 0) {
                        byte[] nal = new byte[len];
                        System.arraycopy(data, start, nal, 0, len);
                        nals.add(nal);
                    }
                }
                i += fourByte ? 4 : 3;
                start = i;
                continue;
            }
            i++;
        }
        if (start >= 0 && start < data.length) {
            byte[] nal = new byte[data.length - start];
            System.arraycopy(data, start, nal, 0, nal.length);
            nals.add(nal);
        }
        return nals;
    }

    private static byte[] withStartCode(byte[] nal) {
        byte[] out = new byte[nal.length + 4];
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    private synchronized void feedVideo(byte[] annexB, boolean keyFrame, long ptsUs) {
        MediaCodec decoder = videoDecoder;
        if (decoder == null) {
            return;
        }
        if (!keyFrame && !videoStarted) {
            // 首帧必须是关键帧，否则解码器解不出来还会刷错误
            return;
        }
        if (!keyFrame && needKeyFrame) {
            // 已经漏过参考帧，继续喂只会一直花屏，等下一个关键帧重新建立参考链
            return;
        }
        try {
            // 非阻塞取输入缓冲：解码器忙就让这一帧走"丢帧 + 要关键帧"，
            // 绝不在这里睡——睡在收包线程上就等于让 TCP 窗口积压，延迟立刻涨起来
            int index = decoder.dequeueInputBuffer(0);
            if (index < 0) {
                drainVideo(decoder);
                index = decoder.dequeueInputBuffer(4_000);
            }
            if (index < 0) {
                dqInFailFrames++;
                droppedFrames++;
                if (!keyFrame) {
                    needKeyFrame = true;
                }
                requestKeyFrame();
                return;
            }
            ByteBuffer input = decoder.getInputBuffer(index);
            if (input == null || input.capacity() < annexB.length) {
                // 缓冲区装不下（极少见）：必须把 buffer 还回去，否则解码器很快就没输入缓冲了。
                // 空帧要带 DECODE_ONLY，告诉解码器"这里没有数据，只是还缓冲"，
                // 不能当普通空帧排队，否则部分实现会解出坏参考帧。
                // 0x20 = BUFFER_FLAG_DECODE_ONLY（该常量在部分 SDK 里未公开，直接写字面值）
                decoder.queueInputBuffer(index, 0, 0, toRenderPts(ptsUs), 0x20);
                droppedFrames++;
                needKeyFrame = true;
                requestKeyFrame();
                return;
            }
            input.clear();
            input.put(annexB);
            // PTS 必须换成本机时间轴：直接用发送端的 PTS，解码器会把它当成
            // "未来 N 天的一帧"，按最大等待窗口卡住，每帧等 1.8~2.5 秒
            decoder.queueInputBuffer(index, 0, annexB.length, toRenderPts(ptsUs), 0);
            drainVideo(decoder);
            videoStarted = true;
            needKeyFrame = false;
            // 每秒报一次实际解码帧率：和发送端 send fps 对照，一眼看出瓶颈在收包还是解码
            long now = SystemClock.elapsedRealtime();
            fpsFrames++;
            if (lastFpsAt == 0) {
                lastFpsAt = now;
            } else if (now - lastFpsAt >= 1000) {
                long span = now - lastFpsAt;
                android.util.Log.d("ScreenCastReceiver", "decode fps="
                        + (fpsFrames * 1000 / span) + " show="
                        + (shownFrames * 1000 / span) + " size="
                        + videoWidth + "x" + videoHeight + " skip=" + skippedFrames
                        + " dqOut=" + (dqOutFrames * 1000 / span)
                        + " dqTry=" + (dqTryFrames * 1000 / span)
                        + " dqEmpty=" + (dqEmptyFrames * 1000 / span)
                        + " dqInFail=" + dqInFailFrames
                        + " gapMax=" + (maxPtsGapUs / 1000) + "ms"
                        + " relMax=" + maxReleaseMs + "ms"
                        + " surf=" + (surface != null && surface.isValid()));
                fpsFrames = 0;
                shownFrames = 0;
                dqOutFrames = 0;
                dqTryFrames = 0;
                dqEmptyFrames = 0;
                dqInFailFrames = 0;
                maxPtsGapUs = 0;
                maxReleaseMs = 0;
                lastFpsAt = now;
            }
        } catch (Exception e) {
            notifyError(App.getResString(R.string.cast_video_decode_failed, e.getMessage()));
        }
    }

    /**
     * 排空解码输出：每帧立刻释放、按 vsync 显示，只丢已经过期的帧。
     * <p>这里踩过两个坑，都表现为"两端 60fps、画面却一秒一帧"：</p>
     * <ol>
     *   <li>曾经"只留最新一帧、旧的直接丢"：解码器一次 {@code dequeueOutputBuffer}
     *       常常成批吐帧，于是每批只剩最后一帧被显示。</li>
     *   <li>曾经用 {@code releaseOutputBuffer(index, renderNs)} 传未来时刻：MediaCodec
     *       会扣住 output buffer 等到那一刻，缓冲很快被占满，263 次取输出只成功 4 次。</li>
     * </ol>
     * <p>输入 PTS 已换成 0 起始媒体时间，所以这里不再做"过期"判断：低延迟链路里
     * 帧都是即时到达的，拿到就显示。</p>
     */
    private void drainVideo(MediaCodec decoder) {
        while (true) {
            int index = decoder.dequeueOutputBuffer(outputInfo, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                dqTryFrames++;
                break;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = decoder.getOutputFormat();
                android.util.Log.d("ScreenCastReceiver", "decoder out " + colorOf(f)
                        + " stride=" + intOf(f, MediaFormat.KEY_STRIDE)
                        + " slice=" + intOf(f, MediaFormat.KEY_SLICE_HEIGHT)
                        + " colorFormat=" + intOf(f, MediaFormat.KEY_COLOR_FORMAT));
                ensureGlRenderer(f);
                continue;
            }
            if (index < 0) {
                continue;
            }
            dqOutFrames++;
            long ptsUs = outputInfo.presentationTimeUs;
            if (lastOutPtsUs > 0 && ptsUs - lastOutPtsUs > maxPtsGapUs) {
                maxPtsGapUs = ptsUs - lastOutPtsUs;
            }
            lastOutPtsUs = ptsUs;
            if (outputInfo.size <= 0) {
                dqEmptyFrames++;
            } else if ((outputInfo.flags & (MediaCodec.BUFFER_FLAG_CODEC_CONFIG | 0x20)) == 0) {
                ensureGlRenderer(null);
                ByteBuffer buf = decoder.getOutputBuffer(index);
                if (buf != null && glRenderer != null) {
                    // 复制一帧交给 GL 线程（YUV420Flexible，通常 NV12 半平面 + 对齐 padding）
                    glRenderer.onFrame(buf, outputInfo.offset, outputInfo.size);
                    shownFrames++;
                }
            }
            // ByteBuffer 模式：立刻归还，解码器不参与任何显示排期
            long t0 = System.nanoTime();
            decoder.releaseOutputBuffer(index, false);
            long costMs = (System.nanoTime() - t0) / 1_000_000L;
            if (costMs > maxReleaseMs) {
                maxReleaseMs = costMs;
            }
        }
    }

    private static int intOf(MediaFormat f, String key) {
        try {
            return f.containsKey(key) ? f.getInteger(key) : -1;
        } catch (Throwable e) {
            return -1;
        }
    }

    /** 用解码器给出的真实 stride/slice-height 建 GL 纹理，避免 16/32 对齐 padding 错位 */
    private void ensureGlRenderer(MediaFormat f) {
        if (glRenderer != null || surface == null || videoWidth <= 0) {
            return;
        }
        int stride = intOf(f, MediaFormat.KEY_STRIDE);
        int slice = intOf(f, MediaFormat.KEY_SLICE_HEIGHT);
        if (stride < videoWidth) {
            stride = (videoWidth + 15) & ~15;
        }
        if (slice < videoHeight) {
            slice = videoHeight;
        }
        glRenderer = new GlYuvRenderer(surface);
        if (!glRenderer.start(videoWidth, videoHeight, stride, slice, renderW, renderH)) {
            android.util.Log.w("ScreenCastReceiver", "GL YUV renderer 不可用");
            glRenderer.stop();
            glRenderer = null;
        }
    }

    /**
     * 实时流用<b>帧到达本机时刻</b>作为显示时间戳。
     * <p>AOSP 对 {@code releaseOutputBuffer(index, renderTimestampNs)} 的要求是时间戳必须
     * 落在当前 {@link System#nanoTime()} 的 1 秒内，否则 Surface 会按异常时间戳处理、
     * 且"缓冲区在时间戳过去且不再被 Surface 使用之前不会返回给编解码器，缓冲区按顺序
     * 处理会阻塞后续帧"——实测就是精确的 1000ms 一帧。发送端的绝对时钟和 0 起始媒体
     * 时间都不满足这个条件；实时流里原始帧间隔也已被 TCP 抖动改写，直接用到达时刻最准。</p>
     */
    private long toRenderPts(long remotePtsUs) {
        if (!ptsBaseSet) {
            ptsBaseSet = true;
            remotePtsBaseUs = remotePtsUs;
            lastMediaPtsUs = 0;
            android.util.Log.d("ScreenCastReceiver", "pts base remote=" + remotePtsUs + " media=0");
            return 0;
        }
        long media = remotePtsUs - remotePtsBaseUs;
        if (media < 0 || media - lastMediaPtsUs > 300_000L) {
            // 编码器重启 / 时钟回绕：把基准接到上一帧后面，时间轴继续单调
            media = lastMediaPtsUs + 16_000L;
            remotePtsBaseUs = remotePtsUs - media;
        }
        if (media <= lastMediaPtsUs) {
            media = lastMediaPtsUs + 1;
        }
        lastMediaPtsUs = media;
        return media;
    }

    private void startAudio(byte[] asc) {
        synchronized (audioLock) {
            if (audioDecoder != null) {
                return;
            }
            try {
                MediaFormat format = MediaFormat.createAudioFormat(AUDIO_MIME,
                        audioSampleRate, audioChannels);
                if (asc != null && asc.length > 0) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
                }
                audioDecoder = MediaCodec.createDecoderByType(AUDIO_MIME);
                audioDecoder.configure(format, null, null, 0);
                audioDecoder.start();

                int channelMask = audioChannels == 1
                        ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int minBuffer = AudioTrack.getMinBufferSize(audioSampleRate,
                        channelMask, AudioFormat.ENCODING_PCM_16BIT);
                // 缓冲压到最小：只留够一次系统调度的量，避免音频自身带来几十毫秒延迟
                int bufferSize = Math.max(minBuffer, audioSampleRate / 20 * 2 * audioChannels);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioTrack.Builder builder = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                    .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(audioSampleRate)
                                    .setChannelMask(channelMask)
                                    .build())
                            .setBufferSizeInBytes(bufferSize)
                            .setTransferMode(AudioTrack.MODE_STREAM);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        // 低延迟输出：AudioFlinger 会用更小的 period / fast mixer 通路，
                        // 普通 MODE_STREAM 的 ~100ms 缓冲是音画不同步的主要来源之一
                        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                    }
                    audioTrack = builder.build();
                } else {
                    audioTrack = new AudioTrack(AudioManager.STREAM_MUSIC, audioSampleRate,
                            channelMask, AudioFormat.ENCODING_PCM_16BIT, bufferSize,
                            AudioTrack.MODE_STREAM);
                }
                audioTrack.play();
                audioStarted = true;
                android.util.Log.d("ScreenCastReceiver", "audio start rate=" + audioSampleRate
                        + " ch=" + audioChannels + " asc=" + (asc == null ? 0 : asc.length)
                        + " buf=" + bufferSize + "B (" + (bufferSize * 1000L
                        / (audioSampleRate * 2 * audioChannels)) + "ms)"
                        + " perf=" + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? audioTrack.getPerformanceMode() : -1)
                        + " ascHex=" + hex(asc));
            } catch (Exception e) {
                releaseAudio();
                notifyError(App.getResString(R.string.cast_audio_decoder_failed, e.getMessage()));
            }
        }
    }

    /** 音频线程：独占解码器和 AudioTrack，阻塞的 write 只卡在这条线程上 */
    private void audioLoop() {
        while (running) {
            AudioFrame frame;
            try {
                frame = audioQueue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (audioLock) {
                if (!running) {
                    return;
                }
                // 音画对齐：视频和音频的 ptsUs 都是发送端 MONOTONIC 微秒，
                // 差多少就代表这段声音相对当前画面落后多少。视频是"到一帧显示一帧"，
                // 音频却要过队列+解码+AudioTrack 三道缓冲，一旦落后就会一直落后。
                // 落后超过容差就整帧丢掉，把声音拉回画面附近，绝不靠加缓冲去等。
                long videoPts = latestVideoPtsUs;
                if (videoPts > 0 && frame.ptsUs > 0
                        && videoPts - frame.ptsUs > AUDIO_SYNC_TOLERANCE_US) {
                    audioSyncDropped++;
                    continue;
                }
                maybeCatchUpAudio();
                decodeAudio(frame.aac);
            }
        }
    }

    /**
     * 用 AudioTrack 播放头算"还有多少声音没出声"，把队列积压也算进去。
     * 超过容差就清空积压并 flush（限流保护，避免反复 flush 变成持续断续）。
     * 这是音频侧唯一主动追赶的机制，对应视频侧的"落后就丢帧到下一个 IDR"。
     */
    private void maybeCatchUpAudio() {
        AudioTrack track = audioTrack;
        if (track == null) {
            return;
        }
        try {
            long head = track.getPlaybackHeadPosition() & 0xffffffffL;
            long pendingFrames = audioWrittenFrames - head;
            if (pendingFrames < 0) {
                pendingFrames = 0;
            }
            long lagMs = pendingFrames * 1000L / audioSampleRate
                    + audioQueue.size() * 21L;
            audioLagMs = lagMs;
            if (lagMs <= AUDIO_LAG_CATCHUP_MS) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastCatchUpAt < AUDIO_CATCHUP_INTERVAL_MS) {
                return;
            }
            lastCatchUpAt = now;
            audioQueue.clear();
            track.flush();
            audioWrittenFrames = track.getPlaybackHeadPosition() & 0xffffffffL;
            android.util.Log.d("ScreenCastReceiver", "audio catch up lag=" + lagMs
                    + "ms syncDrop=" + audioSyncDropped);
        } catch (Exception ignored) {
        }
    }

    private void decodeAudio(byte[] aac) {
        MediaCodec decoder = audioDecoder;
        if (decoder == null || !audioStarted) {
            return;
        }
        try {
            int index = decoder.dequeueInputBuffer(2_000);
            if (index >= 0) {
                ByteBuffer input = decoder.getInputBuffer(index);
                if (input != null) {
                    input.clear();
                    input.put(aac);
                    // 单调递增的媒体时间：别让解码器拿到一堆 0 后按自己的节奏攒帧
                    audioInputPtsUs += 21_333L;
                    decoder.queueInputBuffer(index, 0, aac.length, audioInputPtsUs, 0);
                }
            }
            drainAudio();
        } catch (Exception e) {
            notifyError(App.getResString(R.string.cast_audio_decode_failed, e.getMessage()));
        }
    }

    private void drainAudio() {
        MediaCodec decoder = audioDecoder;
        AudioTrack track = audioTrack;
        if (decoder == null || track == null) {
            return;
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int index = decoder.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = decoder.getOutputFormat();
                android.util.Log.d("ScreenCastReceiver", "audio decoder out rate="
                        + of.getInteger(MediaFormat.KEY_SAMPLE_RATE, -1)
                        + " ch=" + of.getInteger(MediaFormat.KEY_CHANNEL_COUNT, -1)
                        + " fmt=" + of);
                continue;
            }
            if (index < 0) {
                continue;
            }
            if (info.size > 0) {
                ByteBuffer output = decoder.getOutputBuffer(index);
                if (output != null) {
                    output.position(info.offset);
                    output.limit(info.offset + info.size);
                    byte[] pcm = new byte[info.size];
                    output.get(pcm);
                    try {
                        // 非阻塞写：缓冲已满就少写甚至不写，剩下的 PCM 直接丢。
                        // 旧的阻塞 write 会一直把音频线程按播放速度钉住，
                        // AudioTrack 缓冲永远是满的，等于固定多出整个缓冲的延迟。
                        int written = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                                ? track.write(pcm, 0, pcm.length, AudioTrack.WRITE_NON_BLOCKING)
                                : track.write(pcm, 0, pcm.length);
                        if (written > 0) {
                            if (written < pcm.length) {
                                audioShortWrites++;
                            }
                            audioWrittenFrames += written / (audioChannels * 2);
                            audioPlayedFrames++;
                            // PCM16 峰值/削波/突变：判断"尖锐+杂音"是削波失真、
                            // 数据错位还是波形被非阻塞写截断
                            int prev = 0;
                            boolean first = true;
                            for (int i = 0; i + 1 < pcm.length; i += 2) {
                                int v = ((short) ((pcm[i] & 0xff)
                                        | ((pcm[i + 1] & 0xff) << 8)));
                                int a = Math.abs(v);
                                audioTotalSamples++;
                                if (a >= 32000) {
                                    audioClipSamples++;
                                }
                                if (a > audioPeak) {
                                    audioPeak = a;
                                }
                                if (!first && Math.abs(v - prev) > 24000) {
                                    audioJumps++;
                                }
                                prev = v;
                                first = false;
                            }
                            long now = SystemClock.elapsedRealtime();
                            if (audioLogAt == 0) {
                                audioLogAt = now;
                            } else if (now - audioLogAt >= 1000) {
                                android.util.Log.d("ScreenCastReceiver", "audio play fps="
                                        + (audioPlayedFrames * 1000 / (now - audioLogAt))
                                        + " pcm=" + pcm.length + "B peak=" + audioPeak
                                        + " lag=" + audioLagMs + "ms q=" + audioQueue.size()
                                        + " syncDrop=" + audioSyncDropped
                                        + " shortWrite=" + audioShortWrites
                                        + " clip=" + (audioTotalSamples == 0 ? 0
                                        : audioClipSamples * 100 / audioTotalSamples) + "%"
                                        + " jump=" + audioJumps);
                                audioPlayedFrames = 0;
                                audioSyncDropped = 0;
                                audioShortWrites = 0;
                                audioClipSamples = 0;
                                audioTotalSamples = 0;
                                audioJumps = 0;
                                audioPeak = 0;
                                audioLogAt = now;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            decoder.releaseOutputBuffer(index, false);
        }
    }

    /**
     * 反向请求一个关键帧：关键帧间隔已经拉到几秒，漏帧后干等就是几秒花屏/卡顿。
     * 500ms 限流，避免解码器抖动时把请求刷爆。
     */
    private void requestKeyFrame() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastKeyRequestAt < 500) {
            return;
        }
        lastKeyRequestAt = now;
        enqueueOut(ScreenCastProtocol.TYPE_KEY_FRAME_REQUEST, new byte[0]);
    }

    /** 接收端触控：坐标已归一化，直接转 JSON 回传（只入队，不碰网络） */
    public void sendTouch(JSONObject json) {
        if (!running || json == null) {
            return;
        }
        try {
            // 只有 move 采样点允许在积压时被丢掉：begin/end 丢了会留下按不住
            // 或抬不起来的手指，宁可这帧不发
            boolean move = "move".equals(json.getString("phase"));
            enqueueOut(ScreenCastProtocol.TYPE_TOUCH,
                    json.toJSONString().getBytes(StandardCharsets.UTF_8), move);
        } catch (Exception ignored) {
        }
    }

    /**
     * 系统按键（桌面 / 返回 / 最近任务）：和网页端用同一套 key 字符串。
     * <p>一次点击就是一次动作，不参与"积压时丢 move"的策略，照常入队即可。</p>
     */
    public void sendKey(String key) {
        if (!running || key == null) {
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("key", key);
            enqueueOut(ScreenCastProtocol.TYPE_KEY,
                    json.toJSONString().getBytes(StandardCharsets.UTF_8), false);
        } catch (Exception ignored) {
        }
    }

    /**
     * 一段滚动（触摸板双指滑动）：位移按发送端屏幕归一化，正号 = 向上/向右，
     * 与网页 22 号 {@code SCREEN_SCROLL} 同一套字段，发送端两条路共用同一段注入。
     * <p>每段都代表实际滚过的量，不参与"积压时丢采样"——丢了就等于用户白滚一截，
     * 所以频次由界面侧合并节流（见 {@code ScreenCastViewerActivity}）。</p>
     */
    public void sendScroll(float x, float y, float dx, float dy) {
        if (!running) {
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("x", x);
            json.put("y", y);
            json.put("dx", dx);
            json.put("dy", dy);
            enqueueOut(ScreenCastProtocol.TYPE_SCROLL,
                    json.toJSONString().getBytes(StandardCharsets.UTF_8), false);
        } catch (Exception ignored) {
        }
    }

    /**
     * 结束会话。界面线程随时可能调进来，这里只投递结束帧并让后台线程负责收尾，
     * 不能在主线程直接写 socket。
     */
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        synchronized (outQueue) {
            // 结束帧不参与丢弃，直接排到队尾；写线程醒来看见 running=false 会把
            // 队列里剩的东西发完再退
            outQueue.offerLast(new OutFrame(stopFrame(), false));
            outQueue.notifyAll();
        }
        Thread closer = new Thread(this::closeSocket, "screen-cast-stop");
        closer.setDaemon(true);
        closer.start();
    }

    private static byte[] stopFrame() {
        ByteBuffer frame = ByteBuffer.allocate(8);
        frame.putInt(ScreenCastProtocol.TYPE_STOP).putInt(0);
        return frame.array();
    }

    private void closeSocket() {
        // 给写线程一点时间把结束帧发出去，再关连接
        long deadline = System.currentTimeMillis() + 300;
        while (hasOutPending() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // 队列空了不等于已经发出去：写线程可能正把最后一批攥在手里（攒批之后
        // 取空和真正 write 之间有个窗口）。再等一小会儿，让结束帧确实落到对端，
        // 免得被控端只能靠 socket 断开才发现会话结束。
        try {
            Thread.sleep(60);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private boolean hasOutPending() {
        synchronized (outQueue) {
            return !outQueue.isEmpty();
        }
    }

    private void notifyError(String message) {
        OnStateListener l = listener;
        if (l != null) {
            l.onError(message);
        }
    }

    private static String hex(byte[] data) {
        if (data == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    /** 反向待写的一帧，已经带上 8 字节帧头 */
    private static final class OutFrame {
        final byte[] data;
        /** true = 只是手指移动采样点，积压时可以被丢掉；begin/end/控制帧永远是 false */
        final boolean staleDropable;

        OutFrame(byte[] data, boolean staleDropable) {
            this.data = data;
            this.staleDropable = staleDropable;
        }
    }

    /** 音频帧连同发送端时间戳一起入队，音频线程据此判断相对画面落后了多少 */
    private static final class AudioFrame {
        final byte[] aac;
        final long ptsUs;

        AudioFrame(byte[] aac, long ptsUs) {
            this.aac = aac;
            this.ptsUs = ptsUs;
        }
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int read = in.read(target, offset, target.length - offset);
            if (read < 0) {
                throw new IOException("EOF");
            }
            offset += read;
        }
    }

    private void release() {
        releaseVideo();
        releaseAudio();
        synchronized (outQueue) {
            outQueue.clear();
            outTouchDepth = 0;
        }
        if (writerThread != null) {
            writerThread.interrupt();
            writerThread = null;
        }
    }

    private void releaseVideo() {
        if (glRenderer != null) {
            glRenderer.stop();
            glRenderer = null;
        }
        if (videoDecoder != null) {
            try {
                videoDecoder.stop();
            } catch (Exception ignored) {
            }
            videoDecoder.release();
            videoDecoder = null;
        }
        videoStarted = false;
        needKeyFrame = false;
        ptsBaseSet = false;
        remotePtsBaseUs = 0;
        lastMediaPtsUs = 0;
        lastOutPtsUs = 0;
        fpsFrames = 0;
        shownFrames = 0;
        dqOutFrames = 0;
        dqTryFrames = 0;
        dqEmptyFrames = 0;
        dqInFailFrames = 0;
        maxPtsGapUs = 0;
        maxReleaseMs = 0;
        lastFpsAt = 0;
        recvFrames = 0;
        recvAt = 0;
        droppedFrames = 0;
        skippedFrames = 0;
    }

    private void releaseAudio() {
        audioQueue.clear();
        synchronized (audioLock) {
            if (audioDecoder != null) {
                try {
                    audioDecoder.stop();
                } catch (Exception ignored) {
                }
                audioDecoder.release();
                audioDecoder = null;
            }
            if (audioTrack != null) {
                try {
                    audioTrack.pause();
                    audioTrack.flush();
                    audioTrack.release();
                } catch (Exception ignored) {
                }
                audioTrack = null;
            }
            audioStarted = false;
            audioBasePtsUs = 0;
            audioPlayedUs = 0;
            audioInputPtsUs = 0;
            audioWrittenFrames = 0;
            audioLagMs = 0;
            audioSyncDropped = 0;
            lastCatchUpAt = 0;
            latestVideoPtsUs = 0;
        }
        if (audioThread != null) {
            audioThread.interrupt();
            audioThread = null;
        }
    }
}
