package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.stream.ScreenCastPending;
import com.fgsqw.lanshare.stream.ScreenCastReceiver;
import com.fgsqw.lanshare.toast.T;

import androidx.core.app.NotificationCompat;

import java.net.Socket;

/**
 * 软件内投屏的观看界面（接收端）。
 *
 * <p>和浏览器看投屏传的是同一套东西——H.264 视频 + AAC 音频；
 * 区别只在播放器：这里直接 {@link ScreenCastReceiver} 硬件解码到 {@link TextureView}，
 * 不经过浏览器、不经过 MSE，所以没有 WebView 的渲染开销，延迟也更低。</p>
 *
 * <p>画面按视频宽高比居中铺满，触摸层与画面同尺寸，手势归一化后回传给发送端注入。</p>
 *
 * @author fgsq
 * @version 3.0
 */
public class ScreenCastViewerActivity extends Activity {

    private static final String EXTRA_NAME = "cast_device_name";
    private static final String EXTRA_AUDIO = "cast_audio";
    /** 后台拉起观看页用的全屏 Intent 通知 */
    private static final String INVITE_CHANNEL = "screen_cast_invite";
    private static final int INVITE_NOTIFICATION_ID = 0x5C80;

    private FrameLayout stage;
    private TextureView textureView;
    private TextView hintView;
    private TextView nameView;

    private ScreenCastReceiver receiver;
    /** 本次会话取走的 socket：onDestroy 只清理属于自己这一轮的连接 */
    private Socket sessionSocket;
    /** 包在 TextureView 的 SurfaceTexture 外面的 Surface，生命周期跟着纹理走 */
    private Surface videoSurface;

    private int videoWidth;
    private int videoHeight;
    private boolean closing;
    /** 对端是否具备反向控制能力，只在状态翻转时提示一次，避免刷 Toast */
    private Boolean controlAvailable;
    /** 观看页是否在前台：发起端据此拦截重复投屏请求 */
    private static volatile boolean active;

    public static boolean isActive() {
        return active;
    }

    /**
     * 由协议分发线程调用：V5 握手已完成，连接已放在 {@link ScreenCastPending}。
     *
     * @param service    LAN 服务，可能为空（服务刚被系统回收时）
     * @param deviceName 发送端设备名，用于标题展示
     * @param audio      是否带声音（发送端决定的，界面不再单独开关）
     */
    public static void open(LANService service, String deviceName, boolean audio) {
        Context context = service != null ? service : App.getInstance();
        if (context == null) {
            return;
        }
        Intent intent = new Intent(context, ScreenCastViewerActivity.class);
        intent.putExtra(EXTRA_NAME, deviceName);
        intent.putExtra(EXTRA_AUDIO, audio);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        // 前台时直接拉起，零额外步骤、延迟最低
        if (App.isForeground()) {
            try {
                context.startActivity(intent);
                return;
            } catch (Throwable e) {
                android.util.Log.w("ScreenCastViewer", "startActivity failed, fallback: " + e);
            }
        }
        // Android 10+ 的后台启动限制（"Background activity launch blocked!"）会直接吞掉
        // 服务里发出的 startActivity。官方给这种"必须立刻让用户看到"的场景留的口子是
        // 高优先级通知 + setFullScreenIntent：灭屏时系统自动拉起 Activity，亮屏时给出
        // 悬浮通知，点一下即可进入，不会再出现"连上了但没界面"。
        showInviteNotification(context, intent, deviceName);
        // 通知发出后有个短暂窗口，部分 ROM 会因此把本次启动视作"用户刚与通知交互"而放行；
        // 放行就直接进观看页（onCreate 会把通知收掉），不放行也还有通知可点，不会丢会话
        try {
            context.startActivity(intent);
            android.util.Log.d("ScreenCastViewer", "startActivity retried after invite posted");
        } catch (Throwable ignored) {
        }
    }

    private static void showInviteNotification(Context context, Intent intent, String deviceName) {
        try {
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(INVITE_CHANNEL,
                        context.getString(R.string.screen_cast), NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(context.getString(R.string.screen_cast_invite_channel));
                manager.createNotificationChannel(channel);
            }
            PendingIntent pi = PendingIntent.getActivity(context, INVITE_NOTIFICATION_ID, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, INVITE_CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(context.getString(R.string.screen_cast))
                    .setContentText(context.getString(R.string.screen_cast_invite_text, deviceName))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    // contentIntent 必须和 fullScreenIntent 一样指向观看页：ROM 把全屏 Intent
                    // 降级成普通通知时（Android 14+ 对非通话类应用默认如此），点击也会进观看页，
                    // 而不是落到 launcher 主界面或干脆没反应
                    .setContentIntent(pi)
                    .setFullScreenIntent(pi, true)
                    .setAutoCancel(true)
                    .setTimeoutAfter(300_000);
            manager.notify(INVITE_NOTIFICATION_ID, builder.build());
            android.util.Log.d("ScreenCastViewer", "invite notification posted (background launch)");
        } catch (Throwable e) {
            android.util.Log.w("ScreenCastViewer", "invite notification failed: " + e);
        }
    }

    /** 界面已经起来了，把邀请通知收掉 */
    private void cancelInviteNotification() {
        try {
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(INVITE_NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        active = true;
        cancelInviteNotification();
        // 看屏幕当然不能锁屏
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestMinimalPostProcessing();
        lockDisplayTo60Hz();
        setContentView(R.layout.activity_screen_cast);

        stage = findViewById(R.id.cast_stage);
        textureView = findViewById(R.id.cast_surface);
        hintView = findViewById(R.id.cast_hint);
        nameView = findViewById(R.id.cast_device_name);

        String name = getIntent().getStringExtra(EXTRA_NAME);
        nameView.setText(name == null || name.isEmpty()
                ? getString(R.string.screen_cast) : getString(R.string.screen_cast_receiving_from, name));
        findViewById(R.id.cast_close).setOnClickListener(v -> closeSession());

        Object[] session = ScreenCastPending.take();
        if (session == null) {
            // 进程被回收后重建，连接已经没了，不能停在一个永远黑屏的界面上
            T.s(R.string.screen_cast_finished);
            finish();
            return;
        }
        attachSession(session);
        // 先开始读：解码器还没 Surface，配置帧会先缓存，Surface 一到就建

        setupSurface();
        setupTouch();
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyAspect());
        hideSystemBars();
    }

    /**
     * 关掉厂商在 120Hz 屏上对"视频 layer"的画面后处理。
     *
     * <p>实测：同一段码流投到 60Hz 设备完全正常，投到 120Hz 设备就变成一秒一帧且颜色发深。
     * MIUI 的 MEMC 插帧 / 视频画质增强（色彩增强、HDR 提升、AI 超分）只在 120Hz 下生效，
     * 而且只对被识别成"视频播放"的 Surface 生效，桌面和游戏不受影响——正好对上这个现象。
     * 插帧芯片接管后会按自己的节奏取帧、并做一次色彩映射，于是帧率塌成 1fps、颜色变深。</p>
     *
     * <p>Android 11 起官方提供 {@code Window.setPreferMinimalPostProcessing(true)} 请求最小后处理
     * （低延迟模式），OEM 应据此关闭画面增强；再配合把窗口明确锁在默认 SDR 色彩模式，
     * 避免 120Hz 屏切到广色域/鲜艳模式造成偏色。</p>
     */
    private void requestMinimalPostProcessing() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                getWindow().setPreferMinimalPostProcessing(true);
            } catch (Throwable ignored) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // COLOR_MODE_DEFAULT = 0，明确不要 WIDE_COLOR_GAMUT / HDR
            getWindow().setColorMode(ActivityInfo.COLOR_MODE_DEFAULT);
        }
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            boolean supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && display.isMinimalPostProcessingSupported();
            android.util.Log.d("ScreenCastViewer", "display refresh=" + display.getRefreshRate()
                    + " minimalPostProcessing=" + supported
                    + " wideColorGamut=" + display.isWideColorGamut());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 把观看页所在窗口的显示模式硬锁到 60Hz。
     *
     * <p>{@code setFrameRate(60, FIXED_SOURCE)} 只表达"内容 60fps"，120Hz 是 60 的整数倍，
     * 所以 RefreshRateSelector 仍会选 120Hz；{@code setPreferMinimalPostProcessing} 在这块
     * 内置屏上又是 {@code mAllmSupported=false}（请求被记录但不执行）。两者都拦不住
     * 120Hz 下的画面后处理路径，于是解码器输出缓冲被扣住，每秒只吐一帧。</p>
     *
     * <p>{@code WindowManager.LayoutParams.preferredDisplayModeId} 是 AOSP 里窗口请求具体
     * 显示模式的字段（@hide），比帧率提示更硬：DisplayModeDirector 会据此选 mode。
     * 反射设置，失败也不影响原有路径；Activity 退出后系统自动恢复原刷新率。</p>
     */
    private void lockDisplayTo60Hz() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            int modeId = -1;
            float chosen = 0f;
            for (android.view.Display.Mode mode : display.getSupportedModes()) {
                float rate = mode.getRefreshRate();
                // 挑最接近 60Hz 的模式；同频率优先 modeId 小的（通常是默认模式）
                if (Math.abs(rate - 60f) < 1f
                        && (modeId < 0 || Math.abs(rate - 60f) < Math.abs(chosen - 60f))) {
                    modeId = mode.getModeId();
                    chosen = rate;
                }
            }
            if (modeId < 0) {
                android.util.Log.w("ScreenCastViewer", "no 60Hz display mode found");
                return;
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            java.lang.reflect.Field field =
                    WindowManager.LayoutParams.class.getField("preferredDisplayModeId");
            field.setInt(lp, modeId);
            getWindow().setAttributes(lp);
            android.util.Log.d("ScreenCastViewer", "lock display modeId=" + modeId
                    + " rate=" + chosen + " before=" + display.getRefreshRate());
        } catch (Throwable e) {
            android.util.Log.w("ScreenCastViewer", "lock display 60Hz failed: " + e);
        }
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        // window 真正 attach 后再确认一次，避免 onCreate 阶段设置被后续属性覆盖
        lockDisplayTo60Hz();
    }

    private void setupSurface() {
        // TextureView 必须硬件加速；视频是不透明内容，省掉一次混合
        textureView.setOpaque(true);
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                // SurfaceTexture 的 buffer 尺寸必须等于 TextureView 的显示尺寸（不是码流尺寸）。
                // GL 渲染器把整帧等比画进这块 buffer，TextureView 再 1:1 贴出来；
                // 若设成码流尺寸，整帧会按原始像素画到 view 外面，右边/下边被屏幕裁掉。
                st.setDefaultBufferSize(width, height);
                syncRenderSize();
                videoSurface = new Surface(st);
                // 告诉显示侧这是 60fps 固定帧率的内容：让 RefreshRateSelector 按内容帧率
                // 选模式，而不是一路选到 120Hz 后把 layer 交给插帧/画质增强芯片处理。
                // 60Hz 设备正常、120Hz 设备塌成 1fps，差别就在这条显示模式选择上。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        videoSurface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                    } catch (Throwable ignored) {
                    }
                }
                if (receiver != null) {
                    receiver.attachSurface(videoSurface);
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
                st.setDefaultBufferSize(width, height);
                syncRenderSize();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                // 界面切走时释放解码器，回来再按缓存的 SPS/PPS 重建
                if (receiver != null) {
                    receiver.detachSurface();
                }
                if (videoSurface != null) {
                    videoSurface.release();
                    videoSurface = null;
                }
                // true：SurfaceTexture 由 TextureView 自己释放
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
    }

    /**
     * 触摸回传：和网页端完全一样的归一化坐标（0~1），发送端再乘真实屏幕尺寸注入。
     * 单指手势足够覆盖点击/滑动，多指按下会被忽略，避免和拖动逻辑打架。
     */
    private void setupTouch() {
        View touch = findViewById(R.id.cast_touch);
        touch.setOnTouchListener((v, event) -> {
            ScreenCastReceiver r = receiver;
            if (r == null || v.getWidth() <= 0 || v.getHeight() <= 0) {
                return true;
            }
            int action = event.getActionMasked();
            int pointer = 0;
            String phase;
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    phase = "begin";
                    break;
                case MotionEvent.ACTION_MOVE:
                    phase = "move";
                    pointer = 0;
                    break;
                case MotionEvent.ACTION_UP:
                    phase = "end";
                    break;
                case MotionEvent.ACTION_CANCEL:
                    phase = "cancel";
                    break;
                default:
                    return true;
            }
            JSONObject json = new JSONObject();
            json.put("phase", phase);
            json.put("id", 0);
            json.put("x", clamp01(event.getX(pointer) / v.getWidth()));
            json.put("y", clamp01(event.getY(pointer) / v.getHeight()));
            json.put("t", SystemClock.elapsedRealtime());
            r.sendTouch(json);
            return true;
        });
    }

    private static float clamp01(float value) {
        if (value < 0f) {
            return 0f;
        }
        return value > 1f ? 1f : value;
    }

    /** 按视频宽高比把画面框居中放好，触摸层跟着同尺寸，坐标就不会偏 */
    private void applyAspect() {
        if (videoWidth <= 0 || videoHeight <= 0 || stage.getWidth() <= 0 || stage.getHeight() <= 0) {
            return;
        }
        int availW = ((View) stage.getParent()).getWidth();
        int availH = ((View) stage.getParent()).getHeight();
        if (availW <= 0 || availH <= 0) {
            return;
        }
        float ratio = (float) videoWidth / videoHeight;
        int w;
        int h;
        if (availW / (float) availH > ratio) {
            h = availH;
            w = Math.round(h * ratio);
        } else {
            w = availW;
            h = Math.round(w / ratio);
        }
        ViewGroup.LayoutParams lp = stage.getLayoutParams();
        if (lp.width == w && lp.height == h) {
            return;
        }
        android.util.Log.d("ScreenCastViewer", "aspect avail=" + availW + "x" + availH
                + " video=" + videoWidth + "x" + videoHeight
                + " stage=" + w + "x" + h + " texture=" + textureView.getWidth()
                + "x" + textureView.getHeight());
        lp.width = w;
        lp.height = h;
        stage.setLayoutParams(lp);
        // setLayoutParams 触发一次异步 layout，等 TextureView 拿到新尺寸后再同步 GL 目标尺寸
        stage.post(this::syncRenderSize);
    }

    /**
     * 把 TextureView 的真实显示尺寸同时写给 SurfaceTexture 的 buffer 尺寸和 GL viewport。
     * 这是整条链路里唯一的"缩放"发生处：解码帧 1080x2400 → view 1033x2296 一次等比缩放，
     * 之后没有任何额外缩放；比例一样时画面完整、只留等比黑边，绝不会裁内容。
     */
    private void syncRenderSize() {
        int w = textureView.getWidth();
        int h = textureView.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        SurfaceTexture st = textureView.getSurfaceTexture();
        if (st != null) {
            st.setDefaultBufferSize(w, h);
        }
        if (receiver != null) {
            receiver.setRenderSize(w, h);
        }
        android.util.Log.d("ScreenCastViewer", "render target=" + w + "x" + h
                + " video=" + videoWidth + "x" + videoHeight
                + " scale=" + String.format(java.util.Locale.US, "%.4f",
                        Math.min(w / (float) Math.max(1, videoWidth),
                                h / (float) Math.max(1, videoHeight))));
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // 另一台设备又点了投屏：旧会话先收掉，再重新接管
        setIntent(intent);
        String name = intent.getStringExtra(EXTRA_NAME);
        if (name != null && !name.isEmpty()) {
            nameView.setText(getString(R.string.screen_cast_receiving_from, name));
        }
        recreateForNewSession();
    }

    /** 新会话必须重建界面：Surface 和 receiver 都要换成新的连接 */
    private void recreateForNewSession() {
        if (receiver != null) {
            receiver.stop();
            receiver = null;
        }
        closing = false;
        videoWidth = 0;
        videoHeight = 0;
        hintView.setVisibility(View.VISIBLE);
        Object[] session = ScreenCastPending.take();
        if (session == null) {
            T.s(R.string.screen_cast_finished);
            finish();
            return;
        }
        attachSession(session);
        if (videoSurface != null && videoSurface.isValid()) {
            receiver.attachSurface(videoSurface);
        }
    }

    private void attachSession(Object[] session) {
        Socket socket = (Socket) session[0];
        CustomDataInputStream in = (CustomDataInputStream) session[1];
        CustomDataOutputStream out = (CustomDataOutputStream) session[2];
        sessionSocket = socket;
        // 回调必须校验"是不是当前这一轮的 receiver"：上一轮 receiver 的 readLoop 在
        // 自己 socket 关闭后仍会走 finally → onStopped()，若不加校验，它会把新一轮的
        // 观看页 finish 掉，并弹出上一轮的"对方已结束投屏"，看起来就是一发起就断开。
        final ScreenCastReceiver[] bound = new ScreenCastReceiver[1];
        ScreenCastReceiver r = new ScreenCastReceiver(socket, in, out, new ScreenCastReceiver.OnStateListener() {
            private boolean isCurrent() {
                return receiver == bound[0];
            }

            @Override
            public void onSize(int width, int height) {
                runOnUiThread(() -> {
                    if (!isCurrent()) {
                        return;
                    }
                    videoWidth = width;
                    videoHeight = height;
                    hintView.setVisibility(View.GONE);
                    applyAspect();
                    syncRenderSize();
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    if (isCurrent()) {
                        T.s(message);
                    }
                });
            }

            @Override
            public void onStopped() {
                runOnUiThread(() -> {
                    if (isCurrent()) {
                        onRemoteStopped();
                    }
                });
            }

            @Override
            public void onControlState(boolean enabled) {
                runOnUiThread(() -> {
                    if (!isCurrent()) {
                        return;
                    }
                    if (controlAvailable != null && controlAvailable.booleanValue() == enabled) {
                        return;
                    }
                    controlAvailable = enabled;
                    T.s(enabled ? R.string.screen_cast_control_ready
                            : R.string.screen_cast_control_need_accessibility);
                });
            }
        });
        bound[0] = r;
        receiver = r;
        r.start();
        android.util.Log.d("ScreenCastViewer", "attach session socket=" + socket);
    }

    private void closeSession() {
        if (closing) {
            return;
        }
        closing = true;
        if (receiver != null) {
            receiver.stop();
        }
        finish();
    }

    private void onRemoteStopped() {
        if (closing) {
            return;
        }
        closing = true;
        // 新会话已经到达时，别再弹上一轮的"投屏已结束"盖住新观看页
        if (!ScreenCastPending.recentSession(3000)) {
            T.s(R.string.screen_cast_finished);
        }
        finish();
    }

    @Override
    public void onBackPressed() {
        closeSession();
    }

    @Override
    protected void onDestroy() {
        active = false;
        if (receiver != null) {
            receiver.stop();
            receiver = null;
        }
        if (videoSurface != null) {
            videoSurface.release();
            videoSurface = null;
        }
        // 只关自己那一轮的残留连接；若新会话已经 put 了新 socket，绝不能顺手关掉
        ScreenCastPending.detach(sessionSocket);
        sessionSocket = null;
        super.onDestroy();
    }
}
