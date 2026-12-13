package com.fgsqw.lanshare.stream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;

import java.io.IOException;

/**
 * 创建以 Surface 为输入的 H.264 编码器。投屏和远程相机共用。
 *
 * @author fgsq
 * @version 1.0
 */
public final class H264Encoder {

    /** 码率上限：局域网 WebSocket 推流扛不住太高的码率，堆满发送队列就要丢帧 */
    private static final int MAX_BIT_RATE = 5_000_000;

    private H264Encoder() {
    }

    public static MediaCodec create(int width, int height, int fps) throws IOException {
        int[] profiles = {
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                -1
        };
        IOException last = null;
        // 先带低延迟 key 试，全部失败后去掉它再走一轮：个别厂商实现不认 KEY_LOW_LATENCY，
        // 若不带兜底会导致这些机型完全无法编码。两轮的码率/画质参数完全一致。
        boolean lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
        while (true) {
            for (int profile : profiles) {
                MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate(width, height, fps));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    format.setInteger(MediaFormat.KEY_LATENCY, 1);
                    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                }
                // API 26+ 显式要求编码器走低延迟路径（关闭前瞻缓冲），不改码率/画质。
                if (lowLatency) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
                if (profile >= 0) {
                    format.setInteger(MediaFormat.KEY_PROFILE, profile);
                }
                MediaCodec codec = null;
                try {
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    return codec;
                } catch (Exception e) {
                    if (codec != null) {
                        codec.release();
                    }
                    last = new IOException("H.264 encoder configure failed", e);
                }
            }
            if (!lowLatency) {
                break;
            }
            lowLatency = false;
        }
        throw last;
    }

    /** 约 0.25 bit/像素/帧，下限保证小画面不糊，上限避免把局域网推流压垮。 */
    private static int bitRate(int width, int height, int fps) {
        long bitRate = Math.max(1_500_000L, (long) width * height * fps / 4);
        return (int) Math.min(MAX_BIT_RATE, bitRate);
    }
}
