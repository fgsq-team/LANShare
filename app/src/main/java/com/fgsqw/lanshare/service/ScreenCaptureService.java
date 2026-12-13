package com.fgsqw.lanshare.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.stream.AudioMp4Muxer;
import com.fgsqw.lanshare.stream.H264Encoder;
import com.fgsqw.lanshare.stream.H264StreamDrainer;
import com.fgsqw.lanshare.stream.ScreenAudioCapture;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.toast.T;

import java.io.IOException;

/**
 * 投屏前台服务：MediaProjection + VirtualDisplay + MediaCodec(H.264)。
 * 编码结果经 fMP4 封装后由 {@link StreamManager} 推送给网页端。
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenCaptureService extends Service {

    private static final String ACTION_START = "com.fgsqw.lanshare.action.SCREEN_START";
    private static final String ACTION_STOP = "com.fgsqw.lanshare.action.SCREEN_STOP";
    private static final String ACTION_AUDIO = "com.fgsqw.lanshare.action.SCREEN_AUDIO";
    private static final String EXTRA_RESULT_CODE = "resultCode";
    private static final String EXTRA_RESULT_DATA = "resultData";
    private static final String EXTRA_AUDIO_ON = "audioOn";

    private static final String CHANNEL_ID = "screen_cast_alert";
    private static final String LEGACY_CHANNEL_ID = "screen_cast";
    private static final int NOTIFICATION_ID = 0x5C7F;

    private static final int MAX_LONG_SIDE = 1280;
    private static final int FPS = 30;
    private static final int AUDIO_SAMPLE_RATE = 48000;
    private static final int AUDIO_CHANNELS = 2;
    private static final long AUDIO_BASE_RETRY_MS = 100;

    private final StreamManager streamManager = StreamManager.getScreen();

    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private MediaCodec encoder;
    private Surface inputSurface;
    private VirtualDisplay virtualDisplay;
    private HandlerThread codecThread;
    private Handler codecHandler;
    private H264StreamDrainer drainer;
    private Thread drainThread;

    private AudioMp4Muxer audioMuxer;
    private ScreenAudioCapture audioCapture;
    private volatile boolean audioWanted;

    private volatile boolean running;
    private int width;
    private int height;

    public static void start(Context context, int resultCode, Intent data) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_RESULT_CODE, resultCode);
        intent.putExtra(EXTRA_RESULT_DATA, data);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_STOP);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    /**
     * 网页端开关声音：只是转发，能力不足时服务端会回 audio=false 的状态。
     */
    public static void setAudio(Context context, boolean on) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_AUDIO);
        intent.putExtra(EXTRA_AUDIO_ON, on);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundNotification();
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            audioWanted = false;
            stopAudio();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_AUDIO.equals(intent.getAction())) {
            audioWanted = intent.getBooleanExtra(EXTRA_AUDIO_ON, false);
            if (audioWanted) {
                applyAudio();
            } else {
                stopAudio();
            }
            return START_NOT_STICKY;
        }
        if (running) {
            if (audioWanted) {
                applyAudio();
            }
            return START_NOT_STICKY;
        }
        try {
            startCapture(intent.getIntExtra(EXTRA_RESULT_CODE, 0),
                    intent.getParcelableExtra(EXTRA_RESULT_DATA));
        } catch (Exception e) {
            streamManager.onCaptureError(e.getMessage());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /**
     * 拉起系统内录。低版本安卓或没给录音权限时直接回退为无声投屏，不影响视频。
     */
    private synchronized void applyAudio() {
        if (!running || !audioWanted || audioCapture != null) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            audioWanted = false;
            streamManager.onAudioStopped();
            return;
        }
        long basePtsUs = streamManager.getBasePtsUs();
        if (basePtsUs <= 0) {
            // 视频首帧还没出来，等一下再对齐时间轴
            if (codecHandler != null) {
                codecHandler.postDelayed(this::applyAudio, AUDIO_BASE_RETRY_MS);
            }
            return;
        }
        final AudioMp4Muxer muxer = new AudioMp4Muxer(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS);
        muxer.setBasePtsUs(basePtsUs);
        ScreenAudioCapture capture = new ScreenAudioCapture(projection,
                new ScreenAudioCapture.Callback() {
                    @Override
                    public void onFormat(int sampleRate, int channels, byte[] audioSpecificConfig) {
                        if (audioCapture == null) {
                            return;
                        }
                        muxer.setCodecConfig(audioSpecificConfig);
                        if (muxer.isReady()) {
                            streamManager.onAudioStarted(muxer.getMimeType(),
                                    muxer.getInitSegment());
                        }
                    }

                    @Override
                    public void onFrame(byte[] aac, long ptsUs) {
                        if (!audioWanted || audioCapture == null || !muxer.isReady()) {
                            return;
                        }
                        byte[] fragment = muxer.createFragment(aac, ptsUs);
                        if (fragment != null) {
                            streamManager.onAudioFrame(fragment);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        audioWanted = false;
                        stopAudio();
                    }
                });
        audioMuxer = muxer;
        audioCapture = capture;
        capture.start();
    }

    private synchronized void stopAudio() {
        ScreenAudioCapture capture = audioCapture;
        audioCapture = null;
        audioMuxer = null;
        if (capture != null) {
            capture.stop();
        }
        streamManager.onAudioStopped();
    }

    private void startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.screen_cast), NotificationManager.IMPORTANCE_HIGH);
            channel.setShowBadge(true);
            manager.createNotificationChannel(channel);
            // 旧版静默通道已不再使用，避免设置里出现重复条目
            if (manager.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
                manager.deleteNotificationChannel(LEGACY_CHANNEL_ID);
            }
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.screen_cast))
                .setContentText(getString(R.string.screen_cast_notification))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        getString(R.string.stream_stop), stopPendingIntent());
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open != null) {
            builder.setContentIntent(PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private PendingIntent stopPendingIntent() {
        Intent stop = new Intent(this, ScreenCaptureService.class).setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(this, NOTIFICATION_ID, stop, flags);
        }
        return PendingIntent.getService(this, NOTIFICATION_ID, stop, flags);
    }

    private void startCapture(int resultCode, Intent data) throws IOException {
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) {
            throw new IOException("MediaProjection unavailable");
        }

        codecThread = new HandlerThread("screen-codec");
        codecThread.start();
        codecHandler = new Handler(codecThread.getLooper());
        projectionCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf();
            }
        };
        projection.registerCallback(projectionCallback, codecHandler);

        // 必须按整块物理屏（含状态栏/导航栏）的尺寸抓屏，才能和网页端归一化坐标、
        // 无障碍手势坐标系保持同一个基准；用 getDisplayMetrics() 的可用区会导致
        // 画面比例被拉伸、触控越靠边偏差越大。
        int[] screen = App.getRealScreenSize();
        int screenW = screen[0] > 0 ? screen[0] : getResources().getDisplayMetrics().widthPixels;
        int screenH = screen[1] > 0 ? screen[1] : getResources().getDisplayMetrics().heightPixels;
        int longSide = Math.max(screenW, screenH);
        // 按长边等比缩放。用整数倍除法的话，2166/1280 会得到 1，等于完全不缩放
        int target = Math.min(longSide, MAX_LONG_SIDE);
        width = Math.max(2, (int) ((long) screenW * target / longSide) & ~1);
        height = Math.max(2, (int) ((long) screenH * target / longSide) & ~1);

        encoder = H264Encoder.create(width, height, FPS);
        inputSurface = encoder.createInputSurface();
        encoder.start();

        virtualDisplay = projection.createVirtualDisplay("LANShareScreen",
                width, height, getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, codecHandler);

        running = true;
        final H264StreamDrainer worker = new H264StreamDrainer(encoder, width, height, FPS, 0, streamManager);
        drainer = worker;
        drainThread = new Thread(() -> {
            try {
                worker.run();
            } catch (Exception e) {
                if (running) {
                    streamManager.onCaptureError(e.getMessage());
                    stopSelf();
                }
            }
        }, "screen-drain");
        drainThread.start();
        T.s(R.string.screen_cast_started);
    }

    @Override
    public void onDestroy() {
        running = false;
        audioWanted = false;
        stopAudio();
        if (drainer != null) {
            drainer.stop();
            drainer = null;
        }
        if (drainThread != null) {
            drainThread.interrupt();
            try {
                drainThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            drainThread = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            encoder.release();
            encoder = null;
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (projection != null) {
            if (projectionCallback != null) {
                projection.unregisterCallback(projectionCallback);
                projectionCallback = null;
            }
            projection.stop();
            projection = null;
        }
        if (codecThread != null) {
            codecThread.quitSafely();
            codecThread = null;
            codecHandler = null;
        }
        streamManager.onCaptureStopped();
        super.onDestroy();
    }
}
