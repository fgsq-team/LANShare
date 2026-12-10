package com.fgsqw.lanshare.stream;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把 MediaCodec 输出的 H.264 码流封装成浏览器 MSE 可直接追加的 fMP4 片段。
 * 只负责封装，不涉及任何 Android 平台 API。
 *
 * @author fgsq
 * @version 1.0
 */
public class H264Mp4Muxer {

    private static final int TIMESCALE = 90000;
    /** 帧长下限，避免 pts 抖动或回退造成 0 时长 */
    private static final long MIN_SAMPLE_DURATION = TIMESCALE / 120;
    /** 帧长上限：画面长时间静止时不要撑出几秒的空档，否则播放器要等到下一个片段才能继续 */
    private static final long MAX_SAMPLE_DURATION = TIMESCALE * 2;

    private final int width;
    private final int height;
    private final int sampleDuration;

    private byte[] sps;
    private byte[] pps;
    private byte[] initSegment;
    private String mimeType;
    private int sequenceNumber;
    private long lastPts;
    private long elapsed;

    public H264Mp4Muxer(int width, int height, int fps) {
        this.width = width;
        this.height = height;
        this.sampleDuration = Math.max(1, TIMESCALE / Math.max(1, fps));
    }

    public synchronized boolean isReady() {
        return initSegment != null;
    }

    public synchronized byte[] getInitSegment() {
        return initSegment;
    }

    public synchronized String getMimeType() {
        return mimeType;
    }

    /**
     * 用 SPS/PPS 生成 init segment（ftyp + moov）。
     */
    public synchronized void setCodecConfig(List<byte[]> spsList, List<byte[]> ppsList) {
        if (spsList.isEmpty() || ppsList.isEmpty()) {
            return;
        }
        sps = spsList.get(0);
        pps = ppsList.get(0);
        mimeType = String.format(Locale.US, "video/mp4; codecs=\"avc1.%02X%02X%02X\"",
                sps[1] & 0xFF, sps[2] & 0xFF, sps[3] & 0xFF);
        initSegment = concat(buildFtyp(), buildMoov());
        sequenceNumber = 0;
        lastPts = -1;
        elapsed = 0;
    }

    /**
     * 生成单个 media segment（moof + mdat），sample 必须已经是 AVCC 长度前缀格式。
     *
     * @param ptsUs 编码器给的帧时间戳（微秒），用它算真实帧长
     */
    public synchronized byte[] createFragment(byte[] sample, boolean keyFrame, long ptsUs) {
        if (initSegment == null) {
            return null;
        }
        sequenceNumber++;
        int duration = nextDuration(ptsUs);
        long decodeTime = elapsed;
        elapsed += duration;

        byte[] mfhd = fullBox("mfhd", 0, 0, u32(sequenceNumber));
        byte[] tfhd = fullBox("tfhd", 0, 0x020000, u32(1));
        byte[] tfdt = fullBox("tfdt", 1, 0, u64(decodeTime));

        Builder trunPayload = new Builder();
        trunPayload.u32(1);                       // sample_count
        trunPayload.u32(0);                       // data_offset 占位，稍后回填
        trunPayload.u32(duration);             // sample_duration
        trunPayload.u32(sample.length);           // sample_size
        trunPayload.u32(keyFrame ? 0x02000000 : 0x01010000);
        trunPayload.u32(0);                       // composition_time_offset
        byte[] trun = fullBox("trun", 1, 0x000F01, trunPayload.build());

        int moofSize = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + trun.length;
        int dataOffset = moofSize + 8;
        trun[16] = (byte) (dataOffset >>> 24);
        trun[17] = (byte) (dataOffset >>> 16);
        trun[18] = (byte) (dataOffset >>> 8);
        trun[19] = (byte) dataOffset;

        byte[] traf = box("traf", tfhd, tfdt, trun);
        byte[] moof = box("moof", mfhd, traf);
        byte[] mdat = box("mdat", sample);
        return concat(moof, mdat);
    }

    // ==================== NAL 解析 ====================

    /**
     * 按 pts 差值取帧长，钳在 [8ms, 2s] 之间。静止画面只有零星几帧时，固定帧长会让媒体时长远慢于墙钟，
     * 播放器始终贴在缓冲末尾反复 ended/暂停；用真实间隔把静止画面“撑住”就不饿了。
     */
    private int nextDuration(long ptsUs) {
        if (ptsUs <= 0) {
            return sampleDuration;
        }
        long pts = ptsUs * TIMESCALE / 1_000_000L;
        long delta = lastPts < 0 ? sampleDuration : pts - lastPts;
        lastPts = pts;
        return (int) Math.min(MAX_SAMPLE_DURATION, Math.max(MIN_SAMPLE_DURATION, delta));
    }

    /**
     * 解析 Annex B 或 AVCC 码流，返回全部 NAL 单元（含 1 字节 NAL 头）。
     */
    public static List<byte[]> parseNalUnits(byte[] data) {
        List<byte[]> nals = new ArrayList<>();
        if (data == null || data.length < 2) {
            return nals;
        }
        // AVCC 的 4 字节长度前缀可能正好是 00 00 01 xx，所以先按 AVCC 严格校验，失败再按 Annex B 扫描
        List<byte[]> avcc = parseAvcc(data);
        if (!avcc.isEmpty()) {
            return avcc;
        }
        return parseAnnexB(data);
    }

    private static List<byte[]> parseAnnexB(byte[] data) {
        List<byte[]> nals = new ArrayList<>();
        int start = -1;
        int i = 0;
        while (i < data.length) {
            int codeLen = 0;
            if (i + 3 <= data.length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                codeLen = 3;
            } else if (i + 4 <= data.length && data[i] == 0 && data[i + 1] == 0
                    && data[i + 2] == 0 && data[i + 3] == 1) {
                codeLen = 4;
            }
            if (codeLen > 0) {
                if (start >= 0 && i > start) {
                    nals.add(copyOfRange(data, start, i));
                }
                start = i + codeLen;
                i = start;
            } else {
                i++;
            }
        }
        if (start >= 0 && start < data.length) {
            nals.add(copyOfRange(data, start, data.length));
        }
        return nals;
    }

    private static List<byte[]> parseAvcc(byte[] data) {
        List<byte[]> nals = new ArrayList<>();
        int pos = 0;
        while (pos + 4 <= data.length) {
            int size = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (size <= 0 || pos + 4 + size > data.length) {
                return new ArrayList<>();
            }
            byte header = data[pos + 4];
            int type = header & 0x1F;
            // forbidden_zero_bit 必须为 0，且 NAL 类型落在合法范围内，否则说明这不是 AVCC
            if ((header & 0x80) != 0 || type == 0 || type > 20) {
                return new ArrayList<>();
            }
            nals.add(copyOfRange(data, pos + 4, pos + 4 + size));
            pos += 4 + size;
        }
        if (pos != data.length) {
            return new ArrayList<>();
        }
        return nals;
    }

    /**
     * 从 codec config 数据中提取 SPS / PPS。
     */
    public static void collectConfig(byte[] data, List<byte[]> spsList, List<byte[]> ppsList) {
        for (byte[] nal : parseNalUnits(data)) {
            int type = nal[0] & 0x1F;
            if (type == 7) {
                spsList.add(nal);
            } else if (type == 8) {
                ppsList.add(nal);
            }
        }
    }

    /**
     * 把一帧码流归一化为 AVCC，并剔除参数集 NAL。
     */
    public static byte[] toAvccSample(byte[] data) {
        List<byte[]> nals = parseNalUnits(data);
        if (nals.isEmpty()) {
            return null;
        }
        Builder builder = new Builder();
        int count = 0;
        for (byte[] nal : nals) {
            int type = nal[0] & 0x1F;
            if (type == 7 || type == 8) {
                continue;
            }
            builder.u32(nal.length);
            builder.bytes(nal);
            count++;
        }
        return count == 0 ? null : builder.build();
    }

    // ==================== init segment ====================

    private byte[] buildFtyp() {
        Builder builder = new Builder();
        builder.ascii("isom");
        builder.u32(0x200);
        builder.ascii("isom");
        builder.ascii("iso2");
        builder.ascii("avc1");
        builder.ascii("mp41");
        return box("ftyp", builder.build());
    }

    private byte[] buildMoov() {
        Builder mvhd = new Builder();
        mvhd.u32(0);                     // creation_time
        mvhd.u32(0);                     // modification_time
        mvhd.u32(1000);                  // timescale
        mvhd.u32(0);                     // duration
        mvhd.u32(0x00010000);            // rate
        mvhd.u16(0x0100);                // volume
        mvhd.u16(0);
        mvhd.u32(0);
        mvhd.u32(0);
        matrix(mvhd);
        mvhd.zeros(24);
        mvhd.u32(2);                     // next_track_ID

        Builder tkhd = new Builder();
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u32(1);                     // track_ID
        tkhd.u32(0);
        tkhd.u32(0);                     // duration
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u16(0);                     // layer
        tkhd.u16(0);                     // alternate_group
        tkhd.u16(0);                     // volume
        tkhd.u16(0);
        matrix(tkhd);
        tkhd.u32(width << 16);
        tkhd.u32(height << 16);

        Builder mdhd = new Builder();
        mdhd.u32(0);
        mdhd.u32(0);
        mdhd.u32(TIMESCALE);
        mdhd.u32(0);
        mdhd.u16(0x55C4);                // language "und"
        mdhd.u16(0);

        Builder hdlr = new Builder();
        hdlr.u32(0);
        hdlr.ascii("vide");
        hdlr.zeros(12);
        hdlr.ascii("VideoHandler");
        hdlr.u8(0);

        Builder vmhd = new Builder();
        vmhd.u16(0);
        vmhd.u16(0);
        vmhd.u16(0);
        vmhd.u16(0);

        byte[] dref = fullBox("dref", 0, 0, u32(1), fullBox("url ", 0, 1));
        byte[] dinf = box("dinf", dref);

        Builder stsd = new Builder();
        stsd.u32(1);
        stsd.bytes(buildAvc1());
        byte[] stbl = box("stbl",
                fullBox("stsd", 0, 0, stsd.build()),
                fullBox("stts", 0, 0, u32(0)),
                fullBox("stsc", 0, 0, u32(0)),
                fullBox("stsz", 0, 0, u32(0), u32(0)),
                fullBox("stco", 0, 0, u32(0)));

        byte[] minf = box("minf", fullBox("vmhd", 0, 1, vmhd.build()), dinf, stbl);
        byte[] mdia = box("mdia", fullBox("mdhd", 0, 0, mdhd.build()),
                fullBox("hdlr", 0, 0, hdlr.build()), minf);
        byte[] trak = box("trak", fullBox("tkhd", 0, 3, tkhd.build()), mdia);

        Builder trex = new Builder();
        trex.u32(1);                     // track_ID
        trex.u32(1);                     // default_sample_description_index
        trex.u32(0);                     // default_sample_duration
        trex.u32(0);                     // default_sample_size
        trex.u32(0);                     // default_sample_flags
        byte[] mvex = box("mvex", fullBox("trex", 0, 0, trex.build()));

        return box("moov", fullBox("mvhd", 0, 0, mvhd.build()), trak, mvex);
    }

    private byte[] buildAvc1() {
        Builder builder = new Builder();
        builder.zeros(6);
        builder.u16(1);                  // data_reference_index
        builder.u16(0);
        builder.u16(0);
        builder.zeros(12);
        builder.u16(width);
        builder.u16(height);
        builder.u32(0x00480000);
        builder.u32(0x00480000);
        builder.u32(0);
        builder.u16(1);                  // frame_count
        builder.zeros(32);
        builder.u16(0x0018);             // depth
        builder.u16(0xFFFF);
        builder.bytes(buildAvcC());
        return box("avc1", builder.build());
    }

    private byte[] buildAvcC() {
        Builder builder = new Builder();
        builder.u8(1);                                   // configurationVersion
        builder.u8(sps[1] & 0xFF);                       // AVCProfileIndication
        builder.u8(sps[2] & 0xFF);                       // profile_compatibility
        builder.u8(sps[3] & 0xFF);                       // AVCLevelIndication
        builder.u8(0xFF);                                // lengthSizeMinusOne = 3
        builder.u8(0xE1);                                // numOfSequenceParameterSets = 1
        builder.u16(sps.length);
        builder.bytes(sps);
        builder.u8(1);                                   // numOfPictureParameterSets = 1
        builder.u16(pps.length);
        builder.bytes(pps);
        return box("avcC", builder.build());
    }

    private static void matrix(Builder builder) {
        builder.u32(0x00010000);
        builder.u32(0);
        builder.u32(0);
        builder.u32(0);
        builder.u32(0x00010000);
        builder.u32(0);
        builder.u32(0);
        builder.u32(0);
        builder.u32(0x40000000);
    }

    // ==================== 字节工具 ====================

    static byte[] u32(int value) {
        return new byte[]{
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
    }

    static byte[] u64(long value) {
        return new byte[]{
                (byte) (value >>> 56), (byte) (value >>> 48), (byte) (value >>> 40), (byte) (value >>> 32),
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
    }

    static byte[] box(String type, byte[]... payloads) {
        int size = 8;
        for (byte[] payload : payloads) {
            size += payload.length;
        }
        Builder builder = new Builder();
        builder.u32(size);
        builder.ascii(type);
        for (byte[] payload : payloads) {
            builder.bytes(payload);
        }
        return builder.build();
    }

    static byte[] fullBox(String type, int version, int flags, byte[]... payloads) {
        Builder builder = new Builder();
        builder.u8(version);
        builder.u8((flags >>> 16) & 0xFF);
        builder.u8((flags >>> 8) & 0xFF);
        builder.u8(flags & 0xFF);
        for (byte[] payload : payloads) {
            builder.bytes(payload);
        }
        return box(type, builder.build());
    }

    static byte[] concat(byte[]... arrays) {
        int size = 0;
        for (byte[] array : arrays) {
            size += array.length;
        }
        byte[] result = new byte[size];
        int pos = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, result, pos, array.length);
            pos += array.length;
        }
        return result;
    }

    private static byte[] copyOfRange(byte[] data, int from, int to) {
        byte[] result = new byte[to - from];
        System.arraycopy(data, from, result, 0, result.length);
        return result;
    }

    static final class Builder {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void u8(int value) {
            out.write(value & 0xFF);
        }

        void u16(int value) {
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
        }

        void u32(int value) {
            out.write((value >>> 24) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
        }

        void u64(long value) {
            out.write((int) ((value >>> 56) & 0xFF));
            out.write((int) ((value >>> 48) & 0xFF));
            out.write((int) ((value >>> 40) & 0xFF));
            out.write((int) ((value >>> 32) & 0xFF));
            out.write((int) ((value >>> 24) & 0xFF));
            out.write((int) ((value >>> 16) & 0xFF));
            out.write((int) ((value >>> 8) & 0xFF));
            out.write((int) (value & 0xFF));
        }

        void zeros(int count) {
            for (int i = 0; i < count; i++) {
                out.write(0);
            }
        }

        void ascii(String value) {
            for (int i = 0; i < value.length(); i++) {
                out.write(value.charAt(i) & 0xFF);
            }
        }

        void bytes(byte[] value) {
            out.write(value, 0, value.length);
        }

        byte[] build() {
            return out.toByteArray();
        }
    }
}
