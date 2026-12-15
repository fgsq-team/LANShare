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
import com.fgsqw.lanshare.stream.GlScreenRelay;
import com.fgsqw.lanshare.stream.H264Encoder;
import com.fgsqw.lanshare.stream.H264StreamDrainer;
import com.fgsqw.lanshare.stream.ScreenAudioCapture;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.CastAuth;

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
    /** 会话结束：按保活设置决定是留着授权待命，还是直接停掉采集 */
    private static final String ACTION_RELEASE = "com.fgsqw.lanshare.action.SCREEN_RELEASE";
    private static final String ACTION_AUDIO = "com.fgsqw.lanshare.action.SCREEN_AUDIO";
    private static final String EXTRA_RESULT_CODE = "resultCode";
    private static final String EXTRA_RESULT_DATA = "resultData";
    private static final String EXTRA_AUDIO_ON = "audioOn";
    /** 软件内投屏：原始分辨率 + 高帧率，对端是硬件直解，不用迁就网页端 */
    private static final String EXTRA_HIGH_QUALITY = "highQuality";

    private static final String CHANNEL_ID = "screen_cast_alert";
    private static final String LEGACY_CHANNEL_ID = "screen_cast";
    private static final int NOTIFICATION_ID = 0x5C7F;

    private static final int MAX_LONG_SIDE = 1280;
    private static final int FPS = 30;
    /** 软件内投屏的目标帧率上限，实际会被屏幕刷新率和编码器能力再压一次 */
    private static final int FPS_HIGH = 60;
    /**
     * 软件内投屏（V5）的长边上限。网页端压到 1280 是给浏览器软解 + 公网带宽；
     * 这边局域网带宽不是瓶颈，瓶颈在电脑侧 openh264 的解码与像素转换，
     * 以及部分机型硬件编码器真实支持的尺寸（实测海思在 2560 宽上 configure 失败）。
     */
    private static final int MAX_CAST_LONG_SIDE = 2160;
    private static final int AUDIO_SAMPLE_RATE = 48000;
    private static final int AUDIO_CHANNELS = 2;
    private static final long AUDIO_BASE_RETRY_MS = 100;

    private final StreamManager streamManager = StreamManager.getScreen();

    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private MediaCodec encoder;
    private Surface inputSurface;
    /** 软件内投屏的 GL 限帧中继；网页路径不走它，保持原来的直连 */
    private GlScreenRelay relay;
    private VirtualDisplay virtualDisplay;
    private HandlerThread codecThread;
    private Handler codecHandler;
    private H264StreamDrainer drainer;
    private Thread drainThread;

    private AudioMp4Muxer audioMuxer;
    private ScreenAudioCapture audioCapture;
    private volatile boolean audioWanted;

    private volatile boolean running;
    /** 保活待命：会话已断，但 MediaProjection / VirtualDisplay 还留着等同一台设备重连 */
    private volatile boolean idle;
    /** 免授权复用要能从静态上下文判断+投递意图，服务是唯一的授权持有者 */
    private static volatile ScreenCaptureService instance;
    private final Runnable idleStopTask = this::stopSelf;
    private int width;
    private int height;
    private int fps = FPS;
    private boolean highQuality;

    /**
     * 屏幕自适应：sourceW/H 是本次采集对应的整块物理屏尺寸，displayW/H 是 VirtualDisplay
     * 实际尺寸（走 GL 中继时等于 source，直连时等于编码尺寸）。方向/分辨率变化时
     * DisplayManager 会回调，比较 source 就能判断要不要重配，不会被刷新率变化误触发。
     */
    private int sourceW;
    private int sourceH;
    private int displayW;
    private int displayH;
    private DisplayManager.DisplayListener displayListener;
    /** 旋转时系统会连发多次 onDisplayChanged，等画面稳定再重配一次 */
    private static final long DISPLAY_SETTLE_MS = 400;
    private final Runnable displayCheck = this::applyDisplayChange;

    public static void start(Context context, int resultCode, Intent data) {
        start(context, resultCode, data, false);
    }

    /**
     * @param highQuality true 表示软件内投屏（对端是应用内硬解），按原始分辨率和高帧率采集；
     *                    false 走网页端，维持 1280 长边的带宽友好档位
     */
    public static void start(Context context, int resultCode, Intent data, boolean highQuality) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_RESULT_CODE, resultCode);
        intent.putExtra(EXTRA_RESULT_DATA, data);
        intent.putExtra(EXTRA_HIGH_QUALITY, highQuality);
        // 软件内投屏（V5 直连）默认带声音：网页端是靠页面上的开关单独发 ACTION_AUDIO，
        // 应用内观看页没有这个开关，必须在采集启动时就把内录一起拉起来。
        intent.putExtra(EXTRA_AUDIO_ON, highQuality);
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
     * 会话结束（对端断开、用户关闭投屏页）时调用。
     * <p>保活时长设成 0 就等价于 {@link #stop}；否则只拆编码链路、留着 MediaProjection
     * 和 VirtualDisplay 待命，同一台设备很快重连时不必再点一次系统录屏弹窗。
     * 到期或用户点通知上的「停止」都会真正结束会话。</p>
     */
    public static void releaseSession(Context context) {
        ScreenCaptureService mine = instance;
        // 只有在确实握着一条授权、且用户开了保活时才有"待命"可言
        if (mine == null || mine.projection == null || CastAuth.keepAliveMinutes(context) <= 0) {
            stop(context);
            return;
        }
        send(context, ACTION_RELEASE);
    }

    /** 是否有一次「授权还在、采集已停」的会话可以白捡 */
    public static boolean isHeld() {
        ScreenCaptureService mine = instance;
        return mine != null && mine.idle && mine.projection != null;
    }

    /**
     * 复用保活中的会话继续推流，跳过系统录屏授权页。
     *
     * @return false 表示没有可复用的会话（已过期或被用户停掉），调用方需要照常申请授权
     */
    public static boolean resume(Context context, boolean highQuality) {
        if (!isHeld()) {
            return false;
        }
        Intent intent = new Intent(context, ScreenCaptureService.class).setAction(ACTION_START);
        // 保活复用没有新的 resultCode/resultData，服务侧见 idle 分支自行处理
        intent.putExtra(EXTRA_HIGH_QUALITY, highQuality);
        intent.putExtra(EXTRA_AUDIO_ON, highQuality);
        send(context, intent);
        return true;
    }

    private static void send(Context context, String action) {
        send(context, new Intent(context, ScreenCaptureService.class).setAction(action));
    }

    private static void send(Context context, Intent intent) {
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
        if (intent == null || intent.getAction() == null) {
            // 系统重建服务时不带意图，没有授权数据可用，按停止处理
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            idle = false;
            audioWanted = false;
            stopAudio();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RELEASE.equals(action)) {
            enterIdle();
            return START_NOT_STICKY;
        }
        if (ACTION_AUDIO.equals(action)) {
            audioWanted = intent.getBooleanExtra(EXTRA_AUDIO_ON, false);
            if (audioWanted) {
                applyAudio();
            } else {
                stopAudio();
            }
            return START_NOT_STICKY;
        }
        if (idle) {
            // 保活复用：授权和虚拟屏都还在，只重建编码链路，不再要求用户确认
            resumeIdle(intent.getBooleanExtra(EXTRA_HIGH_QUALITY, false),
                    intent.getBooleanExtra(EXTRA_AUDIO_ON, false));
            return START_NOT_STICKY;
        }
        if (running) {
            if (audioWanted) {
                applyAudio();
            }
            return START_NOT_STICKY;
        }
        try {
            highQuality = intent.getBooleanExtra(EXTRA_HIGH_QUALITY, false);
            audioWanted = intent.getBooleanExtra(EXTRA_AUDIO_ON, false);
            startCapture(intent.getIntExtra(EXTRA_RESULT_CODE, 0),
                    intent.getParcelableExtra(EXTRA_RESULT_DATA));
            if (audioWanted && codecHandler != null) {
                // applyAudio 要等视频首帧的 basePtsUs，内部会自己重试，丢到编码线程即可
                codecHandler.post(this::applyAudio);
            }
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
            android.util.Log.w("ScreenCaptureService", "audio unavailable: sdk="
                    + Build.VERSION.SDK_INT + " permission="
                    + checkSelfPermission(Manifest.permission.RECORD_AUDIO));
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
        muxer.anchor(basePtsUs);
        ScreenAudioCapture capture = new ScreenAudioCapture(projection,
                new ScreenAudioCapture.Callback() {
                    @Override
                    public void onFormat(int sampleRate, int channels, byte[] audioSpecificConfig) {
                        if (audioCapture == null) {
                            return;
                        }
                        muxer.setCodecConfig(audioSpecificConfig);
                        if (muxer.isReady()) {
                            android.util.Log.d("ScreenCaptureService", "audio config rate="
                                    + sampleRate + " ch=" + channels + " asc="
                                    + (audioSpecificConfig == null ? 0 : audioSpecificConfig.length));
                            streamManager.onAudioStarted(muxer.getMimeType(),
                                    muxer.getInitSegment());
                            // 软件内投屏走独立 <audio>，需要原始 AAC 和它的解码参数
                            streamManager.onRawAudioConfig(sampleRate, channels, audioSpecificConfig);
                        }
                    }

                    @Override
                    public void onFrame(byte[] aac, long ptsUs) {
                        if (!audioWanted || audioCapture == null || !muxer.isReady()) {
                            return;
                        }
                        if (!streamManager.isAudioActive()) {
                            // 视频轨重配（旋转、改分辨率）后时间轴从零重来，音频必须跟着重新对齐并再播一次
                            // init，否则网页端拿旧零点一直超速追，听感就是发紧、和画面对不上
                            long base = streamManager.getBasePtsUs();
                            if (base <= 0) {
                                return;
                            }
                            muxer.anchor(base);
                            streamManager.onAudioStarted(muxer.getMimeType(), muxer.getInitSegment());
                        }
                        streamManager.onRawAudioFrame(aac, ptsUs);
                        byte[] fragment = muxer.createFragment(aac, ptsUs);
                        if (fragment != null) {
                            streamManager.onAudioFrame(fragment);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        android.util.Log.w("ScreenCaptureService", "audio capture error: " + message);
                        audioWanted = false;
                        stopAudio();
                    }
                });
        audioMuxer = muxer;
        audioCapture = capture;
        capture.start();
        android.util.Log.d("ScreenCaptureService", "audio capture started");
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
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /**
     * 常驻通知内容。两种状态都能一键停止：正在推流时提示「正在被观看」，
     * 待命中如实写「保留授权等待重连」，用户不想留着就点掉，不存在无感的后台保活。
     */
    private Notification buildNotification() {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.screen_cast))
                .setContentText(getString(idle ? R.string.screen_cast_notification_idle
                        : R.string.screen_cast_notification))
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
        return builder.build();
    }

    private void refreshNotification() {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildNotification());
            }
        } catch (Exception ignored) {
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

    /**
     * 限住采集帧率。<b>这是应用内投屏流畅度的关键</b>：120Hz 屏的手机在投屏时，
     * MediaProjection 会按屏幕刷新率往编码器的输入 Surface 灌帧（实测 121 帧/秒），
     * 编码器并不会因为 KEY_FRAME_RATE=60 就自己丢掉一半——它会老老实实把 120 帧全编了。
     * 结果是码率被摊薄（画质掉）、发送队列被灌满（一路丢帧）、接收端要解 120fps
     * 却只能显示 60fps（队列堆积、一顿一顿）。所以必须在源头限帧。
     */
    private void limitCaptureRate(H264Encoder.Config config) {
        // 1) 给输入 Surface 声明固定帧率，让生产者（虚拟屏合成）按这个节奏出帧
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                inputSurface.setFrameRate(config.fps,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            } catch (Exception ignored) {
            }
        }
        // 2) 编码器侧再兜一层：这个 key 就是系统录屏限帧用的，高通/联发科实现都认，
        //    它按时间戳丢输入帧，参考链不会被破坏；不认的 ROM 会忽略，不影响正常编码
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt("max-fps-to-encoder", config.fps);
            encoder.setParameters(params);
        } catch (Exception ignored) {
        }
    }

    /**
     * 虚拟屏创建：API 34+ 提供了 {@code VirtualDisplayConfig#setRequestedRefreshRate}，
     * 只有用它才能把虚拟屏的刷新率从 120Hz 压到目标帧率。它和
     * {@code MediaProjection#createVirtualDisplay(VirtualDisplayConfig)} 在 compileSdk 33
     * 里都不可见（系统 API），所以整段用反射调用；任何一步失败都回退到普通创建，
     * 由编码器的 {@code max-fps-to-encoder} 兜底限帧。
     */
    /**
     * 只要 AUTO_MIRROR，**不能**加 ROTATES_WITH_CONTENT(1&lt;&lt;7)。虚拟屏是按
     * {@code getRealMetrics} 的<b>当前</b>（已随转屏交换过宽高）尺寸创建的，系统再对这个
     * 虚拟屏施加一次与主屏相同的旋转，等于转了两次：实测横屏平板（主屏 rotation=ROT_90、
     * 虚拟屏 2560x1600）出来的码流里，横屏 UI 被顺时针躺倒 90°，左右各一条黑边。
     *
     * <p>早年加这个 flag 是为了绕开「旋转后的平板只镜像到 2/3 画面」——那次的根因是虚拟屏
     * 尺寸停在转屏前的竖屏、和 layer stack 不匹配而被非等比裁切。现在转屏会走
     * {@link #restartCapture()} 做 resize + setSurface，尺寸始终跟主屏一致，裁切条件已不存在，
     * 而双重旋转是这里唯一会让画面躺倒的原因。</p>
     */
    private static final int VIRTUAL_DISPLAY_FLAGS =
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;

    private VirtualDisplay createVirtualDisplay(MediaProjection projection,
                                                int width, int height, int fps,
                                                Surface target) {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Class<?> configClass = Class.forName("android.hardware.display.VirtualDisplayConfig");
                Class<?> builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object builder = builderClass
                        .getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance("LANShareScreen", width, height, dpi);
                builderClass.getMethod("setFlags", int.class)
                        .invoke(builder, VIRTUAL_DISPLAY_FLAGS);
                builderClass.getMethod("setSurface", Surface.class).invoke(builder, target);
                try {
                    builderClass.getMethod("setRequestedRefreshRate", float.class)
                            .invoke(builder, (float) fps);
                } catch (Throwable ignored) {
                    // 低于 API 34 没有这个方法，靠编码器限帧
                }
                Object config = builderClass.getMethod("build").invoke(builder);
                java.lang.reflect.Method create = MediaProjection.class
                        .getMethod("createVirtualDisplay", configClass);
                Object value = create.invoke(projection, config);
                if (value instanceof VirtualDisplay) {
                    android.util.Log.d("ScreenCaptureService", "virtual display fps=" + fps
                            + " via VirtualDisplayConfig");
                    return (VirtualDisplay) value;
                }
            } catch (Throwable e) {
                android.util.Log.d("ScreenCaptureService", "VirtualDisplayConfig 不可用，回退: " + e);
            }
        }
        return projection.createVirtualDisplay("LANShareScreen",
                width, height, dpi,
                VIRTUAL_DISPLAY_FLAGS,
                target, null, codecHandler);
    }

    /** 屏幕刷新率：60Hz 屏给 60，120Hz 屏也只给到 60，避免编码器和网络被无谓拉满 */
    private float displayRefreshRate() {
        try {
            DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (manager != null) {
                android.view.Display display = manager.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (display != null && display.getRefreshRate() > 0) {
                    return display.getRefreshRate();
                }
            }
        } catch (Exception ignored) {
        }
        return FPS;
    }

    private void startCapture(int resultCode, Intent data) throws IOException {
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) {
            throw new IOException("MediaProjection unavailable");
        }
        instance = this;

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

        running = true;
        configureCapture();
        registerDisplayListener();
        T.s(R.string.screen_cast_started);
    }

    /**
     * 按<b>当前</b>屏幕尺寸和编码器能力配置整条采集链路。首启和屏幕方向/尺寸变化后
     * 走的是同一段代码，所以任何尺寸的设备（竖屏手机、平板、折叠屏、横屏模式）都按
     * 同一套规则适配，不写死任何分辨率。
     *
     * <p>稳态下这里不会被调用，帧路径仍是「虚拟屏 → GL 限帧 → 编码器 → 批量写」，
     * 没有额外的每帧缩放、重采样或缓冲，低延迟特性不受适配影响。</p>
     */
    private void configureCapture() throws IOException {
        CaptureSetup setup = buildCapture();
        virtualDisplay = createVirtualDisplay(projection, setup.displayW, setup.displayH,
                fps, setup.surface);
    }

    /** 一次采集链路的目标：VirtualDisplay 要写的 Surface 与它的实际尺寸 */
    private static final class CaptureSetup {
        final Surface surface;
        final int displayW;
        final int displayH;

        CaptureSetup(Surface surface, int displayW, int displayH) {
            this.surface = surface;
            this.displayW = displayW;
            this.displayH = displayH;
        }
    }

    /**
     * 建立「编码器 + GL 限帧中继 + 输出泵」，返回 VirtualDisplay 应该写入的 Surface。
     * 首启和方向/尺寸变化重配共用这一段；重配时 VirtualDisplay 本身不重建，
     * 只把它 resize + setSurface 指向这条新链路（见 {@link #restartCapture()}）。
     */
    private CaptureSetup buildCapture() throws IOException {
        // 必须按整块物理屏（含状态栏/导航栏）的尺寸抓屏，才能和网页端归一化坐标、
        // 无障碍手势坐标系保持同一个基准；用 getDisplayMetrics() 的可用区会导致
        // 画面比例被拉伸、触控越靠边偏差越大。
        int[] screen = App.getRealScreenSize();
        int screenW = screen[0] > 0 ? screen[0] : getResources().getDisplayMetrics().widthPixels;
        int screenH = screen[1] > 0 ? screen[1] : getResources().getDisplayMetrics().heightPixels;
        int longSide = Math.max(screenW, screenH);

        int wantW;
        int wantH;
        int wantFps;
        if (highQuality) {
            // 软件内投屏也要按长边封顶：对端常常是电脑（LANShare-RS 用 openh264 **软解**），
            // 帧越大那边解码越慢，转屏后尤其明显。能力表只压高度（海思高 ≤2160）不压宽度，
            // 所以横屏时整屏 2560x1600 会被原样收下——实测这台 OMX.hisi.video.encoder.avc
            // 在 2560x1600 上 configureCodec 直接回 -38（EINVAL），画面卡在转屏前那一帧。
            // 封顶到 2160 后横竖屏都是同一量级（1344x2160 / 2160x1344）。
            int target = Math.min(longSide, MAX_CAST_LONG_SIDE);
            wantW = Math.max(2, (int) ((long) screenW * target / longSide) & ~1);
            wantH = Math.max(2, (int) ((long) screenH * target / longSide) & ~1);
            // 帧率也按设备走：60Hz 屏给 60，120Hz 屏封顶 60，不给低刷屏强塞高帧率
            wantFps = Math.min(FPS_HIGH, Math.round(displayRefreshRate()));
        } else {
            // 网页端：按长边等比缩放。用整数倍除法的话，2166/1280 会得到 1，等于完全不缩放
            int target = Math.min(longSide, MAX_LONG_SIDE);
            wantW = Math.max(2, (int) ((long) screenW * target / longSide) & ~1);
            wantH = Math.max(2, (int) ((long) screenH * target / longSide) & ~1);
            wantFps = FPS;
        }

        // 尺寸/帧率先过一遍编码器能力表，避免某些 ROM 在 1080x2400@60 直接 configure 失败
        H264Encoder.Config config = H264Encoder.open(wantW, wantH, wantFps, highQuality);
        width = config.width;
        height = config.height;
        fps = config.fps;
        encoder = config.codec;
        android.util.Log.d("ScreenCaptureService", "capture want=" + wantW + "x" + wantH + "@"
                + wantFps + " actual=" + width + "x" + height + "@" + fps
                + " highQuality=" + highQuality);
        inputSurface = encoder.createInputSurface();
        encoder.start();
        limitCaptureRate(config);

        // 软件内投屏：虚拟屏按屏幕刷新率灌帧，编码器照单全收，必须在中途按 fps 卡一道。
        // 失败就回退直连，至少功能不受影响（只是画质/发热差一些）
        Surface displaySurface = inputSurface;
        int dw = width;
        int dh = height;
        if (highQuality) {
            // 关键：VirtualDisplay 必须按整块物理屏尺寸建。编码器能力表常把长边压到
            // 2160（如海思 OMX.hisi.video.encoder.avc），若 VirtualDisplay 也用压过的尺寸，
            // AUTO_MIRROR 在部分 ROM 上只镜像物理屏的一块，画面就只剩"一个小窗口"。
            // 中继的纹理吃物理屏全尺寸，GL viewport 用编码尺寸，缩放在这里一次完成。
            GlScreenRelay r = new GlScreenRelay(screenW, screenH, width, height, fps,
                    inputSurface);
            if (r.start() && r.getInputSurface() != null) {
                relay = r;
                displaySurface = r.getInputSurface();
                dw = screenW;
                dh = screenH;
            } else {
                android.util.Log.w("ScreenCaptureService", "GL 中继不可用，回退直连编码器");
            }
        }

        sourceW = screenW;
        sourceH = screenH;
        displayW = dw;
        displayH = dh;
        android.util.Log.d("ScreenCaptureService", "capture start source=" + sourceW + "x" + sourceH
                + " encode=" + width + "x" + height + " display=" + displayW + "x" + displayH
                + "@" + fps + " highQuality=" + highQuality + " bitrate=" + config.bitRate
                + " displayFps=" + displayRefreshRate());

        final H264StreamDrainer worker = new H264StreamDrainer(encoder, width, height, fps, 0,
                streamManager, config.bitRate);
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
        return new CaptureSetup(displaySurface, dw, dh);
    }

    /** 屏幕方向/分辨率/刷新率变化时系统回调这里，用 source 尺寸判定是否真的要重配 */
    private void registerDisplayListener() {
        DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        if (dm == null || codecHandler == null) {
            return;
        }
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                    scheduleDisplayCheck();
                }
            }
        };
        dm.registerDisplayListener(displayListener, codecHandler);
    }

    private void scheduleDisplayCheck() {
        Handler h = codecHandler;
        if (h == null) {
            return;
        }
        h.removeCallbacks(displayCheck);
        h.postDelayed(displayCheck, DISPLAY_SETTLE_MS);
    }

    /** 在 codecHandler 线程串行执行：与编码器输出泵互不抢锁，也不会并发重建两次 */
    private void applyDisplayChange() {
        if (!running) {
            return;
        }
        int[] screen = App.getRealScreenSize();
        int w = screen[0] > 0 ? screen[0] : getResources().getDisplayMetrics().widthPixels;
        int h = screen[1] > 0 ? screen[1] : getResources().getDisplayMetrics().heightPixels;
        if (w == sourceW && h == sourceH) {
            return;
        }
        android.util.Log.d("ScreenCaptureService", "display changed " + sourceW + "x" + sourceH
                + " -> " + w + "x" + h + ", reconfigure");
        restartCapture();
    }

    /**
     * 方向/尺寸变化后重配采集链路。<b>不能</b>把 VirtualDisplay 释放了再
     * {@code createVirtualDisplay}：Android 14+ 规定「一次捕获会话 = 一次
     * createVirtualDisplay 调用」，同一个 MediaProjection 实例二次创建会抛
     * SecurityException，释放虚拟屏也会结束会话、让系统再次要求用户同意投屏。
     * 官方处理配置变更的方式就是<b>复用虚拟屏</b>：resize + setSurface，
     * 只重建编码器/GL 中继/输出泵，MediaProjection 授权和 TCP 连接都不动。
     *
     * <p>新编码器首帧会重发 SPS/PPS，接收端 {@code ScreenCastReceiver} 检测到尺寸
     * 变化自动重建解码器。只在事件发生时做一次，稳态帧路径完全不变。</p>
     */
    private void restartCapture() {
        // 先把旧链路的句柄摘走：buildCapture 会覆写这几个字段，而旧的必须等虚拟屏
        // 指向新 surface 之后再拆。反过来（先拆后建）会让合成器在这段空窗里对着
        // 已 abandon 的 surface 反复取帧——实测横屏重配后刷屏
        // "ANativeWindow::dequeueBuffer failed for display [LANShareScreen] error -19"，
        // 画面卡在转屏前那一帧。
        H264StreamDrainer oldDrainer = drainer;
        Thread oldThread = drainThread;
        GlScreenRelay oldRelay = relay;
        MediaCodec oldEncoder = encoder;
        Surface oldInput = inputSurface;
        drainer = null;
        drainThread = null;
        relay = null;
        encoder = null;
        inputSurface = null;
        try {
            CaptureSetup setup = buildCapture();
            if (virtualDisplay == null) {
                throw new IOException("VirtualDisplay 已释放，无法复用");
            }
            virtualDisplay.resize(setup.displayW, setup.displayH,
                    getResources().getDisplayMetrics().densityDpi);
            virtualDisplay.setSurface(setup.surface);
            releaseChain(oldDrainer, oldThread, oldRelay, oldEncoder, oldInput);
            android.util.Log.d("ScreenCaptureService", "capture reconfigured source="
                    + sourceW + "x" + sourceH + " encode=" + width + "x" + height
                    + " display=" + displayW + "x" + displayH + " reuseVD=true");
        } catch (Throwable e) {
            android.util.Log.w("ScreenCaptureService", "capture reconfigure failed: " + e);
            // 新链路没建起来（或建了一半）：清掉它，把旧句柄放回去继续推流——
            // 用转屏前的尺寸继续跑，也比整个会话报错退出好。
            releaseChain(drainer, drainThread, relay, encoder, inputSurface);
            drainer = oldDrainer;
            drainThread = oldThread;
            relay = oldRelay;
            encoder = oldEncoder;
            inputSurface = oldInput;
            // 只有 Android 13 及以下还能靠重建虚拟屏兜底；14+ 重建等价于一次新会话，
            // 系统必然再要一次同意，不如明确结束，让用户主动重新发起。
            if (Build.VERSION.SDK_INT < 34) {
                try {
                    Surface target = relay != null ? relay.getInputSurface() : inputSurface;
                    if (virtualDisplay != null) {
                        virtualDisplay.release();
                    }
                    virtualDisplay = createVirtualDisplay(projection, displayW, displayH,
                            fps, target);
                    android.util.Log.d("ScreenCaptureService", "legacy recreate virtual display");
                    return;
                } catch (Throwable ignored) {
                }
            }
            streamManager.onCaptureError(String.valueOf(e.getMessage()));
            stopSelf();
        }
    }

    /**
     * 释放编码链路，但保留 MediaProjection / VirtualDisplay / codecThread / StreamManager
     * 状态：旋转重配要用同一个 VirtualDisplay 做 resize + setSurface。
     */
    private void teardownCapture() {
        releaseChain(drainer, drainThread, relay, encoder, inputSurface);
        drainer = null;
        drainThread = null;
        relay = null;
        encoder = null;
        inputSurface = null;
    }

    /**
     * 释放「输出泵 → GL 中继 → 编码器 → 输入面」这条采集链路。顺序不能变：中继的
     * EGLSurface 是编码器输入 Surface 的消费者，必须先于编码器释放。
     *
     * <p>参数显式传入而不是读字段，是因为 {@link #restartCapture()} 要在虚拟屏换绑
     * <b>之后</b>才拆旧链路，此时字段已经指向新链路。</p>
     */
    private static void releaseChain(H264StreamDrainer activeDrainer, Thread activeThread,
            GlScreenRelay activeRelay, MediaCodec activeEncoder, Surface activeInput) {
        if (activeDrainer != null) {
            activeDrainer.stop();
        }
        if (activeThread != null) {
            activeThread.interrupt();
            try {
                activeThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (activeRelay != null) {
            activeRelay.stop();
        }
        if (activeEncoder != null) {
            try {
                activeEncoder.stop();
            } catch (Exception ignored) {
            }
            activeEncoder.release();
        }
        if (activeInput != null) {
            activeInput.release();
        }
    }

    /**
     * 会话结束后进入待命：拆掉编码器 / GL 中继 / 输出泵，并断开虚拟屏的输出面，
     * 但<b>保留</b> MediaProjection 与 VirtualDisplay。Android 14 起「一次授权等于一次
     * {@code createVirtualDisplay}」，只要这两样不释放，同一台设备很快重连时只需
     * {@link #restartCapture()} 重建编码链路，用户不必再点一次系统录屏弹窗。
     *
     * <p>待命窗口由设置里的保活分钟数决定，超时或被用户点通知上的「停止」就彻底结束；
     * 待命期间不再产生任何帧，也不占编码器和网络。</p>
     */
    private synchronized void enterIdle() {
        if (idle) {
            return;
        }
        if (virtualDisplay == null || projection == null) {
            // 没有可保留的授权，这次结束就是彻底结束
            stopSelf();
            return;
        }
        int minutes = CastAuth.keepAliveMinutes(this);
        Handler handler = codecHandler;
        if (minutes <= 0 || handler == null) {
            stopSelf();
            return;
        }
        idle = true;
        running = false;
        audioWanted = false;
        handler.removeCallbacks(displayCheck);
        stopAudio();
        try {
            virtualDisplay.setSurface(null);
        } catch (Throwable ignored) {
        }
        teardownCapture();
        // 对网页端和主界面如实报「已停」：待命期间确实没有流在推
        streamManager.onCaptureStopped();
        handler.removeCallbacks(idleStopTask);
        handler.postDelayed(idleStopTask, minutes * 60_000L);
        android.util.Log.d("ScreenCaptureService", "capture idle, keep consent " + minutes + "min");
        refreshNotification();
    }

    /** 待命中被重新拉起：复用同一条虚拟屏重建编码链路，不需要新的系统授权 */
    private synchronized void resumeIdle(boolean wantHighQuality, boolean wantAudio) {
        Handler handler = codecHandler;
        if (handler != null) {
            handler.removeCallbacks(idleStopTask);
            handler.removeCallbacks(displayCheck);
        }
        idle = false;
        highQuality = wantHighQuality;
        audioWanted = wantAudio;
        running = true;
        // buildCapture 会按<b>当前</b>屏幕尺寸重算，待命期间转过的屏也会在这里跟上
        restartCapture();
        if (handler != null && audioWanted) {
            handler.post(this::applyAudio);
        }
        android.util.Log.d("ScreenCaptureService", "capture resumed from idle highQuality="
                + highQuality);
        refreshNotification();
    }

    @Override
    public void onDestroy() {
        running = false;
        idle = false;
        if (instance == this) {
            instance = null;
        }
        audioWanted = false;
        stopAudio();
        if (displayListener != null) {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dm != null) {
                dm.unregisterDisplayListener(displayListener);
            }
            displayListener = null;
        }
        if (codecHandler != null) {
            codecHandler.removeCallbacks(displayCheck);
            codecHandler.removeCallbacks(idleStopTask);
        }
        teardownCapture();
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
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
