package com.fgsqw.lanshare.stream;

/**
 * 把 AAC 编码结果封装成独立的音频 fMP4 片段（单独一个 MSE SourceBuffer 追加）。
 * 时间轴只认两件事：首帧按视频零点对齐一次，之后 tfdt 逐段累加。曾经按墙钟绝对定位
 * （tfdt = pts - base），采集线程一停顿或客户端丢一段，缓冲里就留下几百毫秒到几秒的空洞，
 * 播放器卡在洞口反复重播旧音频。
 *
 * 帧长一律声明 1024，不能像视频轨那样按 pts 差取整段：AAC 每帧解码出来恒为 1024 个采样，
 * 容器声明的时长和实际采样数不符时，浏览器会插静音或丢样本去对齐，听感就是细碎的顿挫。
 * 采集丢帧因此表现为媒体时间线比墙钟短一截（交给播放端小幅变速追回），而不是缓冲里出现空洞。
 *
 * @author fgsq
 * @version 1.0
 */
public class AudioMp4Muxer {

    /** AAC-LC 每帧固定 1024 个采样，也是唯一允许写进 trun 的帧长 */
    private static final int SAMPLE_DURATION = 1024;

    private final int sampleRate;
    private final int channels;

    private byte[] initSegment;
    private String mimeType;
    private int sequenceNumber;
    private long nextDecodeTime;
    private long basePtsUs = -1;
    private boolean anchored;

    public AudioMp4Muxer(int sampleRate, int channels) {
        this.sampleRate = sampleRate;
        this.channels = channels;
    }

    /**
     * 重新对齐到视频轨的零点并清空时间轴（视频重配/旋转后调用，否则两条轨各自的起点会差出一截，
     * 播放器只能一直超速追）。
     */
    public synchronized void anchor(long basePts) {
        this.basePtsUs = basePts;
        restart();
    }

    /** 时间轴归零，下一个片段从对齐点（或 0）重新开始 */
    public synchronized void restart() {
        sequenceNumber = 0;
        nextDecodeTime = 0;
        anchored = false;
    }

    public synchronized boolean isReady() {
        return initSegment != null;
    }

    public synchronized String getMimeType() {
        return mimeType;
    }

    /**
     * @param audioSpecificConfig 编码器 csd-0（MPEG-4 AudioSpecificConfig），可为空，空则按 48k 立体声推导
     */
    public synchronized void setCodecConfig(byte[] audioSpecificConfig) {
        byte[] asc = audioSpecificConfig;
        if (asc == null || asc.length < 2) {
            asc = defaultAudioSpecificConfig();
        }
        mimeType = "audio/mp4; codecs=\"mp4a.40.2\"";
        initSegment = H264Mp4Muxer.concat(buildFtyp(), buildMoov(asc));
        restart();
    }

    public synchronized byte[] getInitSegment() {
        return initSegment;
    }

    public synchronized byte[] createFragment(byte[] sample, long ptsUs) {
        if (initSegment == null) {
            return null;
        }
        sequenceNumber++;
        if (!anchored) {
            anchored = true;
            long offset = basePtsUs > 0 && ptsUs > basePtsUs
                    ? (ptsUs - basePtsUs) * sampleRate / 1_000_000L : 0;
            // 只有首帧按墙钟对齐一次，之后一律累计，空洞不存在
            nextDecodeTime = Math.min(Math.max(0, offset), 5L * sampleRate);
        }
        long decodeTime = nextDecodeTime;
        nextDecodeTime = decodeTime + SAMPLE_DURATION;

        byte[] mfhd = H264Mp4Muxer.fullBox("mfhd", 0, 0, H264Mp4Muxer.u32(sequenceNumber));
        byte[] tfhd = H264Mp4Muxer.fullBox("tfhd", 0, 0x020000, H264Mp4Muxer.u32(1));
        byte[] tfdt = H264Mp4Muxer.fullBox("tfdt", 1, 0, H264Mp4Muxer.u64(decodeTime));

        H264Mp4Muxer.Builder trunPayload = new H264Mp4Muxer.Builder();
        trunPayload.u32(1);
        trunPayload.u32(0);
        trunPayload.u32(SAMPLE_DURATION);
        trunPayload.u32(sample.length);
        trunPayload.u32(0x02000000);
        trunPayload.u32(0);
        byte[] trun = H264Mp4Muxer.fullBox("trun", 1, 0x000F01, trunPayload.build());

        int moofSize = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + trun.length;
        int dataOffset = moofSize + 8;
        trun[16] = (byte) (dataOffset >>> 24);
        trun[17] = (byte) (dataOffset >>> 16);
        trun[18] = (byte) (dataOffset >>> 8);
        trun[19] = (byte) dataOffset;

        byte[] traf = H264Mp4Muxer.box("traf", tfhd, tfdt, trun);
        byte[] moof = H264Mp4Muxer.box("moof", mfhd, traf);
        byte[] mdat = H264Mp4Muxer.box("mdat", sample);
        return H264Mp4Muxer.concat(moof, mdat);
    }

    /**
     * 没有 csd-0 时按 AAC-LC 推导：5 位 objectType=2，4 位采样率索引，4 位声道数。
     */
    private byte[] defaultAudioSpecificConfig() {
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                16000, 12000, 11025, 8000, 7350};
        int index = 4;
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == sampleRate) {
                index = i;
                break;
            }
        }
        int value = (2 << 11) | (index << 7) | ((channels & 0x0F) << 3);
        return new byte[]{(byte) (value >>> 8), (byte) value};
    }

    private byte[] buildFtyp() {
        H264Mp4Muxer.Builder builder = new H264Mp4Muxer.Builder();
        builder.ascii("isom");
        builder.u32(0x200);
        builder.ascii("isom");
        builder.ascii("iso2");
        builder.ascii("mp41");
        return H264Mp4Muxer.box("ftyp", builder.build());
    }

    private byte[] buildMoov(byte[] asc) {
        H264Mp4Muxer.Builder mvhd = new H264Mp4Muxer.Builder();
        mvhd.u32(0);
        mvhd.u32(0);
        mvhd.u32(1000);
        mvhd.u32(0);
        mvhd.u32(0x00010000);
        mvhd.u16(0x0100);
        mvhd.u16(0);
        mvhd.u32(0);
        mvhd.u32(0);
        matrix(mvhd);
        mvhd.zeros(24);
        mvhd.u32(2);

        H264Mp4Muxer.Builder tkhd = new H264Mp4Muxer.Builder();
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u32(1);
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u32(0);
        tkhd.u16(0);
        tkhd.u16(1);
        tkhd.u16(0x0100);
        tkhd.u16(0);
        matrix(tkhd);
        tkhd.u32(0);
        tkhd.u32(0);

        H264Mp4Muxer.Builder mdhd = new H264Mp4Muxer.Builder();
        mdhd.u32(0);
        mdhd.u32(0);
        mdhd.u32(sampleRate);
        mdhd.u32(0);
        mdhd.u16(0x55C4);
        mdhd.u16(0);

        H264Mp4Muxer.Builder hdlr = new H264Mp4Muxer.Builder();
        hdlr.u32(0);
        hdlr.ascii("soun");
        hdlr.zeros(12);
        hdlr.ascii("SoundHandler");
        hdlr.u8(0);

        byte[] dref = H264Mp4Muxer.fullBox("dref", 0, 0, H264Mp4Muxer.u32(1),
                H264Mp4Muxer.fullBox("url ", 0, 1));
        byte[] dinf = H264Mp4Muxer.box("dinf", dref);

        H264Mp4Muxer.Builder stsd = new H264Mp4Muxer.Builder();
        stsd.u32(1);
        stsd.bytes(buildMp4a(asc));
        byte[] stbl = H264Mp4Muxer.box("stbl",
                H264Mp4Muxer.fullBox("stsd", 0, 0, stsd.build()),
                H264Mp4Muxer.fullBox("stts", 0, 0, H264Mp4Muxer.u32(0)),
                H264Mp4Muxer.fullBox("stsc", 0, 0, H264Mp4Muxer.u32(0)),
                H264Mp4Muxer.fullBox("stsz", 0, 0, H264Mp4Muxer.u32(0), H264Mp4Muxer.u32(0)),
                H264Mp4Muxer.fullBox("stco", 0, 0, H264Mp4Muxer.u32(0)));

        byte[] smhd = H264Mp4Muxer.fullBox("smhd", 0, 0, H264Mp4Muxer.u32(0));
        byte[] minf = H264Mp4Muxer.box("minf", smhd, dinf, stbl);
        byte[] mdia = H264Mp4Muxer.box("mdia",
                H264Mp4Muxer.fullBox("mdhd", 0, 0, mdhd.build()),
                H264Mp4Muxer.fullBox("hdlr", 0, 0, hdlr.build()), minf);
        byte[] trak = H264Mp4Muxer.box("trak",
                H264Mp4Muxer.fullBox("tkhd", 0, 3, tkhd.build()), mdia);

        H264Mp4Muxer.Builder trex = new H264Mp4Muxer.Builder();
        trex.u32(1);
        trex.u32(1);
        trex.u32(0);
        trex.u32(0);
        trex.u32(0);
        byte[] mvex = H264Mp4Muxer.box("mvex",
                H264Mp4Muxer.fullBox("trex", 0, 0, trex.build()));

        return H264Mp4Muxer.box("moov",
                H264Mp4Muxer.fullBox("mvhd", 0, 0, mvhd.build()), trak, mvex);
    }

    private byte[] buildMp4a(byte[] asc) {
        H264Mp4Muxer.Builder builder = new H264Mp4Muxer.Builder();
        builder.zeros(6);
        builder.u16(1);
        builder.u16(0);
        builder.u16(0);
        builder.u32(0);
        builder.u16(channels);
        builder.u16(16);
        builder.u16(0);
        builder.u16(0);
        builder.u32(sampleRate << 16);
        builder.bytes(buildEsds(asc));
        return H264Mp4Muxer.box("mp4a", builder.build());
    }

    private byte[] buildEsds(byte[] asc) {
        byte[] decoderSpecific = descriptor(0x05, asc);
        H264Mp4Muxer.Builder decoderConfig = new H264Mp4Muxer.Builder();
        decoderConfig.u8(0x40);              // MPEG-4 Audio
        decoderConfig.u8(0x15);              // AudioStream
        decoderConfig.zeros(3);              // bufferSizeDB
        decoderConfig.u32(128_000);          // maxBitrate
        decoderConfig.u32(128_000);          // avgBitrate
        decoderConfig.bytes(decoderSpecific);
        byte[] decoderConfigDescriptor = descriptor(0x04, decoderConfig.build());

        H264Mp4Muxer.Builder es = new H264Mp4Muxer.Builder();
        es.u16(1);                           // ES_ID
        es.u8(0);
        es.bytes(decoderConfigDescriptor);
        es.bytes(descriptor(0x06, new byte[]{0x02}));
        byte[] esDescriptor = descriptor(0x03, es.build());

        return H264Mp4Muxer.fullBox("esds", 0, 0, esDescriptor);
    }

    private static byte[] descriptor(int tag, byte[] payload) {
        H264Mp4Muxer.Builder builder = new H264Mp4Muxer.Builder();
        builder.u8(tag);
        // 4 字节扩展长度编码，兼容小于 128 和更大的负载
        builder.u8(0x80 | ((payload.length >>> 21) & 0x7F));
        builder.u8(0x80 | ((payload.length >>> 14) & 0x7F));
        builder.u8(0x80 | ((payload.length >>> 7) & 0x7F));
        builder.u8(payload.length & 0x7F);
        builder.bytes(payload);
        return builder.build();
    }

    private static void matrix(H264Mp4Muxer.Builder builder) {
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
}
