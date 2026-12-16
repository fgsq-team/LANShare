package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.service.CustomDataInputStream;
import com.fgsqw.lanshare.service.CustomDataOutputStream;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.stream.ScreenCastPending;
import com.fgsqw.lanshare.stream.ScreenCastReceiver;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.widget.TouchEchoView;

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

    // 不走 BaseActivity，语言得自己接：见 LanguageUtils
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LanguageUtils.wrap(newBase));
    }


    private static final String EXTRA_NAME = "cast_device_name";
    private static final String EXTRA_AUDIO = "cast_audio";
    private static final String EXTRA_DEV_MODE = "cast_dev_mode";
    /** 后台拉起观看页用的全屏 Intent 通知 */
    private static final String INVITE_CHANNEL = "screen_cast_invite";
    private static final int INVITE_NOTIFICATION_ID = 0x5C80;

    private FrameLayout stage;
    private TextureView textureView;
    private TextView hintView;
    private TextView nameView;
    /**
     * 触摸层兼手指回声：事件照旧回传，同时在本机立刻画出手指位置。
     * <p>画面要走完采集→编码→网络→解码才有反馈，回声让"摸到哪"零延迟可见，
     * 这是感知延迟最直接的缓解；不喜欢可以在悬浮菜单里关掉。</p>
     */
    private TouchEchoView echoView;
    /** 回声开关（记住上次选择） */
    private boolean echoOn = true;
    private TextView echoMenuItem;

    /* --- 输入映射（被控端是电脑时才分流）：触摸直点 / 鼠标指针触摸板 --- */
    /** 手指落点=屏幕落点：按下就是点在那儿，拖动=按住左键拖。对面是手机时的唯一模式 */
    private static final int MODE_TOUCH = 0;
    /** 整屏当触摸板：单指挪光标、单击左键、双击右键、双指上下滑=滚轮 */
    private static final int MODE_CURSOR = 1;
    /** 双指滑动后跟着挪光标会两头打架，所以光标只认先落下那根手指 */
    private static final int NO_POINTER = -1;
    /** 两次抬起隔多久算一次双击 */
    private static final long DOUBLE_TAP_MS = 280;
    /** 触摸板增益：1:1 的话从屏角划到屏角要把手指挪满整块手机屏，手指行程比屏幕短得多 */
    private static final float PAD_GAIN = 1.8f;
    /** 滚轮攒位移下发间隔：每个 MotionEvent 都发一次会把 60Hz 采样原样灌进链路 */
    private static final long SCROLL_SEND_MS = 60;
    /** 当前映射模式，新会话一律从触摸开始 */
    private int inputMode = MODE_TOUCH;
    /** 发起投屏时按设备代号的判定，状态帧报了输入模型之后由它覆盖 */
    private boolean peerIsDesktop;
    /** 发送端自报的输入模型（{@code cursor}/{@code touch}/{@code none}），null=还没报 */
    private String peerInput;
    private TextView touchModeItem;
    private TextView cursorModeItem;
    /** 底部三大金刚键那一排：对面是电脑时全是无效按钮，收起来 */
    private View navRow;
    /** 紧跟那排按钮的分隔线，跟着一起收，否则收起后是两道挨在一起的线 */
    private View navDivider;

    /* --- 触摸板会话状态 --- */
    /** 虚拟光标在被控端屏幕上的归一化位置；被控端画面里那个真光标就是它的回执 */
    private float padX = 0.5f;
    private float padY = 0.5f;
    /** 正在驱动光标的手指 pointerId */
    private int padPointer = NO_POINTER;
    /** 起笔位置：位移不超过 touchSlop 才算一次点击 */
    private float padDownX;
    private float padDownY;
    /** 上一次的采样位置，光标按它的增量走 */
    private float padLastX;
    private float padLastY;
    /** 上一次判定为点击的那笔抬起位置，双击要求两笔挨得够近 */
    private float padUpX;
    private float padUpY;
    private boolean padDragged;
    /** 压着等双击窗口的待发单击：窗口内再来一笔就近抬起就撤掉它改发右键 */
    private Runnable padPendingClick;
    /** 双指滚动的上一批中点与已攒下没发的位移（归一化，正号=向上/向右） */
    private float scrollLastX;
    private float scrollLastY;
    private float scrollDx;
    private float scrollDy;
    private long scrollSentAt;
    /** 一次下发封住的滚动上限：快速甩一下不该把整页内容直接掀过去 */
    private static final float SCROLL_MAX = 0.5f;

    /* --- 悬浮可拖动圆钮 + 可扩展弹出菜单 --- */
    /** 悬浮圆钮本身，拖动它改变位置 */
    private View floatToggle;
    /** 弹出菜单：用 PopupWindow 才能浮在画面之上且不占布局、不影响触摸回传 */
    private PopupWindow menuPopup;
    /** 菜单里动态装菜单项的容器，addMenuItem 往这里加 */
    private LinearLayout menuItems;
    /** 圆钮上次停留的位置（按屏幕比例存），下次进入恢复到同一处 */
    private SharedPreferences floatPrefs;
    private static final String PREF_NAME = "cast_float";
    private static final String PREF_X = "x_ratio";
    private static final String PREF_Y = "y_ratio";
    /** 手指回声开关 */
    private static final String PREF_ECHO = "echo_on";
    /** 拖动判定：移动超过这个距离算拖动，否则算点击（展开菜单） */
    private int touchSlop;
    private float downX;
    private float downY;
    private int downMarginX;
    private int downMarginY;
    private boolean dragging;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ScreenCastReceiver receiver;
    /** 触摸回传的 JSON 复用：每秒 60~120 帧，不复用会在 UI 线程堆出一堆短命对象 */
    private final JSONObject touchJson = new JSONObject();
    private final JSONArray touchPts = new JSONArray();
    /** 触摸采集质量统计（每秒一行日志）：用来区分"采集丢点"和"注入节奏不对" */
    private long diagAt;
    private long diagLastPtTime;
    private int diagEvents;
    private int diagPts;
    private int diagHistPts;
    private long diagGapSum;
    private long diagGapMax;
    private int diagGapCount;
    /** 触摸包自增序号：被控端据此判断有没有整包丢失（TCP 不乱序，缺口就是真丢） */
    private int touchSeq;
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
     * @param devMode    发送端设备代号（{@code Device.WINDOWS} 等），决定给不给鼠标指针模式；
     *                   发送端后面报了输入模型时以报的为准
     */
    public static void open(LANService service, String deviceName, boolean audio, int devMode) {
        Context context = service != null ? service : App.getInstance();
        if (context == null) {
            return;
        }
        Intent intent = new Intent(context, ScreenCastViewerActivity.class);
        intent.putExtra(EXTRA_NAME, deviceName);
        intent.putExtra(EXTRA_AUDIO, audio);
        intent.putExtra(EXTRA_DEV_MODE, devMode);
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
        floatToggle = findViewById(R.id.cast_float_toggle);
        echoView = findViewById(R.id.cast_touch);

        // 菜单视图独立 inflate，设备名在菜单里；菜单项由 addMenuItem 动态添加
        View menuView = LayoutInflater.from(this).inflate(R.layout.cast_float_menu, null);
        nameView = menuView.findViewById(R.id.cast_device_name);
        menuItems = menuView.findViewById(R.id.cast_menu_items);
        menuPopup = new PopupWindow(menuView, ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, false);
        menuPopup.setOutsideTouchable(false);
        menuPopup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        menuPopup.setFocusable(false);

        String name = getIntent().getStringExtra(EXTRA_NAME);
        nameView.setText(name == null || name.isEmpty()
                ? getString(R.string.screen_cast) : getString(R.string.screen_cast_receiving_from, name));

        floatPrefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        // 三大金刚键：一次点击一个全局动作，走独立帧，不掺进触摸链里
        navRow = menuView.findViewById(R.id.cast_nav_row);
        navDivider = menuView.findViewById(R.id.cast_nav_divider);
        menuView.findViewById(R.id.cast_nav_recents).setOnClickListener(v -> sendKey("recents"));
        menuView.findViewById(R.id.cast_nav_home).setOnClickListener(v -> sendKey("home"));
        menuView.findViewById(R.id.cast_nav_back).setOnClickListener(v -> sendKey("back"));
        // 输入映射分流（仅对面是电脑时给选）：默认触摸直点，可切鼠标指针触摸板
        touchModeItem = addMenuItem(touchModeLabel(), v -> setInputMode(MODE_TOUCH));
        cursorModeItem = addMenuItem(cursorModeLabel(), v -> setInputMode(MODE_CURSOR));
        peerIsDesktop = isDesktop(getIntent().getIntExtra(EXTRA_DEV_MODE, Device.UNKNOW));
        applyInputUi();
        // 手指回声：本机立刻画出自己的手指位置，画面还没跟上也知道摸到了哪。
        // 有人嫌它挡画面，所以做成开关并记住选择。
        echoOn = floatPrefs.getBoolean(PREF_ECHO, true);
        echoView.setEchoEnabled(echoOn);
        echoMenuItem = addMenuItem(echoLabel(), v -> {
            echoOn = !echoOn;
            echoView.setEchoEnabled(echoOn);
            echoMenuItem.setText(echoLabel());
            floatPrefs.edit().putBoolean(PREF_ECHO, echoOn).apply();
        });
        addMenuItem(getString(R.string.screen_cast_close), v -> {
            dismissMenu();
            closeSession();
        });

        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        restoreFloatPosition();
        setupFloatDrag();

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
     * <p>对面是安卓时只有一条路：手指就是手指，多指（最多三指）各自带 pointerId 组成手势链。
     * 对面是电脑时按悬浮菜单选的映射分流——{@link #MODE_TOUCH} 仍旧直点，
     * {@link #MODE_CURSOR} 则把整块画面当触摸板（详见 {@link #forwardTrackpad}）。</p>
     */
    private void setupTouch() {
        echoView.setOnTouchListener((v, event) -> {
            // 先画自己的手指：回声在本帧就出，不等网络。这一层关掉远程触控也照摸不误，
            // 所以放在 receiver 判空之前
            echoView.track(event);
            ScreenCastReceiver r = receiver;
            if (r == null || v.getWidth() <= 0 || v.getHeight() <= 0) {
                return true;
            }
            int action = event.getActionMasked();
            // 触摸画面说明要操作远端，先把悬浮菜单收起来，免得挡住手势
            if (action == MotionEvent.ACTION_DOWN && menuPopup != null && menuPopup.isShowing()) {
                dismissMenu();
            }
            if (desktopTarget()) {
                if (inputMode == MODE_CURSOR) {
                    forwardTrackpad(r, event, v.getWidth(), v.getHeight());
                } else {
                    forwardScreenTouch(r, event, v.getWidth(), v.getHeight());
                }
            } else {
                forwardGestureTouch(r, event, v.getWidth(), v.getHeight());
            }
            return true;
        });
    }

    /** 对面是安卓：原有的多指手势链，一根手指一条，逐指上报 */
    private void forwardGestureTouch(ScreenCastReceiver r, MotionEvent event, int w, int h) {
        long downTime = event.getDownTime();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                // 这里刻意不调 requestUnbufferedDispatch：实测它禁止事件合并后，
                // 每批只剩 2 个采样点、间隔反而从 33ms 涨到 43ms。观看页 UI 线程
                // 每帧都要跑视频渲染，能派发几次是固定的，那就不如让系统把这一帧里的
                // 采样合并成一批带 history 一起送来——同样一次派发，能多带 2~3 个点。
                sendTouchPoint(r, "begin", event.getActionIndex(), event, w, h, downTime);
                break;
            case MotionEvent.ACTION_MOVE:
                diagTouchMove(event);
                // 一帧里可能同时有多根手指在动，逐指上报，谁也别替谁
                for (int i = 0, n = event.getPointerCount(); i < n; i++) {
                    sendTouchPoint(r, "move", i, event, w, h, downTime);
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                sendTouchPoint(r, "end", event.getActionIndex(), event, w, h, downTime);
                break;
            case MotionEvent.ACTION_CANCEL:
                // 系统把手势收走了：每根还按着的手指都要报一次抬起，
                // 否则被控端会一直停在按下状态
                for (int i = 0, n = event.getPointerCount(); i < n; i++) {
                    sendTouchPoint(r, "end", i, event, w, h, downTime);
                }
                break;
            default:
                break;
        }
    }

    /**
     * 对面是电脑 + 触摸映射：手指怎么动，被控端就怎么被摸。
     * <p>帧里带 {@code via:"touch"}，被控端走 Windows 的触摸注入（{@code InjectTouchInput}），
     * 每一根手指是一个真 contact，系统光标全程不参与——所以画面上不会出现鼠标箭头，
     * 双指缩放、双指滚动由被控端自己解释。不支持触摸注入的被控端会自己退回鼠标事件。</p>
     */
    private void forwardScreenTouch(ScreenCastReceiver r, MotionEvent event, int w, int h) {
        long downTime = event.getDownTime();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                sendTouchPoint(r, "begin", event.getActionIndex(), event, w, h, downTime, "touch");
                break;
            case MotionEvent.ACTION_MOVE: {
                diagTouchMove(event);
                // 被控端要的是"桌面上此刻全部接触点"，逐指各发一条，谁也别替谁
                for (int i = 0, n = event.getPointerCount(); i < n; i++) {
                    sendTouchPoint(r, "move", i, event, w, h, downTime, "touch");
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                sendTouchPoint(r, "end", event.getActionIndex(), event, w, h, downTime, "touch");
                break;
            case MotionEvent.ACTION_CANCEL:
                // 系统把手势收走了：每根还按着的手指都要报一次抬起，
                // 否则被控端会一直停在那根手指按着的状态
                for (int i = 0, n = event.getPointerCount(); i < n; i++) {
                    sendTouchPoint(r, "end", i, event, w, h, downTime, "touch");
                }
                break;
            default:
                break;
        }
    }

    /**
     * 对面是电脑 + 鼠标指针：整块画面当触摸板。
     * <ul>
     *   <li>单指挪动 = 光标按位移走（相对移动，不去"跳到手指对应的那个绝对位置"——
     *       手机画面比被控端屏幕小得多，绝对映射会让手指行程不够用）</li>
     *   <li>单击 = 左键，双击 = 右键，两笔挨得够近且都在双击窗口内</li>
     *   <li>双指上下/左右滑 = 滚轮，攒成段下发，见 {@link #accumulateScroll}</li>
     * </ul>
     * 光标位置只在本机维护，发出去的一直是"被控端屏幕上的归一化坐标"，所以被控端不需要
     * 知道这里有个触摸板；画面里那个真光标就是它的回执。
     */
    private void forwardTrackpad(ScreenCastReceiver r, MotionEvent event, int w, int h) {
        long downTime = event.getDownTime();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                padPointer = event.getPointerId(0);
                padDownX = padLastX = event.getX(0);
                padDownY = padLastY = event.getY(0);
                padDragged = false;
                scrollLastX = padDownX;
                scrollLastY = padDownY;
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() >= 2) {
                    // 第二根手指落下来 = 这一笔是滚动，既不是点击也不是挪光标
                    flushScroll(r);
                    cancelPendingClick();
                    padPointer = NO_POINTER;
                    scrollLastX = (event.getX(0) + event.getX(1)) / 2f;
                    scrollLastY = (event.getY(0) + event.getY(1)) / 2f;
                }
                break;
            case MotionEvent.ACTION_MOVE: {
                diagTouchMove(event);
                if (event.getPointerCount() >= 2) {
                    accumulateScroll(event, w, h);
                } else {
                    int index = event.findPointerIndex(padPointer);
                    if (index >= 0) {
                        movePadCursor(r, event, index, w, h, downTime);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (event.getPointerCount() > 2) {
                    break;   // 三指以上还按着，滚动继续
                }
                // 双指里抬起一根：这一笔滚动收尾，剩下那根只当抬走，不再顺带变成点击
                flushScroll(r);
                int rest = event.getActionIndex() == 0 ? 1 : 0;
                if (rest < event.getPointerCount()) {
                    padPointer = event.getPointerId(rest);
                    // 接着用剩下那根挪光标前，得把增量锚点搬到它当前指位，否则一等比就跳一屏
                    padLastX = event.getX(rest);
                    padLastY = event.getY(rest);
                } else {
                    padPointer = NO_POINTER;
                }
                padDragged = true;
                break;
            }
            case MotionEvent.ACTION_UP: {
                flushScroll(r);
                int index = event.findPointerIndex(padPointer);
                padPointer = NO_POINTER;
                if (index >= 0 && !padDragged) {
                    scheduleClick(r, event, index);
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                flushScroll(r);
                cancelPendingClick();
                padPointer = NO_POINTER;
                break;
            default:
                break;
        }
    }

    /** 单指位移 → 光标位置：按增益折算成被控端屏幕的归一化增量，夹在屏内 */
    private void movePadCursor(ScreenCastReceiver r, MotionEvent event, int index,
                               int w, int h, long downTime) {
        float x = event.getX(index);
        float y = event.getY(index);
        float dx = (x - padLastX) * PAD_GAIN / w;
        float dy = (y - padLastY) * PAD_GAIN / h;
        padLastX = x;
        padLastY = y;
        if (Math.abs(x - padDownX) > touchSlop || Math.abs(y - padDownY) > touchSlop) {
            padDragged = true;
        }
        padX = clamp01(padX + dx);
        padY = clamp01(padY + dy);
        if (dx == 0f && dy == 0f) {
            return;   // 手指没动就别刷链路
        }
        sendPadPoint(r, "move", event.getPointerId(index), padX, padY,
                Math.max(0, event.getEventTime() - downTime), 0);
    }

    /**
     * 攒双指位移：手指往上挪 → 内容往下滚 → 滚轮是负的，与被控端"正号=向上"的约定一致。
     * 每个 MotionEvent 都发等于把 60Hz 采样原样灌进链路，所以按 {@link #SCROLL_SEND_MS} 合段。
     */
    private void accumulateScroll(MotionEvent event, int w, int h) {
        float cx = (event.getX(0) + event.getX(1)) / 2f;
        float cy = (event.getY(0) + event.getY(1)) / 2f;
        scrollDx += (cx - scrollLastX) / w;
        scrollDy += (cy - scrollLastY) / h;
        scrollLastX = cx;
        scrollLastY = cy;
        if (SystemClock.elapsedRealtime() - scrollSentAt >= SCROLL_SEND_MS) {
            flushScroll(receiver);
        }
    }

    /** 把攒下的位移作为一段滚轮发出去，超出上限的部分直接丢掉（宁可不滚完，也不要掀页） */
    private void flushScroll(ScreenCastReceiver r) {
        if (r == null || (scrollDx == 0f && scrollDy == 0f)) {
            return;
        }
        r.sendScroll(padX, padY, clampScroll(scrollDx), clampScroll(scrollDy));
        scrollDx = 0f;
        scrollDy = 0f;
        scrollSentAt = SystemClock.elapsedRealtime();
    }

    private static float clampScroll(float value) {
        return Math.max(-SCROLL_MAX, Math.min(SCROLL_MAX, value));
    }

    /**
     * 一笔没挪动的抬起：可能是单击，也可能是双击的后半。
     * <p>单击压着 {@value #DOUBLE_TAP_MS}ms 再发——早发一步，"双击右键"就变成"先左键再右键"，
     * 那一下左键可能已经点开了什么。第二笔是否算双击，就看这一笔的单击还没发出去
     * （定时器一响窗口就关了）且两笔挨得够近；真错过窗口，退化成两次左键，等于系统自己的
     * 双击，不会点错地方。</p>
     */
    private void scheduleClick(ScreenCastReceiver r, MotionEvent event, int index) {
        float x = event.getX(index);
        float y = event.getY(index);
        boolean near = Math.abs(x - padUpX) < dp(36) && Math.abs(y - padUpY) < dp(36);
        if (padPendingClick != null && near) {
            cancelPendingClick();
            sendPadClick(r, 2);      // 右键
            padUpX = x;
            padUpY = y;
            return;
        }
        padUpX = x;
        padUpY = y;
        // 上一笔的单击还压着又不构成双击：当场结算它，别让两笔的待发回调互相覆盖
        if (padPendingClick != null) {
            Runnable prev = padPendingClick;
            mainHandler.removeCallbacks(prev);
            padPendingClick = null;
            prev.run();
        }
        final ScreenCastReceiver bound = r;
        padPendingClick = () -> {
            padPendingClick = null;
            sendPadClick(bound, 0);  // 左键
        };
        mainHandler.postDelayed(padPendingClick, DOUBLE_TAP_MS);
    }

    private void cancelPendingClick() {
        if (padPendingClick != null) {
            mainHandler.removeCallbacks(padPendingClick);
            padPendingClick = null;
        }
    }

    /** 一次点击 = 按下 + 抬起，同一位置、同一个键位号（0 左 2 右，与被控端 win.rs 的表一致） */
    private void sendPadClick(ScreenCastReceiver r, int button) {
        if (r == null) {
            return;
        }
        sendPadPoint(r, "begin", 0, padX, padY, 0, button);
        sendPadPoint(r, "end", 0, padX, padY, 0, button);
    }

    /**
     * 上报一个坐标由触摸板算出来的采样：字段与 {@link #sendTouchPoint} 同一套，
     * 只是位置来自虚拟光标而不是手指，另外多带一个 {@code btn} 键位号（安卓那边不读它）。
     */
    private void sendPadPoint(ScreenCastReceiver r, String phase, int pointerId,
                              float nx, float ny, long dt, int button) {
        JSONObject json = touchJson;
        json.clear();
        json.put("phase", phase);
        json.put("id", pointerId);
        json.put("x", nx);
        json.put("y", ny);
        json.put("dt", dt);
        json.put("t", SystemClock.elapsedRealtime());
        json.put("seq", ++touchSeq);
        json.put("btn", button);
        r.sendTouch(json);
    }

    /** 对面是不是电脑：状态帧报了输入模型就以它为准，没报就按发起投屏时的设备代号 */
    private boolean desktopTarget() {
        if (peerInput != null) {
            return "cursor".equals(peerInput);
        }
        return peerIsDesktop;
    }

    private static boolean isDesktop(int devMode) {
        return devMode == Device.WINDOWS || devMode == Device.LINUX || devMode == Device.MAC_OS;
    }

    /** 切换映射模式（悬浮菜单里那一档），换档时把触摸板状态清干净 */
    private void setInputMode(int mode) {
        if (inputMode == mode) {
            return;
        }
        inputMode = mode;
        resetPad();
        applyInputUi();
        T.s(mode == MODE_CURSOR ? R.string.screen_cast_mode_cursor_tip
                : R.string.screen_cast_mode_touch_tip);
    }

    /**
     * 按对面是什么设备重排悬浮菜单：电脑才给"触摸 / 鼠标指针"这两档，
     * 手机则相反——那边没有光标可指，鼠标模式无从谈起，只留三大金刚键。
     */
    private void applyInputUi() {
        boolean desktop = desktopTarget();
        if (!desktop) {
            inputMode = MODE_TOUCH;
            resetPad();
        }
        int modeVis = desktop ? View.VISIBLE : View.GONE;
        touchModeItem.setVisibility(modeVis);
        cursorModeItem.setVisibility(modeVis);
        touchModeItem.setText(touchModeLabel());
        cursorModeItem.setText(cursorModeLabel());
        if (navRow != null) {
            int navVis = desktop ? View.GONE : View.VISIBLE;
            navRow.setVisibility(navVis);
            if (navDivider != null) {
                navDivider.setVisibility(navVis);
            }
        }
    }

    /** 触摸档菜单文案 */
    private String touchModeLabel() {
        return (inputMode == MODE_TOUCH ? "✓ " : "○ ") + getString(R.string.screen_cast_mode_touch);
    }

    /** 鼠标指针档菜单文案 */
    private String cursorModeLabel() {
        return (inputMode == MODE_CURSOR ? "✓ " : "○ ") + getString(R.string.screen_cast_mode_cursor);
    }

    /** 把虚拟光标和未发完的手势一律复位（换模式、换会话、对面换了设备类型） */
    private void resetPad() {
        cancelPendingClick();
        padPointer = NO_POINTER;
        padDragged = false;
        scrollDx = 0f;
        scrollDy = 0f;
        padX = 0.5f;
        padY = 0.5f;
    }


    /**
     * 触摸采集质量统计：每秒一行。
     * <p>判断"远控发涩"到底是哪一环，看这两个数就够了：</p>
     * <ul>
     *   <li>{@code pts/s}：应用层每秒真实拿到的采样点数（含系统合并进来的 history 点）。
     *       手指 120Hz 采样时，这里应该接近 100 以上；只有 25~30 说明数据在派发这一层
     *       就被合并/丢掉了，那问题在观看端 UI 线程，不在传输。</li>
     *   <li>{@code ev/s}：派发次数。pts/s ÷ ev/s 就是一包带了几个点。</li>
     * </ul>
     * 两者都不低却还是发涩，才轮到怀疑注入端的节奏。
     */
    private void diagTouchMove(MotionEvent event) {
        if (event.getPointerCount() <= 0) {
            return;
        }
        int hist = event.getHistorySize();
        for (int k = 0; k < hist; k++) {
            long ht = event.getHistoricalEventTime(k);
            if (diagLastPtTime > 0) {
                long gap = ht - diagLastPtTime;
                diagGapSum += gap;
                diagGapCount++;
                if (gap > diagGapMax) {
                    diagGapMax = gap;
                }
            }
            diagLastPtTime = ht;
            diagHistPts++;
        }
        long ct = event.getEventTime();
        if (diagLastPtTime > 0) {
            long gap = ct - diagLastPtTime;
            diagGapSum += gap;
            diagGapCount++;
            if (gap > diagGapMax) {
                diagGapMax = gap;
            }
        }
        diagLastPtTime = ct;
        diagPts++;
        diagEvents++;

        long now = SystemClock.uptimeMillis();
        if (diagAt == 0) {
            diagAt = now;
            return;
        }
        if (now - diagAt < 1000) {
            return;
        }
        long span = now - diagAt;
        int ptsPerSec = (int) (diagPts * 1000 / span);
        int evPerSec = (int) (diagEvents * 1000 / span);
        int histPct = diagPts > 0 ? diagHistPts * 100 / diagPts : 0;
        long gapAvg = diagGapCount > 0 ? diagGapSum / diagGapCount : 0;
        android.util.Log.d("CastTouch", "pts/s=" + ptsPerSec + " ev/s=" + evPerSec
                + " hist=" + histPct + "% gapAvg=" + gapAvg + "ms gapMax=" + diagGapMax + "ms");
        diagAt = now;
        diagEvents = 0;
        diagPts = 0;
        diagHistPts = 0;
        diagGapSum = 0;
        diagGapMax = 0;
        diagGapCount = 0;
    }

    /**
     * 上报一根手指的一次采样。
     *
     * @param index 该手指在 MotionEvent 里的下标（不是 pointerId，跨事件不保证稳定）
     */
    private void sendTouchPoint(ScreenCastReceiver r, String phase, int index, MotionEvent event,
                                int w, int h, long downTime) {
        sendTouchPoint(r, phase, index, event, w, h, downTime, null);
    }

    /**
     * @param via 被控端该按哪种输入设备解释这一笔；{@code "touch"} = 注入真触摸点，
     *            {@code null} = 沿用被控端自己的默认模型（安卓是手势，电脑是鼠标）
     */
    private void sendTouchPoint(ScreenCastReceiver r, String phase, int index, MotionEvent event,
                                int w, int h, long downTime, String via) {
        JSONObject json = touchJson;
        json.clear();
        json.put("phase", phase);
        json.put("id", event.getPointerId(index));
        json.put("x", clamp01(event.getX(index) / w));
        json.put("y", clamp01(event.getY(index) / h));
        if (via != null) {
            json.put("via", via);
        }
        // dt：相对按下的毫秒偏移。发送端按它算每段注入时长，比墙钟更稳（不受两机时钟影响）
        json.put("dt", Math.max(0, event.getEventTime() - downTime));
        json.put("t", SystemClock.elapsedRealtime());
        json.put("seq", ++touchSeq);
        if ("move".equals(phase) && event.getHistorySize() > 0) {
            // 系统会把一帧内的多个采样点批到一起，只发最后一个点等于把中间轨迹全丢掉——
            // 快速画圆时一整圈最后只剩几个折点。历史点按原顺序一并带上。
            JSONArray pts = touchPts;
            pts.clear();
            for (int i = 0, n = event.getHistorySize(); i < n; i++) {
                JSONArray p = new JSONArray();
                p.add(clamp01(event.getHistoricalX(index, i) / w));
                p.add(clamp01(event.getHistoricalY(index, i) / h));
                p.add(Math.max(0, event.getHistoricalEventTime(i) - downTime));
                pts.add(p);
            }
            json.put("pts", pts);
        }
        // sendTouch 会立刻序列化入队，所以上面复用的 json/pts 不会互相覆盖
        r.sendTouch(json);
    }

    /* ---------- 悬浮圆钮：拖动定位 + 弹出菜单 ---------- */

    /**
     * 恢复圆钮上次停留的位置。位置按屏幕比例存，横竖屏切换后仍落在相对位置。
     * 默认落在右上角（顶部留状态栏高度，避免被刘海/状态栏挡住）。
     */
    private void restoreFloatPosition() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatToggle.getLayoutParams();
        int w = floatToggle.getWidth() > 0 ? floatToggle.getWidth() : dp(44);
        int h = floatToggle.getHeight() > 0 ? floatToggle.getHeight() : dp(44);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        float xr = floatPrefs.getFloat(PREF_X, -1f);
        float yr = floatPrefs.getFloat(PREF_Y, -1f);
        if (xr >= 0f && yr >= 0f) {
            lp.leftMargin = clampInt(Math.round(xr * Math.max(1, screenW - w)), 0, Math.max(0, screenW - w));
            lp.topMargin = clampInt(Math.round(yr * Math.max(1, screenH - h)), 0, Math.max(0, screenH - h));
        } else {
            lp.leftMargin = Math.max(0, screenW - w - dp(12));
            lp.topMargin = dp(48);
        }
        lp.gravity = Gravity.TOP | Gravity.START;
        floatToggle.setLayoutParams(lp);
    }

    /** 圆钮触摸：拖动改位置（松手保存），单击展开菜单 */
    private void setupFloatDrag() {
        floatToggle.setOnTouchListener((v, event) -> {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    downMarginX = lp.leftMargin;
                    downMarginY = lp.topMargin;
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (!dragging && Math.abs(dx) < touchSlop && Math.abs(dy) < touchSlop) {
                        return true;
                    }
                    dragging = true;
                    dismissMenu();
                    int screenW = getResources().getDisplayMetrics().widthPixels;
                    int screenH = getResources().getDisplayMetrics().heightPixels;
                    lp.leftMargin = clampInt(downMarginX + Math.round(dx), 0, Math.max(0, screenW - v.getWidth()));
                    lp.topMargin = clampInt(downMarginY + Math.round(dy), 0, Math.max(0, screenH - v.getHeight()));
                    v.setLayoutParams(lp);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        saveFloatPosition(lp);
                        dragging = false;
                    } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                        // 单击：展开 / 收起菜单
                        if (menuPopup.isShowing()) {
                            dismissMenu();
                        } else {
                            showMenu();
                        }
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private void saveFloatPosition(FrameLayout.LayoutParams lp) {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        floatPrefs.edit()
                .putFloat(PREF_X, lp.leftMargin / (float) Math.max(1, screenW - floatToggle.getWidth()))
                .putFloat(PREF_Y, lp.topMargin / (float) Math.max(1, screenH - floatToggle.getHeight()))
                .apply();
    }

    /**
     * 展开菜单，锚定在圆钮旁边；靠边时自动翻到另一侧，避免弹出屏幕外。
     * <p>不自动倒计时收起，点菜单项也不收（连按金刚键、反复开关回声都更省事）；
     * 只有再点一次圆钮、拖动圆钮或直接摸画面时才收起。</p>
     */
    private void showMenu() {
        if (menuPopup.isShowing()) {
            return;
        }
        int[] loc = new int[2];
        floatToggle.getLocationOnScreen(loc);
        menuPopup.getContentView().measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int menuW = menuPopup.getContentView().getMeasuredWidth();
        int menuH = menuPopup.getContentView().getMeasuredHeight();
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // 圆钮在下半屏就把菜单放上面，否则放下面
        int y = loc[1] + floatToggle.getHeight() + dp(4);
        if (y + menuH > screenH) {
            y = loc[1] - menuH - dp(4);
        }
        // 水平方向：默认与圆钮右对齐，越界就推回来
        int x = loc[0] + floatToggle.getWidth() - menuW;
        if (x < dp(8)) {
            x = dp(8);
        }
        try {
            menuPopup.showAtLocation(floatToggle, Gravity.TOP | Gravity.START, x, y);
        } catch (Throwable ignored) {
            return;
        }
    }

    private void dismissMenu() {
        if (menuPopup != null && menuPopup.isShowing()) {
            try {
                menuPopup.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 往悬浮菜单里添加一个菜单项。以后要加功能，在这里所在类里调用本方法即可：
     * {@code addMenuItem(getString(R.string.xxx), v -> { ... });}
     */
    private TextView addMenuItem(String label, View.OnClickListener click) {
        TextView item = new TextView(this);
        item.setText(label);
        item.setTextColor(Color.WHITE);
        item.setTextSize(14f);
        int padV = dp(10);
        item.setPadding(dp(14), padV, dp(14), padV);
        item.setBackgroundResource(android.R.drawable.list_selector_background);
        item.setOnClickListener(click);
        menuItems.addView(item);
        return item;
    }

    /** 回声菜单项的文案：把当前状态直接写在标题上，不用另找地方显示 */
    private String echoLabel() {
        return (echoOn ? "✓ " : "○ ") + getString(R.string.screen_cast_echo);
    }

    /**
     * 发一个系统按键（home / back / recents）。
     * <p>菜单不收：连按（比如连着退几层）时收起再展开太费劲，只有再点一次圆钮才收。</p>
     */
    private void sendKey(String key) {
        ScreenCastReceiver r = receiver;
        if (r == null) {
            return;
        }
        r.sendKey(key);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int clampInt(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        return value > max ? max : value;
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
        // 新会话可能是另一台设备：映射模式一律退回触摸，对面类型重新按 Intent 判定
        peerInput = null;
        peerIsDesktop = isDesktop(getIntent().getIntExtra(EXTRA_DEV_MODE, Device.UNKNOW));
        controlAvailable = null;
        inputMode = MODE_TOUCH;
        resetPad();
        applyInputUi();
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

            @Override
            public void onInputModel(String model) {
                runOnUiThread(() -> {
                    if (!isCurrent() || model.equals(peerInput)) {
                        return;
                    }
                    peerInput = model;
                    // 对面自己报的模型比设备代号可信：同一台机器有没有注入实现只有它知道
                    applyInputUi();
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
        dismissMenu();
        // 排在双击窗口里的待发单击不能活过这个界面，否则它对着已停的 receiver 再点一下
        cancelPendingClick();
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
