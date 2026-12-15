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

    /** 本机实测配通过的 KEY_PROFILE；{@link Integer#MIN_VALUE} 表示还没试过（-1 是「不声明」） */
    private static int goodProfile = Integer.MIN_VALUE;
    /** 本机是否接受 KEY_LOW_LATENCY——公共 API 查不到（compileSdk 33 的 EncoderCapabilities 只有
     *  bitrateMode/quality/complexity 三个方法），只能实测一次记下来 */
    private static boolean lowLatencyOk = true;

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
        MediaCodecInfo.CodecCapabilities caps = surfaceCaps(info);
        if (caps != null) {
            android.util.Log.d("H264Encoder", "caps profiles=" + profileList(caps)
                    + " lowLatencyGuess=" + lowLatencyOk);
        }

        IOException last = null;
        // 少数 ROM 的 capabilities 和实际 configure 结果对不上，这里再兜几层：
        // 先降帧率（保清晰度），再降分辨率
        for (int attempt = 0; attempt < 4; attempt++) {
            MediaCodec codec = null;
            try {
                codec = create(w, h, rate, highQuality, info, caps);
                return new Config(codec, w, h, rate, bitRate(w, h, rate, highQuality));
            } catch (IOException e) {
                if (codec != null) {
                    codec.release();
                }
                last = e;
                android.util.Log.w("H264Encoder", "configure failed " + w + "x" + h + "@" + rate
                        + " attempt=" + attempt, e);
            }
            if (attempt == 0 && rate > 30) {
                rate = 30;
            } else {
                // 已经 16 对齐的宽度，缩小后继续按 16 落回（软解端的 SIMD 门槛）；
                // 没对齐过的（能力表声明了 6/10 之类怪值）就别乱抬，保持原来的偶数兜底。
                w = w % 16 == 0
                        ? alignDown(Math.max(2, w * 7 / 8), 16)
                        : even(Math.max(2, w * 7 / 8));
                h = even(Math.max(2, h * 7 / 8));
            }
        }
        throw last;
    }

    public static MediaCodec create(int width, int height, int fps) throws IOException {
        // 远程相机沿用这条：不指定编码器、也不查能力表，交给系统自己挑（相机那路的尺寸由
        // Camera2 的 preview size 决定，本来就一定在能力范围内，没必要换选择策略）。
        return create(width, height, fps, false, null, null);
    }

    private static MediaCodec create(int width, int height, int fps, boolean highQuality,
                                      MediaCodecInfo info, MediaCodecInfo.CodecCapabilities caps)
            throws IOException {
        // 实测海思这台：profileLevels 报成空，写 KEY_PROFILE 会让 configure 抛 -38；
        // 也不认 KEY_LOW_LATENCY（-22），而且是「整台都不认」——所以旧代码一轮 4 个 profile
        // 全挂，再不带 low latency 试一轮又挂 3 个，8 趟 configure 才配通，实测约 190ms。
        // 转屏会重建编码器（restartCapture），这 190ms 就是画面黑一下的空档，于是把
        // 「本机实测能用的组合」记在进程里：第二次起基本一趟过。查不到能力表时依然靠
        // configure 失败逐层降级，行为不会比原来差。
        int[] profiles = orderedProfiles(caps);
        boolean lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && lowLatencyOk;
        IOException last = null;
        // 第一轮带 KEY_LOW_LATENCY；一旦发现是它不被接受，丢掉这个 key 再跑一轮（一轮就够，
        // 不再逐个 profile 空转）。两轮之外的失败才是尺寸/帧率的问题，交给 open() 去降。
        while (true) {
            boolean droppedLowLatency = false;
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
                    goodProfile = profile;
                    return codec;
                } catch (Exception e) {
                    if (codec != null) {
                        codec.release();
                    }
                    if (lowLatency) {
                        // 带 KEY_LOW_LATENCY 的整轮失败（首个 profile 就挂）说明问题在这个 key
                        // 而不是 profile，立刻丢掉它重跑，别把剩下的 profile 再白费一遍。
                        // 丢掉之后仍能配到不支持的 profile，那时 goodProfile 保持未知，
                        // 下次从空档（-1）先试，不会倒退。
                        android.util.Log.w("H264Encoder", "drop KEY_LOW_LATENCY after profile="
                                + profile + ": " + e);
                        lowLatencyOk = false;
                        lowLatency = false;
                        droppedLowLatency = true;
                        break;
                    }
                    last = new IOException("H.264 encoder configure failed profile=" + profile, e);
                }
            }
            if (!droppedLowLatency) {
                break;
            }
        }
        if (last == null) {
            last = new IOException("H.264 encoder has no candidate profile");
        }
        throw last;
    }

    /** 尝试顺序：本机上次配通过的 profile 排第一，其余按能力表筛，空档（-1）永远兜底 */
    private static int[] orderedProfiles(MediaCodecInfo.CodecCapabilities caps) {
        int[] base = supportedProfiles(caps);
        if (goodProfile < -1) {
            return base;
        }
        for (int i = 0; i < base.length; i++) {
            if (base[i] == goodProfile) {
                if (i == 0) {
                    return base;
                }
                int[] swapped = base.clone();
                swapped[i] = swapped[0];
                swapped[0] = goodProfile;
                return swapped;
            }
        }
        // 上次成功的 profile 不在本轮候选里（能力表换了台编码器）：保持原顺序
        return base;
    }

    /** 能力表里这台编码器真正支持的 profile，末尾始终补一个「不声明 profile」的兜底档 */
    private static int[] supportedProfiles(MediaCodecInfo.CodecCapabilities caps) {
        int[] declared = {
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                -1
        };
        if (caps == null || caps.profileLevels == null || caps.profileLevels.length == 0) {
            return declared;
        }
        int[] out = new int[declared.length];
        int n = 0;
        for (int profile : declared) {
            if (profile < 0) {
                out[n++] = profile;
                continue;
            }
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == profile) {
                    out[n++] = profile;
                    break;
                }
            }
        }
        if (n == 0) {
            // 能力表只列了我们没试的 profile（个别 ROM 只报 Main/Extended）：既然上次实测
            // 空档能过，就只试空档，别再把三轮留给注定失败的声明。
            return goodProfile < -1 ? declared : new int[]{-1};
        }
        return java.util.Arrays.copyOf(out, n);
    }

    private static String profileList(MediaCodecInfo.CodecCapabilities caps) {
        StringBuilder sb = new StringBuilder();
        MediaCodecInfo.CodecProfileLevel[] levels = caps.profileLevels;
        if (levels != null) {
            for (MediaCodecInfo.CodecProfileLevel p : levels) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(p.profile).append('/').append(p.level);
            }
        }
        return sb.toString();
    }

    /** 取 {@code info} 这台编码器面向 Surface 输入的能力表，拿不到就返回 null（走乐观降级） */
    private static MediaCodecInfo.CodecCapabilities surfaceCaps(MediaCodecInfo info) {
        if (info == null) {
            return null;
        }
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            return supportsSurface(caps) ? caps : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 把期望尺寸/帧率压到硬件编码器声明的能力范围内。
     * 查询失败（极少见）就原样返回，后续 create 失败还有降级兜底。
     */
    private static int[] fitToCodec(int width, int height, int fps, MediaCodecInfo info) {
        MediaCodecInfo.VideoCapabilities caps = videoCapabilities(info);
        if (caps == null) {
            return new int[]{align16(width), even(height), fps};
        }
        try {
            int alignW = Math.max(2, caps.getWidthAlignment());
            int alignH = Math.max(2, caps.getHeightAlignment());
            // 宽度尽量抬到 16 对齐（前提是能力表声明的对齐本身整除 16）：软件解码端
            // （openh264 的 write_rgba8）只在宽是 8 的倍数时才走 AVX2，否则整帧退回标量逐像素。
            // 实测 1348x2160 那一路 YUV→RGBA 要 28.4ms，同帧率对齐到 1344 只要 2.4ms——
            // 平板投到电脑上「看着比手机卡」就是这几个像素害的。16 而不是 8：多数硬件编码器
            // 本身按 16 对齐，抬到 16 不会让尺寸落到能力表之外。
            if (16 % alignW == 0) {
                alignW = 16;
            }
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
            return new int[]{align16(width), even(height), fps};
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

    /** 查询不到能力表时的兜底：宽度直接按 16 对齐，让软解端至少有机会走 SIMD。 */
    private static int align16(int value) {
        return Math.max(16, value & ~15);
    }
}
