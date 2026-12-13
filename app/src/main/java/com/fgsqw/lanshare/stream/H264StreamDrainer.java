package com.fgsqw.lanshare.stream;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 编码器输出泵：把 MediaCodec 的 H.264 输出封装成 fMP4 片段并推给 {@link StreamManager}。
 * 投屏和远程相机共用，run() 需要在独立的编码线程里调用。
 *
 * @author fgsq
 * @version 1.0
 */
public final class H264StreamDrainer {

    /**
     * 屏幕静止时编码器可能好几秒才出一帧，超过这个间隔就重复上一帧，保证网页端缓冲不断流。
     * 100ms 让静止期的时间线更贴近墙钟、有新帧时能更快接上；重发不增加实际码率，画质不变。
     */
    private static final long REPEAT_AFTER_US = 100_000;

    private final MediaCodec encoder;
    private final StreamManager streamManager;
    private final int width;
    private final int height;
    private final int fps;
    private final int rotate;
    /** 起始码率（bps）；0 表示不做自适应（相机路径） */
    private final int baseBitRate;

    private volatile boolean running = true;
    private byte[] lastSample;
    private boolean lastKeyFrame;
    private long lastPtsUs;
    private long lastEmitUs;

    private int bitRate;
    private int cleanSeconds;
    private long lastAdaptAt;
    private int encodedFrames;
    private long encodeAt;

    /** 每秒报一次编码器真实出帧率：和发送端的 send fps 区分开，才能判断是编不出来还是发不出去 */
    private void countEncodedFrame() {
        encodedFrames++;
        long now = SystemClock.elapsedRealtime();
        if (encodeAt == 0) {
            encodeAt = now;
            return;
        }
        if (now - encodeAt >= 1000) {
            android.util.Log.d("H264StreamDrainer", "encode fps="
                    + (encodedFrames * 1000 / (now - encodeAt)) + " size=" + width + "x" + height
                    + " bitrate=" + bitRate);
            encodedFrames = 0;
            encodeAt = now;
        }
    }

    public H264StreamDrainer(MediaCodec encoder, int width, int height, int fps, int rotate,
                             StreamManager streamManager) {
        this(encoder, width, height, fps, rotate, streamManager, 0);
    }

    public H264StreamDrainer(MediaCodec encoder, int width, int height, int fps, int rotate,
                             StreamManager streamManager, int bitRate) {
        this.encoder = encoder;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.rotate = rotate;
        this.streamManager = streamManager;
        this.baseBitRate = bitRate;
        this.bitRate = bitRate;
    }

    public void stop() {
        running = false;
    }

    public void run() {
        H264Mp4Muxer muxer = new H264Mp4Muxer(width, height, fps);
        List<byte[]> spsList = new ArrayList<>();
        List<byte[]> ppsList = new ArrayList<>();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean started = false;

        while (running) {
            requestSyncFrameIfNeeded();
            adaptBitRateIfNeeded();
            int index = encoder.dequeueOutputBuffer(info, 10_000);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                repeatLastFrame(muxer);
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readCodecConfig(encoder.getOutputFormat(), spsList, ppsList);
                continue;
            }
            if (index < 0) {
                continue;
            }
            try {
                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer == null || info.size <= 0) {
                    continue;
                }
                byte[] data = new byte[info.size];
                buffer.position(info.offset);
                buffer.get(data, 0, info.size);

                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    H264Mp4Muxer.collectConfig(data, spsList, ppsList);
                } else {
                    boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (!muxer.isReady()) {
                        muxer.setCodecConfig(spsList, ppsList);
                        if (muxer.isReady()) {
                            streamManager.onCaptureStarted(width, height, rotate,
                                    muxer.getMimeType(), muxer.getInitSegment());
                            // 软件内投屏直接吃裸流：把 SPS/PPS 拼成 Annex-B 先发过去，
                            // 对端用它配置 MediaCodec，不用再解 fMP4
                            streamManager.onRawVideoConfig(width, height,
                                    buildAnnexBConfig(spsList, ppsList));
                        }
                    }
                    if (muxer.isReady() && (started || keyFrame)) {
                        started = true;
                        long pts = Math.max(info.presentationTimeUs, lastPtsUs + 1);
                        lastPtsUs = pts;
                        lastEmitUs = System.nanoTime() / 1000;
                        streamManager.setBasePtsUs(pts);
                        // 裸流本身就是 Annex-B，直接给对端解码器，省掉 AVCC 转换
                        streamManager.onRawVideoFrame(data, keyFrame, pts);
                        countEncodedFrame();
                        // fMP4 只服务网页端：没有浏览器在看时跳过每帧的转换和封装，
                        // 高帧率下这步会明显吃掉编码线程的时间
                        if (streamManager.hasClients()) {
                            byte[] sample = H264Mp4Muxer.toAvccSample(data);
                            if (sample != null) {
                                lastSample = sample;
                                lastKeyFrame = keyFrame;
                                byte[] fragment = muxer.createFragment(sample, keyFrame, pts);
                                if (fragment != null) {
                                    streamManager.onFrame(fragment, keyFrame);
                                }
                            }
                        }
                    }
                }
            } finally {
                encoder.releaseOutputBuffer(index, false);
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                break;
            }
        }
    }

    /**
     * 码率自适应：局域网带宽和编解码吞吐都不是恒定的，写不出去就丢帧、丢帧就降码率，
     * 连续 3 秒干净再慢慢升回去。固定高码率是投屏卡顿最常见的来源——发送队列一满，
     * 参考链就断，接下来只能等关键帧，画面就是"一顿一顿"。
     */
    private void adaptBitRateIfNeeded() {
        if (baseBitRate <= 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastAdaptAt == 0) {
            lastAdaptAt = now;
            return;
        }
        if (now - lastAdaptAt < 1000) {
            return;
        }
        lastAdaptAt = now;

        int dropped = streamManager.consumeDroppedFrames();
        int previous = bitRate;
        if (dropped > 0) {
            bitRate = Math.max(H264Encoder.DIRECT_FLOOR_BIT_RATE, bitRate * 4 / 5);
            cleanSeconds = 0;
        } else if (bitRate < baseBitRate && ++cleanSeconds >= 3) {
            bitRate = Math.min(baseBitRate, bitRate + Math.max(250_000, bitRate / 10));
            cleanSeconds = 0;
        }
        if (bitRate != previous) {
            applyBitRate(bitRate);
            android.util.Log.d("H264StreamDrainer", "bitrate " + previous + " -> " + bitRate
                    + " (drop=" + dropped + ")");
        }
    }

    private void applyBitRate(int bps) {
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps);
            encoder.setParameters(params);
        } catch (Exception ignored) {
        }
    }

    /**
     * 发送端丢帧后要立刻补一个关键帧：自然关键帧间隔是好几秒，
     * 干等这一下对实时投屏来说就是"卡住了"。
     */
    private void requestSyncFrameIfNeeded() {
        if (!streamManager.consumeSyncRequest()) {
            return;
        }
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(params);
        } catch (Exception ignored) {
        }
    }

    /**
     * 画面静止时编码器不再出帧，这里隔一段时间重发上一帧，让时间线继续按墙钟推进。
     * 重发的是同一段码流，参考画面没变，解码结果一致，也不会引入额外码率。
     */
    private void repeatLastFrame(H264Mp4Muxer muxer) {
        byte[] sample = lastSample;
        if (sample == null || !streamManager.hasClients()) {
            return;
        }
        long now = System.nanoTime() / 1000;
        long idle = now - lastEmitUs;
        if (idle < REPEAT_AFTER_US) {
            return;
        }
        lastPtsUs += idle;
        lastEmitUs = now;
        byte[] fragment = muxer.createFragment(sample, lastKeyFrame, lastPtsUs);
        if (fragment != null) {
            streamManager.onFrame(fragment, false);
        }
    }

    private static void readCodecConfig(MediaFormat format, List<byte[]> spsList, List<byte[]> ppsList) {
        for (int i = 0; i < 2; i++) {
            ByteBuffer csd = format.getByteBuffer(i == 0 ? "csd-0" : "csd-1");
            if (csd == null) {
                continue;
            }
            byte[] data = new byte[csd.remaining()];
            csd.get(data);
            H264Mp4Muxer.collectConfig(data, spsList, ppsList);
        }
    }

    /**
     * 把 SPS/PPS 拼成 4 字节起始码的 Annex-B，供对端配置 MediaCodec 解码器。
     */
    private static byte[] buildAnnexBConfig(List<byte[]> spsList, List<byte[]> ppsList) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] sps : spsList) {
            writeStartCode(out);
            out.write(sps, 0, sps.length);
        }
        for (byte[] pps : ppsList) {
            writeStartCode(out);
            out.write(pps, 0, pps.length);
        }
        return out.toByteArray();
    }

    private static void writeStartCode(java.io.ByteArrayOutputStream out) {
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(1);
    }
}
