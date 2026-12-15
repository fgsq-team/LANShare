package com.fgsqw.lanshare.stream;

import android.annotation.TargetApi;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 系统内录（Android 10+ AudioPlaybackCapture）→ PCM → AAC-LC。
 * 不负责 MP4 封装，编码结果连同时间戳交给回调，由投屏服务统一打时间轴。
 * 关闭时释放采集与编码器，算力占用归零。
 *
 * @author fgsq
 * @version 1.0
 */
@TargetApi(Build.VERSION_CODES.Q)
public final class ScreenAudioCapture {

    public interface Callback {
        void onFormat(int sampleRate, int channels, byte[] audioSpecificConfig);

        void onFrame(byte[] aac, long ptsUs);

        void onError(String message);
    }

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int BIT_RATE = 128_000;
    private static final int READ_BYTES = 4096;

    private final MediaProjection projection;
    private final Callback callback;

    private AudioRecord record;
    private MediaCodec encoder;
    private Thread thread;
    private volatile boolean running;
    // 采集线程自己的统计：编码器满而丢帧是唯一会让音频时间线比墙钟短的原因，量出来才知道卡顿在哪一侧
    private int statFrames;
    private int statDrops;
    private long statStartUs;

    public ScreenAudioCapture(MediaProjection projection, Callback callback) {
        this.projection = projection;
        this.callback = callback;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            createRecorder();
            createEncoder();
        } catch (Exception e) {
            release();
            callback.onError(e.getMessage());
            return;
        }
        running = true;
        thread = new Thread(this::loop, "screen-audio");
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        // 先停 AudioRecord，read() 才能立刻返回，否则 join 会等满超时
        AudioRecord recorder = record;
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (Exception ignored) {
            }
        }
        Thread worker = thread;
        thread = null;
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
            try {
                worker.join(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        release();
    }

    private void createRecorder() {
        AudioPlaybackCaptureConfiguration config =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        int minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        // 旧值 Math.max(minBuffer*2, SAMPLE_RATE/5*4) 下限就是 38400B = 200ms 音频，
        // 光采集缓冲就比整条视频链路的端到端延迟还大，声音必然落后画面。
        // 实时流只要够一次系统调度即可：以一帧 AAC 对应的 4096B 为单位，留 2 帧余量，
        // 但不小于系统要求的最小缓冲，避免 underrun。
        int bufferSize = Math.max(minBuffer, READ_BYTES * 2);
        android.util.Log.d("ScreenAudioCapture", "recorder minBuffer=" + minBuffer
                + " bufferSize=" + bufferSize + " (" + (bufferSize * 1000L / (SAMPLE_RATE * 4)) + "ms)");
        record = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build())
                .setBufferSizeInBytes(bufferSize)
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("AudioRecord unavailable");
        }
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("AudioRecord not recording");
        }
    }

    private void createEncoder() throws IOException {
        MediaFormat format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_BYTES * 4);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
    }

    private void loop() {
        byte[] pcm = new byte[READ_BYTES];
        long lastPtsUs = 0;
        try {
            while (running) {
                int read = record.read(pcm, 0, pcm.length);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_DEAD_OBJECT) {
                        break;
                    }
                    continue;
                }
                read &= ~1;
                if (read == 0) {
                    continue;
                }
                // PTS 用 MONOTONIC 墙钟，与视频编码器 PTS 同一时间基准。
                // 之前按累计采样数推算，read 偶发失败时会落后并持续漂移，
                // 导致浏览器端不断 seek 追赶，表现为“越跑越卡”。
                long ptsUs = System.nanoTime() / 1000;
                if (ptsUs <= lastPtsUs) {
                    ptsUs = lastPtsUs + 1;
                }
                lastPtsUs = ptsUs;
                // 编码器短暂满时不退出线程，丢这一帧继续采集即可；
                // 之前直接 break 会让音频永久停止，只有重启 app 才恢复。
                if (!feed(pcm, read, ptsUs)) {
                    statDrops++;
                }
                statFrames++;
                if (statStartUs == 0) {
                    statStartUs = ptsUs;
                }
                if (statFrames % 512 == 0) {
                    // 媒体时长 / 墙钟 明显小于 1 才说明丢帧到了能听出来的程度
                    android.util.Log.d("ScreenAudioCapture", "stat frames=" + statFrames
                            + " drop=" + statDrops + " media="
                            + String.format(java.util.Locale.US, "%.2fs", statFrames * 1024.0 / SAMPLE_RATE)
                            + " wall=" + String.format(java.util.Locale.US, "%.2fs",
                            (ptsUs - statStartUs) / 1e6));
                }
                drain(0);
            }
        } catch (Exception e) {
            if (running) {
                callback.onError(e.getMessage());
            }
        }
    }

    private boolean feed(byte[] pcm, int size, long ptsUs) {
        long deadline = System.nanoTime() + 20_000_000L;
        while (running) {
            int index = encoder.dequeueInputBuffer(5_000);
            if (index >= 0) {
                ByteBuffer input = encoder.getInputBuffer(index);
                if (input == null) {
                    continue;
                }
                input.clear();
                input.put(pcm, 0, size);
                encoder.queueInputBuffer(index, 0, size, ptsUs, 0);
                return true;
            }
            drain(0);
            if (System.nanoTime() > deadline) {
                return false;
            }
        }
        return false;
    }

    private void drain(long timeoutUs) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running || timeoutUs > 0) {
            int index = encoder.dequeueOutputBuffer(info, timeoutUs);
            timeoutUs = 0;
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readOutputFormat();
                continue;
            }
            if (index < 0) {
                continue;
            }
            try {
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer buffer = encoder.getOutputBuffer(index);
                    if (buffer != null) {
                        byte[] data = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.get(data, 0, info.size);
                        callback.onFrame(data, info.presentationTimeUs);
                    }
                }
            } finally {
                encoder.releaseOutputBuffer(index, false);
            }
        }
    }

    private void readOutputFormat() {
        MediaFormat format = encoder.getOutputFormat();
        int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, SAMPLE_RATE);
        int channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, CHANNELS);
        byte[] asc = null;
        ByteBuffer csd = format.getByteBuffer("csd-0");
        if (csd != null) {
            asc = new byte[csd.remaining()];
            csd.get(asc);
        }
        callback.onFormat(rate, channelCount, asc);
    }

    private void release() {
        running = false;
        if (record != null) {
            try {
                record.stop();
            } catch (Exception ignored) {
            }
            record.release();
            record = null;
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            encoder.release();
            encoder = null;
        }
    }
}
