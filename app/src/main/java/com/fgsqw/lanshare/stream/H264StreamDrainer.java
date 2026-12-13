package com.fgsqw.lanshare.stream;

import android.media.MediaCodec;
import android.media.MediaFormat;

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

    private volatile boolean running = true;
    private byte[] lastSample;
    private boolean lastKeyFrame;
    private long lastPtsUs;
    private long lastEmitUs;

    public H264StreamDrainer(MediaCodec encoder, int width, int height, int fps, int rotate,
                             StreamManager streamManager) {
        this.encoder = encoder;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.rotate = rotate;
        this.streamManager = streamManager;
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
                        }
                    }
                    if (muxer.isReady() && (started || keyFrame)) {
                        started = true;
                        byte[] sample = H264Mp4Muxer.toAvccSample(data);
                        if (sample != null) {
                            long pts = Math.max(info.presentationTimeUs, lastPtsUs + 1);
                            streamManager.setBasePtsUs(pts);
                            lastSample = sample;
                            lastKeyFrame = keyFrame;
                            lastPtsUs = pts;
                            lastEmitUs = System.nanoTime() / 1000;
                            byte[] fragment = muxer.createFragment(sample, keyFrame, pts);
                            if (fragment != null) {
                                streamManager.onFrame(fragment, keyFrame);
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
     * 画面静止时编码器不再出帧，这里隔一段时间重发上一帧，让时间线继续按墙钟推进。
     * 重发的是同一段码流，参考画面没变，解码结果一致，也不会引入额外码率。
     */
    private void repeatLastFrame(H264Mp4Muxer muxer) {
        byte[] sample = lastSample;
        if (sample == null) {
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
}
