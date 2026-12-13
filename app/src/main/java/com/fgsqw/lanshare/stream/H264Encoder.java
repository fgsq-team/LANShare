package com.fgsqw.lanshare.stream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Range;

import java.io.IOException;

/**
 * 创建以 Surface 为输入的 H.264 编码器。投屏和远程相机共用。
 *
 * <p>这里刻意<b>不</b>设置 {@code KEY_COLOR_STANDARD / KEY_COLOR_TRANSFER /
 * KEY_COLOR_RANGE}：以 Surface 为输入时，RGB→YUV 的矩阵和取值范围由编码器自己决定，
 * 我们额外声明只会让码流 SPS 里的 VUI 与真实像素对不上，于是每一个解码端
 * （浏览器、软件内解码）都会按错误的范围去展开，表现为对比度被拉伸、颜色发青。
 * 码流里 SPS 的 VUI 才是唯一权威，实际声明内容用 {@link H264SpsParser} 打日志核对。</p>
 *
 * <p>分辨率/帧率不再固定死：{@link #open(int, int, int, boolean)} 先问硬件编码器支持到什么程度
 * （尺寸范围、该尺寸下的帧率范围），再把请求压到能力之内。网页端仍然受 WebSocket + MSE 限制，
 * 软件内投屏走硬件直解，可以给到原始分辨率。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class H264Encoder {

    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;

    /** 网页端（WebSocket + MSE）的码率上限：再高就堆发送队列，反而掉帧 */
    private static final int WEB_MAX_BIT_RATE = 5_000_000;
    /** 软件内投屏的码率上下限：1080p@60 在 8Mbps 已经很够看，再高只会让编解码端先掉帧 */
    public static final int DIRECT_MAX_BIT_RATE = 8_000_000;
    public static final int DIRECT_MIN_BIT_RATE = 2_500_000;
    /** 局域网丢帧时的码率下限：再低就没法看了，只能靠丢帧保时间 */
    public static final int DIRECT_FLOOR_BIT_RATE = 1_500_000;

    private H264Encoder() {
    }

    /** 实际生效的编码参数：VirtualDisplay 必须按这个尺寸建，否则画面会被二次缩放 */
    public static final class Config {
        public final MediaCodec codec;
        public final int width;
        public final int height;
        public final int fps;
        /** 起始码率（bps），发送端自适应时会在这个值上下调整 */
        public final int bitRate;

        Config(MediaCodec codec, int width, int height, int fps, int bitRate) {
            this.codec = codec;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.bitRate = bitRate;
        }
    }

    /**
     * 按硬件能力取一个可用的编码参数并创建编码器。
     *
     * @param width       期望宽度（原始像素）
     * @param height      期望高度（原始像素）
     * @param fps         期望帧率
     * @param highQuality true 表示软件内投屏：允许原始分辨率和更高码率
     */
    public static Config open(int width, int height, int fps, boolean highQuality) throws IOException {
        // 先选定编码器，再用它自己的能力表算尺寸/帧率。之前是「能力表查第一个编码器、
        // createEncoderByType 让系统另挑一个」，两台机器能力上限不同时就会配出不支持的档位。
        MediaCodecInfo info = findEncoderInfo();
        android.util.Log.d("H264Encoder", "encoder=" + (info == null ? "system" : info.getName())
                + " request=" + width + "x" + height + "@" + fps);
        int[] size = fitToCodec(width, height, fps, info);
        int w = size[0];
        int h = size[1];
        int rate = size[2];

        IOException last = null;
        // 少数 ROM 的 capabilities 和实际 configure 结果对不上，这里再兜几层：
        // 先降帧率（保清晰度），再降分辨率
        for (int attempt = 0; attempt < 4; attempt++) {
            MediaCodec codec = null;
            try {
                codec = create(w, h, rate, highQuality, info);
                return new Config(codec, w, h, rate, bitRate(w, h, rate, highQuality));
            } catch (IOException e) {
                if (codec != null) {
                    codec.release();
                }
                last = e;
            }
            if (attempt == 0 && rate > 30) {
                rate = 30;
            } else {
                w = even(Math.max(2, w * 7 / 8));
                h = even(Math.max(2, h * 7 / 8));
            }
        }
        throw last;
    }

    public static MediaCodec create(int width, int height, int fps) throws IOException {
        return create(width, height, fps, false, null);
    }

    private static MediaCodec create(int width, int height, int fps, boolean highQuality,
                                      MediaCodecInfo info) throws IOException {
        int[] profiles = {
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                -1
        };
        IOException last = null;
        // 只对 KEY_LOW_LATENCY 做两轮降级：个别厂商实现不认这个 key，configure 会直接失败，
        // 去掉它再试一轮，保证这些机型也还能编码，两轮的码率/画质参数完全一致。
        boolean lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
        while (true) {
            for (int profile : profiles) {
                MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate(width, height, fps, highQuality));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                // 关键帧间隔统一 1 秒：和网页端一致。间隔拉到 4 秒的话，一旦丢了参考帧，
                // 接收端只能等好几秒才有自然 IDR；1 秒一次的突发在 8Mbps 档位完全吃得下，
                // 再加上接收端会主动请求关键帧，恢复时间压到几十毫秒
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    format.setInteger(MediaFormat.KEY_LATENCY, 1);
                    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    // 告诉编码器按这个速率常驻工作：不写的话部分 ROM 会挑省电档，
                    // 高分辨率下实际只能出十几帧，看起来就是"帧率很低"
                    try {
                        format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                    } catch (Exception ignored) {
                    }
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
                    // 明确用能力表里那一台，保证 fitToCodec 算出来的档位对它有效；
                    // 个别 ROM 不允许按名字创建时回退给系统自己挑
                    if (info != null) {
                        try {
                            codec = MediaCodec.createByCodecName(info.getName());
                        } catch (Throwable ignored) {
                            codec = null;
                        }
                    }
                    if (codec == null) {
                        codec = MediaCodec.createEncoderByType(MIME);
                    }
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

    /**
     * 把期望尺寸/帧率压到硬件编码器声明的能力范围内。
     * 查询失败（极少见）就原样返回，后续 create 失败还有降级兜底。
     */
    private static int[] fitToCodec(int width, int height, int fps, MediaCodecInfo info) {
        MediaCodecInfo.VideoCapabilities caps = videoCapabilities(info);
        if (caps == null) {
            return new int[]{even(width), even(height), fps};
        }
        try {
            int alignW = Math.max(2, caps.getWidthAlignment());
            int alignH = Math.max(2, caps.getHeightAlignment());
            Range<Integer> widths = caps.getSupportedWidths();
            Range<Integer> heights = caps.getSupportedHeights();
            int cappedW = clamp(width, widths.getLower(), widths.getUpper());
            int cappedH = clamp(height, heights.getLower(), heights.getUpper());
            // 必须等比缩放：能力表对宽、高的上限是各自独立的（海思编码器高度上限 2160，
            // 宽度上限远大于此）。若只把被卡住的那一边压下来，编码宽高比就和物理屏不一致：
            // VirtualDisplay 按物理屏采、GL 缩到编码尺寸时画面被拉伸，接收端再按码流比例
            // 摆放就会变形。这里以被压得更狠的一边算统一缩放比。
            double scale = Math.min(1.0, Math.min(
                    (double) cappedW / Math.max(1, width),
                    (double) cappedH / Math.max(1, height)));
            int w = alignDown((int) (width * scale), alignW);
            int h = alignDown((int) (height * scale), alignH);

            // 尺寸本身不支持时按比例缩小，最多 8 次（0.9^8≈0.43）
            for (int i = 0; i < 8 && !caps.isSizeSupported(w, h); i++) {
                w = alignDown(Math.max(alignW, (int) (w * 0.9)), alignW);
                h = alignDown(Math.max(alignH, (int) (h * 0.9)), alignH);
            }

            int rate = fps;
            try {
                Range<Double> rates = caps.getSupportedFrameRatesFor(w, h);
                int low = Math.max(1, (int) Math.ceil(rates.getLower()));
                int high = Math.max(low, (int) Math.floor(rates.getUpper()));
                rate = clamp(fps, low, high);
            } catch (Exception ignored) {
            }
            if (!caps.areSizeAndRateSupported(w, h, rate)) {
                // 该尺寸不支持这么高帧率时优先保分辨率，把帧率降下来
                for (int r = rate; r > 15; r -= 5) {
                    if (caps.areSizeAndRateSupported(w, h, r)) {
                        rate = r;
                        break;
                    }
                }
            }
            return new int[]{w, h, rate};
        } catch (Exception e) {
            return new int[]{even(width), even(height), fps};
        }
    }

    /** 找第一个支持 Surface 输入的硬件 AVC 编码器；能力表和实际创建都将用它 */
    private static MediaCodecInfo findEncoderInfo() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) {
                    continue;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated()) {
                    continue;
                }
                for (String type : info.getSupportedTypes()) {
                    if (!MIME.equalsIgnoreCase(type)) {
                        continue;
                    }
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    if (supportsSurface(caps) && caps.getVideoCapabilities() != null) {
                        return info;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static MediaCodecInfo.VideoCapabilities videoCapabilities(MediaCodecInfo info) {
        if (info == null) {
            return null;
        }
        try {
            return info.getCapabilitiesForType(MIME).getVideoCapabilities();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean supportsSurface(MediaCodecInfo.CodecCapabilities caps) {
        if (caps.colorFormats == null) {
            return false;
        }
        for (int format : caps.colorFormats) {
            if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                return true;
            }
        }
        return false;
    }

    /**
     * 码率：软件内投屏按 0.06 bit/像素/帧（1080x2400@60 约 9 Mbps）起步，
     * 实测局域网 1080p 在 8 Mbps 左右最稳，越往上越容易让编解码端掉帧；
     * 运行期由发送端按丢帧情况在 12 Mbps ~ 1.5 Mbps 之间自适应。
     * 网页端维持原来的 0.25 bit/像素/帧但上限 5 Mbps。
     */
    private static int bitRate(int width, int height, int fps, boolean highQuality) {
        long pixels = (long) width * height;
        if (highQuality) {
            long bitRate = Math.max(4_000_000L, pixels * fps * 3 / 50);
            return (int) Math.min(DIRECT_MAX_BIT_RATE, bitRate);
        }
        long bitRate = Math.max(1_500_000L, pixels * fps / 4);
        return (int) Math.min(WEB_MAX_BIT_RATE, bitRate);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int even(int value) {
        return Math.max(2, value & ~1);
    }

    private static int alignDown(int value, int align) {
        int aligned = value / align * align;
        return Math.max(align, aligned);
    }
}
