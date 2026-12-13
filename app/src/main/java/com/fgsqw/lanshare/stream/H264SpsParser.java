package com.fgsqw.lanshare.stream;

/**
 * 极简 H.264 SPS 解析器：只读出"这段码流把自己的颜色声明成什么"。
 * <p>投屏排色差时唯一可信的依据就是 SPS 的 VUI：{@code video_full_range_flag}、
 * {@code colour_primaries}、{@code transfer_characteristics}、{@code matrix_coefficients}。
 * 编码端和解码端如果对这几项的理解不一致，就会出现"对比度被拉伸"或整片偏青绿。
 * 这里不做任何解码，只按 H.264 语法把字段读出来打印，便于两端日志对照。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class H264SpsParser {

    /** H.264 常见 profile：这些 profile 的 SPS 里多一段 chroma/bitdepth 语法 */
    private static boolean highProfile(int profile) {
        return profile == 100 || profile == 110 || profile == 122 || profile == 244
                || profile == 44 || profile == 83 || profile == 86 || profile == 118
                || profile == 128 || profile == 138 || profile == 139 || profile == 134
                || profile == 135;
    }

    /**
     * 把 SPS 的关键字段拼成一行可读文本；解析失败返回原因，不抛异常。
     *
     * @param annexB 带起始码的 SPS NAL（csd-0 里的那种）
     */
    public static String describe(byte[] annexB) {
        if (annexB == null || annexB.length < 5) {
            return "SPS 数据为空";
        }
        byte[] rbsp = toRbsp(stripStartCode(annexB));
        if (rbsp == null || rbsp.length < 4) {
            return "SPS 长度不足";
        }
        try {
            // 跳过 1 字节 NAL header
            BitReader reader = new BitReader(rbsp, 1);
            int profile = reader.u(8);
            reader.u(8); // constraint_set flags + reserved
            int level = reader.u(8);
            reader.ue(); // seq_parameter_set_id

            int chromaFormat = 1;
            int depthLuma = 8;
            int depthChroma = 8;
            if (highProfile(profile)) {
                chromaFormat = reader.ue();
                if (chromaFormat == 3) {
                    reader.u(1); // separate_colour_plane_flag
                }
                depthLuma = reader.ue() + 8;
                depthChroma = reader.ue() + 8;
                reader.u(1); // qpprime_y_zero_transform_bypass_flag
                if (reader.u(1) == 1) { // seq_scaling_matrix_present_flag
                    int count = chromaFormat != 3 ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (reader.u(1) == 1) {
                            skipScalingList(reader, i < 6 ? 16 : 64);
                        }
                    }
                }
            }

            reader.ue(); // log2_max_frame_num_minus4
            int pocType = reader.ue();
            if (pocType == 0) {
                reader.ue(); // log2_max_pic_order_cnt_lsb_minus4
            } else if (pocType == 1) {
                reader.u(1);  // delta_pic_order_always_zero_flag
                reader.se();  // offset_for_non_ref_pic
                reader.se();  // offset_for_top_to_bottom_field
                int cycle = reader.ue();
                for (int i = 0; i < cycle; i++) {
                    reader.se();
                }
            }
            reader.ue(); // max_num_ref_frames
            reader.u(1); // gaps_in_frame_num_value_allowed_flag

            int widthMbs = reader.ue() + 1;
            int heightUnits = reader.ue() + 1;
            boolean frameMbsOnly = reader.u(1) == 1;
            if (!frameMbsOnly) {
                reader.u(1); // mb_adaptive_frame_field_flag
            }
            reader.u(1); // direct_8x8_inference_flag

            int cropL = 0;
            int cropR = 0;
            int cropT = 0;
            int cropB = 0;
            if (reader.u(1) == 1) {
                cropL = reader.ue();
                cropR = reader.ue();
                cropT = reader.ue();
                cropB = reader.ue();
            }
            int width = widthMbs * 16 - (cropL + cropR) * 2;
            int height = (frameMbsOnly ? 1 : 2) * heightUnits * 16 - (cropT + cropB) * 2;

            StringBuilder sb = new StringBuilder(128);
            sb.append("profile=").append(profile)
                    .append(" level=").append(level / 10).append('.').append(level % 10)
                    .append(" size=").append(width).append('x').append(height)
                    .append(" chroma=").append(chromaName(chromaFormat))
                    .append(" depth=").append(depthLuma).append('/').append(depthChroma);

            if (reader.u(1) == 0) { // vui_parameters_present_flag
                sb.append(" | 无 VUI：解码端只能按默认值猜（BT.601 + limited）");
                return sb.toString();
            }
            if (reader.u(1) == 1) { // aspect_ratio_info_present_flag
                if (reader.u(8) == 255) {
                    reader.u(16);
                    reader.u(16);
                }
            }
            if (reader.u(1) == 1) { // overscan_info_present_flag
                reader.u(1);
            }
            if (reader.u(1) == 0) { // video_signal_type_present_flag
                sb.append(" | 有 VUI 但没写 video_signal_type：色彩范围/矩阵未声明");
                return sb.toString();
            }
            int videoFormat = reader.u(3);
            int fullRange = reader.u(1);
            sb.append(" | full_range=").append(fullRange)
                    .append(" video_format=").append(videoFormat);
            if (reader.u(1) == 1) { // colour_description_present_flag
                int primaries = reader.u(8);
                int transfer = reader.u(8);
                int matrix = reader.u(8);
                sb.append(" primaries=").append(primaries)
                        .append(" transfer=").append(transfer)
                        .append(" matrix=").append(matrix)
                        .append(" (").append(primariesName(primaries)).append(')');
            } else {
                sb.append(" 未写 colour_description");
            }
            return sb.toString();
        } catch (Exception e) {
            return "SPS 解析失败：" + e;
        }
    }

    private static String chromaName(int idc) {
        switch (idc) {
            case 0:
                return "4:0:0";
            case 1:
                return "4:2:0";
            case 2:
                return "4:2:2";
            case 3:
                return "4:4:4";
            default:
                return "未知(" + idc + ")";
        }
    }

    private static String primariesName(int primaries) {
        switch (primaries) {
            case 1:
                return "BT.709";
            case 5:
                return "BT.601-625";
            case 6:
                return "BT.601-525";
            case 9:
                return "BT.2020";
            default:
                return "primaries" + primaries;
        }
    }

    private static void skipScalingList(BitReader reader, int size) throws Exception {
        int lastScale = 8;
        int nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                nextScale = (lastScale + reader.se() + 256) % 256;
            }
            if (nextScale != 0) {
                lastScale = nextScale;
            }
        }
    }

    /** 去掉 4 字节或 3 字节起始码 */
    private static byte[] stripStartCode(byte[] data) {
        int offset = 0;
        if (data.length > 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1) {
            offset = 4;
        } else if (data.length > 3 && data[0] == 0 && data[1] == 0 && data[2] == 1) {
            offset = 3;
        }
        if (offset == 0) {
            return data;
        }
        byte[] out = new byte[data.length - offset];
        System.arraycopy(data, offset, out, 0, out.length);
        return out;
    }

    /** 去掉防竞争字节 0x000003 -> 0x0000，得到真正的 RBSP */
    private static byte[] toRbsp(byte[] nal) {
        if (nal == null) {
            return null;
        }
        byte[] out = new byte[nal.length];
        int n = 0;
        int zeros = 0;
        for (int i = 0; i < nal.length; i++) {
            int b = nal[i] & 0xFF;
            if (zeros >= 2 && b == 0x03 && i + 1 < nal.length && (nal[i + 1] & 0xFF) <= 0x03) {
                zeros = 0;
                continue;
            }
            out[n++] = nal[i];
            zeros = b == 0 ? zeros + 1 : 0;
        }
        byte[] trimmed = new byte[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    /** 只做指数哥伦布和定长读取，越界即抛，由外层兜住 */
    private static final class BitReader {
        private final byte[] data;
        private int bitPos;

        BitReader(byte[] data, int byteOffset) {
            this.data = data;
            this.bitPos = byteOffset * 8;
        }

        int u(int bits) throws Exception {
            int value = 0;
            for (int i = 0; i < bits; i++) {
                if (bitPos >= data.length * 8) {
                    throw new Exception("SPS 提前结束");
                }
                int byteIndex = bitPos >> 3;
                int bitIndex = 7 - (bitPos & 7);
                value = (value << 1) | ((data[byteIndex] >> bitIndex) & 1);
                bitPos++;
            }
            return value;
        }

        int ue() throws Exception {
            int leadingZeros = 0;
            while (true) {
                if (bitPos >= data.length * 8) {
                    throw new Exception("SPS 提前结束");
                }
                int byteIndex = bitPos >> 3;
                int bitIndex = 7 - (bitPos & 7);
                int bit = (data[byteIndex] >> bitIndex) & 1;
                bitPos++;
                if (bit == 1) {
                    break;
                }
                if (++leadingZeros > 31) {
                    throw new Exception("指数哥伦布码过长");
                }
            }
            if (leadingZeros == 0) {
                return 0;
            }
            long value = (1L << leadingZeros) - 1 + u(leadingZeros);
            if (value > Integer.MAX_VALUE) {
                throw new Exception("指数哥伦布值越界");
            }
            return (int) value;
        }

        int se() throws Exception {
            int ue = ue();
            int half = (ue + 1) / 2;
            return (ue & 1) == 1 ? half : -half;
        }
    }
}
