package com.fgsqw.lanshare.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.annotation.TargetApi;

import androidx.core.app.NotificationCompat;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.activity.ScreenControlActivity;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.stream.ScreenCastSender;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.utils.StringUtils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 网页远程控制的调度中心：负责授权开关、坐标换算、手势组装与系统按键注入。
 * <p>
 * 网页传来的坐标是归一化到 [0,1] 的，这里乘上当前屏幕的真实像素尺寸后交给
 * {@link ScreenControlService} 注入，跟投屏画面的缩放比例无关。
 * 一次手势（包括多指）必须一次性 dispatch，否则连续滑动会退化成一串独立点击。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class TouchController {

    private static final String CHANNEL_ID = "screen_control_alert";
    private static final int NOTIFICATION_ID = 0x5C80;
    /** 软件内投屏的反向控制申请通知：发送端在后台时用它绕过后台 Activity 启动限制 */
    private static final String CAST_REQUEST_CHANNEL = "screen_control_cast_request";
    private static final int CAST_REQUEST_NOTIFICATION_ID = 0x5C81;

    private static final int MAX_POINTERS = 5;
    private static final int MAX_PATH_POINTS = 256;
    private static final long MAX_DURATION_MS = 10_000L;

    private static final TouchController INSTANCE = new TouchController();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean controlEnabled;
    private volatile boolean pendingEnable;
    private volatile boolean listenerRegistered;
    /**
     * 此刻握着控制权的对端：是什么设备（电脑 / 移动设备 / 网页）、叫什么、什么时候开始的。
     * <p>横幅和常驻通知只写"有其他设备正在控制本机"，用户真正想知道的是"是哪一台"，
     * 所以点下去要能把这几样摊开。</p>
     */
    private volatile String controllerLabel;
    private volatile int controllerMode = Device.UNKNOW;
    private volatile long controlSinceAt;
    /** 弹引导时先记下"是谁在摸"，用户在确认页点了允许才转成正式那份 */
    private volatile String pendingLabel;
    private volatile int pendingMode = Device.UNKNOW;
    /** 最近一个打开投屏页的网页是谁，给按键这类没带对端信息的帧兜底 */
    private volatile String webPeer;
    /** 软件内投屏反向控制的申请节流：一次手势会连发几十个 TOUCH 帧，不能反复弹确认页 */
    private volatile long lastCastRequestAt;
    private static final long CAST_REQUEST_INTERVAL_MS = 5_000L;
    /**
     * 用户拒绝或主动停止之后的冷静期：这段时间内不再因为对方还在摸画面就反复弹确认。
     * <p>没有它的话，"停止控制"之后对方每 5 秒就能拉起一次授权页，等于用弹窗催用户。</p>
     */
    private volatile long castRequestBlockUntil;
    private static final long CAST_REQUEST_BLOCK_MS = 30_000L;
    /**
     * 系统无障碍开关开着、服务却没绑上的起始时刻（0 表示当前已绑上或压根没开）。
     * <p>进程刚重启时系统等几秒会自己重绑，这时催用户纯属打扰；但服务一旦被系统判成
     * crashed（HyperOS 清理后台之后很常见），重绑永远不会来，只能回设置页把开关关了再开。
     * 宽限期就是区分这两者的唯一依据。</p>
     */
    private volatile long a11yUnboundSince;
    private static final long A11Y_REBIND_GRACE_MS = 8_000L;
    /** 用户在确认页点过"允许"：跨会话记住，避免每轮投屏都重新开一次无障碍 */
    private static final String PREF_CAST_CONTROL_GRANTED = "cast_control_granted";
    /** 用户主动停止过远程控制：优先于授权标记，直到再次点"允许" */
    private static final String PREF_CAST_CONTROL_REVOKED = "cast_control_revoked";
    /** enabled_accessibility_services 里可能出现的两种组件名写法 */
    private static final String A11Y_SHORT = "com.fgsqw.lanshare/.service.ScreenControlService";
    private static final String A11Y_FULL =
            "com.fgsqw.lanshare/com.fgsqw.lanshare.service.ScreenControlService";

    // ==========================================================================
    // 实时触摸：一根队列 + 一个消费线程，收到就发。
    //
    // 发送端每产生一个触摸点就往队列里塞一条；这边只有一个消费线程：
    // 取一批（一次取空、按手指归并）-> dispatch 一段 -> 等系统播完 -> 再取。
    //
    // 只有一处小心思是系统强制的：同一时刻只能有一条手势链在飞。两条同时在飞，
    // 系统会取消前一条并抬起指针，表现出来就是"轨迹突然消失、从另一个点重新按下"。
    // 顺序消费天然满足这一点，所以不需要额外的"在飞标志"。
    //
    // 延迟靠"每轮最多播 SEG_MAX_MS 的真实内容"钉死：一轮的墙钟耗时等于
    // 段长 + 固定开销，段长不封顶的话每轮都会把开销攒成落后，越拖越钝。
    // 超预算就丢队头（最旧）的 MOVE，剩下的点仍按原始时间戳连续，只是密度变稀、
    // 位移被压进更短的时间里播完 —— 等于让注入主动追上手指。
    // ==========================================================================
    /**
     * 队列上限，纯内存兜底。延迟不靠它控，靠每轮的时间预算控。
     * 消费线程每一轮都会把队列一次取空（同一轮里所有手指的点合成一次
     * dispatch），所以这里只需要装得下"几帧采样 × 三根手指"，不需要靠它控延迟。
     * 之前是 12，单指够用；三指时一帧就能塞满，满了开始丢点，
     * 丢掉的是任意一根手指的采样——表现出来就是"一根卡住、另一根乱跳"。
     */
    private static final int TOUCH_QUEUE_MAX = 4096;
    /**
     * 一段最短播多久。系统在 Android 11+ 上是每 16ms 从 Path 上切一个事件，
     * 段短于 16ms 时整段只有 1 个点，速度拟合直接降阶到"只有位置、没有速度"。
     */
    private static final int SEG_MIN_MS = 16;
    /**
     * 一段最长播多久，同时也是每轮允许注入的真实内容预算。
     * <p>一轮的墙钟耗时 = 段长 + 固定开销（取批、dispatch、回调唤醒）。段长不封顶时，
     * 每轮都把这点开销攒成落后：内容时间 1:1 追平，墙钟却一直在多花，拖久了就是
     * "越拖越钝、松手后还在继续划"。封顶之后，超出预算的旧点在入批时被丢掉，
     * 落后被钉死在这个数上而不是无限增长。</p>
     * <p>取 60ms 而不是更小：观看端采样间隔本身就有 8~30ms，段太短会让每轮都变成
     * "只有几个点的短促位移"，注入端反而出现一顿一顿的感觉；60ms 已经在
     * "跟手"和"轨迹平滑"之间偏向前者，同时留出了 dispatch 抖动的余量。</p>
     */
    private static final int SEG_MAX_MS = 60;
    /**
     * 抬手那一段的时长上限。
     * <p>抬手是"状态变化"而不是"位移"，播多久都不影响轨迹形状，只影响什么时候真的松开。
     * 压到 32ms 等于让列表/翻页尽早拿到最后一个速度样本，松手到画面开始滚的等待明显缩短。</p>
     */
    private static final int END_SEG_MAX_MS = 32;
    /**
     * 完全没数据时（真的按住不动）**第一段**撑多久，也是连续静止时逐级加长的起点。
     * <p>手指静止时观看端不产生 MOVE，队列会一直是空的；手势链一停下来系统就把指针
     * 抬了（实测 3~4 秒，长按表现为自己断触）。所以只要手指还按着，就一段接一段地补
     * 原地手势。取 24ms 起步、静止越久越长（见 {@link #IDLE_SEG_MAX_MS}）：一段保活就是
     * 一块"手指不动、新采样只能排队等"的时间，静止时这块时间不要钱，一旦重新开始动
     * 才要钱，所以从最短档起步，靠连续静止才往上爬。</p>
     */
    private static final int KEEPALIVE_SEG_MS = 24;
    /**
     * 按住不动时段长的上限：静止段按 24 → 48 → 96 → 100ms 逐级翻倍，到顶就不再涨。
     * <p>为什么段长能降抖动：系统把 Path 变成事件是按<b>距离</b>匀速切点的，每段只要
     * 位移超过 0.5px 就能被认成"有移动"，于是伪速度 = 每段位移 ÷ 段长。位移有 0.5px
     * 的地板（低于它实测 ~9ms 就被 {@code onCancelled}，链断、重按、长按永远凑不满
     * 500ms），段长却没有天花板——拉长段长是唯一能同时保住链又把伪速度压下去的旋钮。
     * 100ms 配 1px 就是 10px/s，比原来 2px/24ms 的 83px/s 低一个数量级。</p>
     * <p>代价只在"从静止起手开始拖"的那一瞬间：这段时间里新采样只能排队，等段播完才发，
     * 最多迟 100ms，且只有静止超过 ~200ms 之后才会吃满。</p>
     */
    private static final int IDLE_SEG_MAX_MS = 100;
    /**
     * 静止段每步的位移。必须明显大于 0.5px（系统在 {@code segPts} 去重用的就是这条线），
     * 取 1px 是这个地板的两倍余量，同时是触摸能感知的最小量级。
     */
    private static final float WANDER_STEP_PX = 1f;
    /**
     * 静止段微漂的折返边界（相对基准点 ±3px）。
     * <p>做成"每段同方向挪 1px，撞到边界才折返"的慢三角波，而不是每段来回翻的方波：
     * 方波每段反转一次方向，等于往 {@code VelocityTracker} 里灌 21Hz 的 ±83px/s 高频噪声，
     * 甩动/翻页的速度拟合首当其冲。三角波在 100ms 档下每 ~600ms 才反转一次。
     * 3px 仍在 touchSlop（8dp，这屏约 22px）之内，不会把长按带成拖动；且来回净零，
     * 手指不会漂离目标点。</p>
     */
    private static final float WANDER_BOUND_PX = 3f;
    /**
     * 滚轮甩动沿滚动方向两端各留的边距（归一化）。
     * <p>竖向 pager 的翻页判定看的是行程和速度，光标停在屏幕顶部时如果按光标位置起手势，
     * 行程被状态栏截掉一半，滚轮就"没反应"，所以宁可整段平移也要保住行程。</p>
     */
    private static final float SCROLL_EDGE_V = 0.12f;
    /** 垂直于滚动方向留的边距，避开状态栏图标和侧边手势区 */
    private static final float SCROLL_EDGE_H = 0.06f;
    /** 滚轮甩动的目标速度，单位是"屏/秒"（对照实测：手指甩 44% 屏用了 180ms ≈ 2.4） */
    private static final float SCROLL_SPEED = 2.4f;
    private static final int SCROLL_MIN_MS = 100;
    private static final int SCROLL_MAX_MS = 320;
    /**
     * 为什么"段越短越跟手"：系统的 {@code MotionEventGenerator} 把 Path 变成事件时按时间
     * 均匀采样（Android 11+ 每 16ms 一个），再用 {@code PathMeasure.getPosTan(总长 ×
     * 时间比例)} 取位置。也就是说<b>沿 Path 永远匀速</b>，点写得多密都不影响速度分布，
     * 只影响折线形状。所以一段塞多少个采样点都不会让手感变好，真正决定速度还原度的
     * 是段长本身 —— 段越长，手指真实的"加速→匀速→减速→松手"被抹平得越彻底，
     * 桌面 Launcher 判翻页看的就是松手前那 100ms 的速度，自然判不准。
     * {@link #SEG_MAX_MS} 压在 60ms 就是这个原因。
     */
    /** 按下后位移超过这个距离才算拖动，否则按点击处理 */
    private static final float DRAG_SLOP_PX = 2f;

    private static final int PHASE_BEGIN = 0;
    private static final int PHASE_MOVE = 1;
    private static final int PHASE_END = 2;

    /**
     * 同时注入的手指数量上限。多指手势（捏合缩放、双指旋转）够用，
     * 再多的手指系统手势注入也很难保持稳定，先卡三根。
     */
    private static final int MAX_FINGERS = 3;

    /**
     * 丢点自检：发送端每个包带一个自增 seq，这里看有没有缺口。
     * <p>TCP 不会丢包，会丢的只有两个地方——发送端在 UI 派发之前就被系统合并，
     * 或者接收端队列满时丢最旧。把 seq 记下来，滑一次就能知道到底是哪一种，
     * 不用再靠猜。统计每秒落一行到 files/touch_stat.log（MIUI 会过滤应用 logcat）。</p>
     */
    private volatile int statRecv;
    private volatile int statPts;
    private volatile int statSeqGap;
    private int lastSeq = -1;
    /** 以下只在注入线程里读写 */
    private int statSeg;
    private int statIdle;
    /** 本轮被时间预算裁掉的采样点数：非零说明确实进入了"追手指"状态 */
    private int statTrim;
    /** 手指槽位不够用被整根忽略的次数：正常三指内应当一直是 0 */
    private int statNoSlot;
    /** 被系统取消的段数：按住不动时若这条数往上走，说明静止段根本续不上链 */
    private int statCancel;
    private long statDurSum;
    /**
     * 注入落后量（毫秒）：{@code (本机时刻 - begin 到达时刻) - 最新点的手势内 dt}。
     * 跟得上时它约等于单向网络耗时，是个常数；持续变大就是每轮多攒了一点延迟。
     */
    private long statLagSum;
    private int statLagCount;
    private long statLagMax;
    private long statAt;

    /** 队列里的一条触摸，坐标已经是屏幕像素 */
    private static final class TouchPoint {
        /** 手指编号（对端的 pointerId），同一时刻最多 MAX_FINGERS 根 */
        int id;
        int phase;
        float x;
        float y;
        /** 该点相对按下的毫秒偏移，由发送端给出；老客户端没有就一直是 0 */
        long dt;
        /** 本机收到这个点的时刻：和 dt 一对比就知道注入比手指慢了多少（延迟自检用） */
        long localAt;
    }

    /**
     * 一根手指的注入状态，对应一条独立的 stroke 链。
     * <p>多指时每根手指各有一条链，但每次 dispatch 必须把所有链放进同一个
     * {@link GestureDescription} 一起提交，系统才知道它们是同时按下的多根手指。</p>
     */
    private static final class Finger {
        boolean down;
        /** 链尾实际坐标：下一段必须从这里起笔 */
        float x, y;
        float downX, downY;
        /** 已经离开按下点超过 touch slop，之后才把采样当拖动 */
        boolean moved;
        /** 上一个已消费的采样点时间（对端手势的绝对 dt），下一段的接缝时长从它算起 */
        long prevDt;
        /** 本段的目标位置；没有真实采样时原地续一段 */
        boolean hasTarget;
        float targetX, targetY;
        /** 本段播完就把这根手指抬起来 */
        boolean ending;
        /**
         * 本段要经过的采样点（本批内该手指的全部 history 点，按时间顺序）。
         * <p>每个点是 {x, y, dt}，dt 用对端手势的绝对毫秒，分段和算时长都靠它。
         * 这些点必须全部写进 Path：只留最后一个点等于把中间轨迹扔掉，
         * 系统只能按"起点→终点"匀速插值，手指实际的加速/减速就被抹平了，
         * 抬手速度自然是错的，画快圆也会变成多边形。</p>
         */
        final java.util.ArrayList<float[]> segPts = new java.util.ArrayList<>();
        /**
         * 本轮这段内容的起点：本批第一个采样点到来之前，链尾所在的时间。
         * <p>段时长 = 最后一个点 − 这个起点，所以"上一段播完到第一个新点之间"那段
         * 接缝也算进播放时间里，播出来的速度就等于手指的真实速度，不会因为丢一段而抢跑。</p>
         */
        long roundStartDt;
        /**
         * 本笔手势第一个点（begin）在本机到达的时刻。
         * <p>和 {@code lastPtDt} 一比就是当前落后量：{@code (now - beginAtLocal) - lastPtDt}
         * 等于"手指已经走到第 N 毫秒，我这里才刚开始处理"。注入跟得上的话这个值恒定
         * （约等于单向网络耗时），一路往上爬就是每轮多攒了一点延迟，手感越拖越钝。
         * 两机时钟不用对齐，用的全是本机时间和对端手势内的相对时间。</p>
         */
        long beginAtLocal;
        /** 本批最后一个采样点在手势内的 dt，和 beginAtLocal 配对算落后 */
        long lastPtDt;
        GestureDescription.StrokeDescription stroke;
        GestureDescription.StrokeDescription nextStroke;
        float nextX, nextY;
        /**
         * 本段链尾相对"真实基准点"的微漂偏移（只在按住不动时用，沿 x）。
         * <p>链尾会被 {@link #commitFingers} 写回 {@code x}，所以基准只能算出来：
         * {@code 基准 = x - wander}。发下一段时先把自己上一次的偏移还回去再加新的，
         * 基准点才不会被自己的微漂拖走。</p>
         */
        float wander;
        /** 微漂方向，撞到 {@link #WANDER_BOUND_PX} 才翻 */
        int wanderDir = 1;
        /** 当前静止档：每次原地续段翻倍，到 {@link #IDLE_SEG_MAX_MS} 封顶；来真实采样就归位 */
        int idleDur = KEEPALIVE_SEG_MS;

        void reset() {
            down = false;
            moved = false;
            hasTarget = false;
            ending = false;
            stroke = null;
            nextStroke = null;
            prevDt = 0L;
            segPts.clear();
            roundStartDt = 0L;
            beginAtLocal = 0L;
            lastPtDt = 0L;
            wander = 0f;
            wanderDir = 1;
            idleDur = KEEPALIVE_SEG_MS;
        }
    }

    /** 触摸队列：网络线程入队，注入线程出队 */
    private final ArrayDeque<TouchPoint> touchQueue = new ArrayDeque<>();
    private volatile Thread touchWorker;
    /** 最后一个入队点的坐标：控制关闭时用它把手指原地抬起 */
    private volatile float lastQueueX;
    private volatile float lastQueueY;
    private volatile long lastQueueDt;
    /** 屏幕尺寸缓存：getRealScreenSize 每次都要走 WindowManager，没必要每帧都问 */
    private int[] realScreen;
    private long realScreenAt;
    /** 被控方中途转屏时没有新的 begin 来触发刷新，靠这个超时兜底（转屏后 1 秒内纠正） */
    private static final long SCREEN_CACHE_TTL_MS = 1_000L;

    /** 手势回调专用线程：主线程渲染卡顿时不能让它拖慢段间衔接 */
    private Handler gestureHandler;
    private HandlerThread gestureThread;

    private final StreamManager.Listener streamListener = (camera, status) -> {
        if (camera) {
            return;
        }
        if (controlEnabled && (StreamManager.STATUS_STOPPED.equals(status)
                || StreamManager.STATUS_ERROR.equals(status)
                || StreamManager.STATUS_IDLE.equals(status))) {
            Context context = App.getInstance();
            if (context != null) {
                // 只是本轮投屏结束，不是用户主动撤销控制：
                // 不清除已授予的标记，下轮会话自动恢复，不用再开一次无障碍
                endSession(context);
            }
        }
    };

    private TouchController() {
    }

    private void ensureListener() {
        if (listenerRegistered) {
            return;
        }
        listenerRegistered = true;
        StreamManager.getScreen().addListener(streamListener);
    }

    public static TouchController get() {
        return INSTANCE;
    }

    public boolean isControlEnabled() {
        return controlEnabled;
    }

    /** 服务实例是否真的绑上了（能注入手势） */
    public boolean isAccessibilityConnected() {
        return ScreenControlService.isConnected();
    }

    /**
     * 现在是否真的能被远端控制：开关打开 + 无障碍服务已绑定。
     * <p>{@link #isAccessibilityReady()} 回答的是"有没有能力"，这个回答的是"此刻通不通"——
     * 用户点了停止之后能力还在，但触摸不该再被注入，观看端也不该以为自己还能操作。</p>
     */
    public boolean isControlActive() {
        return controlEnabled && ScreenControlService.isConnected();
    }

    /**
     * 系统设置里是否已经开启了本应用的无障碍服务。
     * <p>这是"一次性开启"的真实依据：无障碍开关存在 Settings.Secure，进程被杀、
     * 应用重装、投屏会话重启都不会让进程内的 {@code ScreenControlService.instance} 立刻恢复，
     * 但系统开关始终还在。只靠 instance 判定会把用户反复甩到系统设置页。</p>
     */
    public static boolean isSystemAccessibilityEnabled(Context context) {
        if (context == null) {
            return false;
        }
        // 官方公开 API，普通应用可查；Android 17 上直接读 Settings.Secure 可能拿不到值
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            context.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                java.util.List<android.accessibilityservice.AccessibilityServiceInfo> list =
                        am.getEnabledAccessibilityServiceList(
                                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                if (list != null) {
                    for (android.accessibilityservice.AccessibilityServiceInfo info : list) {
                        android.content.pm.ResolveInfo ri = info.getResolveInfo();
                        if (ri != null && ri.serviceInfo != null
                                && "com.fgsqw.lanshare".equals(ri.serviceInfo.packageName)
                                && "com.fgsqw.lanshare.service.ScreenControlService"
                                        .equals(ri.serviceInfo.name)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // 兜底：低版本或 ROM 不返回列表时读 Secure 字符串
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled != null) {
                for (String item : enabled.split(":")) {
                    String s = item.trim();
                    if (A11Y_SHORT.equalsIgnoreCase(s) || A11Y_FULL.equalsIgnoreCase(s)) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private volatile long a11yDiagAt;

    /** 是否已具备控制能力：服务已绑定，或系统已开启只等重绑 */
    public boolean isAccessibilityReady() {
        boolean bound = ScreenControlService.isConnected();
        boolean systemOn = isSystemAccessibilityEnabled(App.getInstance());
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - a11yDiagAt >= 3000L) {
            a11yDiagAt = now;
            android.util.Log.d("TouchController", "a11y ready bound=" + bound
                    + " systemOn=" + systemOn + " granted=" + castControlGranted());
        }
        return bound || systemOn;
    }

    /**
     * 无障碍"名义开着、实际注不进去"是否已经持续超过宽限期。
     * <p>每次触摸帧申请控制时顺带计时：绑上或系统开关关掉就归零，超期后调用方应当把用户
     * 带回设置页，而不是继续静默丢帧。</p>
     */
    public boolean isA11yStalled(Context context) {
        if (ScreenControlService.isConnected() || !isSystemAccessibilityEnabled(context)) {
            a11yUnboundSince = 0L;
            return false;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (a11yUnboundSince == 0L) {
            a11yUnboundSince = now;
            return false;
        }
        return now - a11yUnboundSince >= A11Y_REBIND_GRACE_MS;
    }

    /**
     * 是否已获得跨会话授权。用户在系统设置里手动打开 LANShare 无障碍服务本身就是
     * 一次明确授权（系统会弹风险提示），所以系统开关开着即视为已授权，装新版 / 进程
     * 重启后不必再点一次"允许"。用户主动停止过则以此标记为准。
     */
    private boolean castControlGranted() {
        if (App.getInstance() == null) {
            return false;
        }
        if (App.getPrefUtil().getBoolean(PREF_CAST_CONTROL_REVOKED, false)) {
            return false;
        }
        return App.getPrefUtil().getBoolean(PREF_CAST_CONTROL_GRANTED, false)
                || isSystemAccessibilityEnabled(App.getInstance());
    }

    private void setCastControlGranted(boolean granted) {
        if (App.getInstance() != null) {
            App.getPrefUtil().saveBoolean(PREF_CAST_CONTROL_GRANTED, granted);
            App.getPrefUtil().saveBoolean(PREF_CAST_CONTROL_REVOKED, !granted);
        }
    }

    /** 结束一轮投屏：收掉手势和状态，但保留"用户已授权"这一事实 */
    private void endSession(Context context) {
        resetLiveGestures();
        controlEnabled = false;
        clearController();
        StreamManager.getScreen().setControlEnabled(false);
        cancelNotification(context);
        ScreenCastSender.pushControlStatus();
    }

    private void enableNow(Context context) {
        // 开启这一刻说清楚是对端谁：引导是先弹给用户的，只有用户点了允许才算数
        if (!StringUtils.isEmpty(pendingLabel) || pendingMode != Device.UNKNOW) {
            controllerLabel = pendingLabel;
            controllerMode = pendingMode;
            controlSinceAt = android.os.SystemClock.elapsedRealtime();
            pendingLabel = null;
            pendingMode = Device.UNKNOW;
        } else if (controlSinceAt == 0L) {
            controlSinceAt = android.os.SystemClock.elapsedRealtime();
        }
        controlEnabled = true;
        StreamManager.getScreen().setControlEnabled(true);
        showNotification(context);
        ScreenCastSender.pushControlStatus();
    }

    private void clearController() {
        controllerLabel = null;
        controllerMode = Device.UNKNOW;
        controlSinceAt = 0L;
    }

    /** 投屏页这条连接是谁：IP 加上令牌备注名，按键这类没带对端信息的输入帧拿它兜底 */
    public void webPeer(String peer) {
        if (!StringUtils.isEmpty(peer)) {
            webPeer = peer;
        }
    }

    /** 软件内投屏发起方的展示名：会话还在就直接取握手时的设备，会话断了就没得写 */
    private static String castPeerLabel() {
        return ScreenCastSender.currentPeerLabel();
    }

    /** 对端展示名：有备注名就"备注名 (IP)"，只有 IP 就退回 IP，两者都没有返回 null */
    public static String peerLabel(String name, String ip) {
        if (StringUtils.isEmpty(name)) {
            return StringUtils.isEmpty(ip) ? null : ip;
        }
        return StringUtils.isEmpty(ip) ? name : name + " (" + ip + ")";
    }

    /**
     * 控制权开着、摸画面的却换了一台：明细得跟着改口。
     * <p>常见于网页端先点了"开启控制"、PC 客户端随后直连进来投触摸。申请路径在那之前
     * 会被"已经可控"短路，什么都不做的话用户从电脑操作却看到"网页端"，等于把这条信息
     * 说反。触摸帧是 60~120Hz，所以先比对再改，同一台设备不会反复重置时长。</p>
     */
    private void retarget(String label, int mode) {
        if (StringUtils.isEmpty(label) || mode == Device.UNKNOW) {
            return;
        }
        if (mode == controllerMode && controllerLabel != null && controllerLabel.equals(label)) {
            return;
        }
        controllerLabel = label;
        controllerMode = mode;
        controlSinceAt = android.os.SystemClock.elapsedRealtime();
        Context context = App.getInstance();
        if (context != null) {
            showNotification(context);
        }
        android.util.Log.d("TouchController", "control retargeted mode=" + mode + " peer=" + label);
    }

    /**
     * 对端是哪一类设备。用户要的是"电脑 / 手机 / 网页"，不是我们内部的通道号：
     * 从 PC 客户端直连过来却写"网页端"，等于把这条信息说反了。
     */
    private static String channelLabel(Context context, int mode) {
        switch (mode) {
            case Device.WEB:
                return context.getString(R.string.screen_control_detail_channel_web);
            case Device.ANDROID:
            case Device.IOS:
            case Device.HARMONY_OS:
                return context.getString(R.string.screen_control_detail_channel_mobile);
            case Device.WINDOWS:
            case Device.LINUX:
            case Device.MAC_OS:
                return context.getString(R.string.screen_control_detail_channel_pc);
            default:
                return context.getString(R.string.screen_control_detail_channel_other);
        }
    }

    /**
     * "是哪台设备在用本机"的明细，供常驻通知与主界面横幅点开后的详情弹窗展示。
     * <p>横幅和通知都只有一行，用户点它想知道的却是通道、对端、状态、时长这四样，
     * 所以在这里一次性拼好，两个入口共用同一份口径。</p>
     * <p>记不全就现场补：无障碍重绑那条恢复路径是直接从 {@link #enableNow(Context)} 进来的，
     * 手里没有引导时那份对端信息；只在看、还没开放控制时同样没有记录。这两种情况都拿
     * 当前会话兜底，否则用户点开只会看到"未识别的对端设备"。</p>
     *
     * @return 既没在开放控制、也没有任何会话在看本机时返回 null，由调用方显示空态
     */
    public String controlDetail(Context context) {
        if (context == null) {
            return null;
        }
        long since = controlSinceAt;
        int mode = controllerMode;
        String label = controllerLabel;
        Device target = ScreenCastSender.currentTarget();
        if (target != null && (mode == Device.UNKNOW || StringUtils.isEmpty(label))) {
            mode = target.getDevMode();
            label = castPeerLabel();
        }
        boolean watching = StreamManager.getScreen().isCapturing()
                || StreamManager.getCamera().isCapturing() || target != null;
        if (mode == Device.UNKNOW && StringUtils.isEmpty(label) && watching) {
            mode = Device.WEB;
            label = webPeer;
        }
        if (since == 0L && !watching) {
            return null;
        }
        String device = StringUtils.isEmpty(label)
                ? context.getString(R.string.screen_control_detail_unknown) : label;
        boolean controlling = isControlActive();
        String state = context.getString(controlling
                ? R.string.screen_control_detail_state_control
                : R.string.screen_control_detail_state_watch);
        String duration = android.text.format.DateUtils.formatElapsedTime(controlling
                ? (android.os.SystemClock.elapsedRealtime() - since) / 1000L : 0L);
        return context.getString(R.string.screen_control_detail_fmt,
                channelLabel(context, mode), device, state, duration);
    }

    /**
     * 网页请求开启控制：拉起确认页，由用户决定是否授权。
     *
     * @param peer 发起这条请求的网页是谁（备注名 + IP），授权成功后进"谁在控制本机"的明细
     */
    public void requestEnable(Context context, String peer) {
        ensureListener();
        // 没在投屏就不接受控制，避免看不到画面却把手机操作暴露出去
        if (!StreamManager.getScreen().isCapturing()) {
            StreamManager.getScreen().setControlEnabled(false);
            return;
        }
        if (isControlActive()) {
            // 已经可控时来的人可能就是正在摸画面的那台，顺手把明细对上
            retarget(peer, Device.WEB);
        }
        if (isControlActive() || (pendingEnable && !isA11yStalled(context))) {
            // 报出去的是"此刻通不通"，不是"用户有没有授权过"
            StreamManager.getScreen().setControlEnabled(isControlActive());
            return;
        }
        // 上次跳了无障碍设置但没真正开启，这次重新走确认流程
        pendingEnable = false;
        pendingLabel = peer;
        pendingMode = Device.WEB;
        Intent intent = new Intent(context, ScreenControlActivity.class);
        intent.putExtra(ScreenControlActivity.EXTRA_A11Y_STALLED, isA11yStalled(context));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /**
     * 软件内投屏的反向控制申请：接收端一开始触摸画面就调用。
     * <p>网页端是用户在页面上主动点"开启控制"才走 {@link #requestEnable(Context, String)}；
     * 应用内观看页没有这个按钮，只能由第一个触摸帧触发。这里复用同一个确认页和
     * 无障碍设置流程，成功后 {@link #onAccessibilityConnected()} 会自动置位
     * {@code controlEnabled}，后续触摸就能被 {@link #handleCastTouch} 注入。</p>
     *
     * @return 调用之后本机是否已经真的能被控制，发送端据此如实回推状态帧，
     *         而不是把"申请已发出"当成"已就绪"
     */
    public boolean requestCastControl(Context context) {
        if (context == null) {
            return false;
        }
        Device target = ScreenCastSender.currentTarget();
        if (isControlActive()) {
            pendingEnable = false;
            // 控制可能是网页端先开起来的，现在摸画面的是这台投屏设备：明细要跟过去
            retarget(castPeerLabel(), target == null ? Device.UNKNOW : target.getDevMode());
            return true;
        }
        // 系统开关开着但服务没绑上：宽限期内给系统重绑的时间，别催；超期还绑不上就是
        // 服务被系统判成 crashed，等不来重绑，必须继续往下把用户带回设置页把开关重开一次。
        boolean stalled = isA11yStalled(context);
        if ((controlEnabled || pendingEnable) && !stalled) {
            android.util.Log.d("TouchController", "cast control request waiting for rebind enabled="
                    + controlEnabled + " pending=" + pendingEnable);
            return false;
        }
        if (stalled) {
            controlEnabled = false;
            StreamManager.getScreen().setControlEnabled(false);
        }
        // 这一路没有网页那个"开启控制"按钮，摸画面的人只能从会话的 target 反查
        pendingLabel = castPeerLabel();
        pendingMode = target == null ? Device.UNKNOW : target.getDevMode();
        // 系统里已经开启过一次、用户授权过、服务也确实绑上了：直接恢复，不再弹确认页、不再甩设置页。
        if (castControlGranted() && ScreenControlService.isConnected()) {
            enableNow(context);
            android.util.Log.d("TouchController",
                    "cast control auto resumed from bound accessibility service");
            return isControlActive();
        }
        // 只有软件内投屏会话的 TOUCH 帧会走到这里，此时投屏必然在进行中。
        // 不再依赖 StreamManager.isCapturing()：那是网页端 fMP4 状态机，
        // 与直连会话不是一回事，某些时序下它还没置位会让申请被静默吞掉。
        raiseControlGuide(context, true, stalled);
        // 引导要么刚弹出来、要么被限流挡下，总之还没被授权，如实回推"暂不可控"
        return false;
    }

    /**
     * 网页端摸过来了，但本机注入不了：把"有人想操作"变成看得见的引导。
     * <p>原来这里直接丢帧，只有页面上那个"开启控制"按钮点了才弹确认页——而绝大多数人
     * 的第一反应是直接在画面上摸，摸不动又不知道为什么。触摸到达本身就是明确意图，
     * 拿它当触发器，和软件内投屏那条路保持一致的行为。</p>
     *
     * @param peer 摸画面的那个网页是谁；为空时退回最近一个投屏页的连接
     */
    public void onWebInputWithoutControl(String peer) {
        Context context = App.getInstance();
        if (context == null || isControlActive()) {
            return;
        }
        // 没在投屏就不接受控制：看不到画面却把操作交出去，比页面上点错一下严重得多
        if (!StreamManager.getScreen().isCapturing()) {
            return;
        }
        boolean stalled = isA11yStalled(context);
        // 已经在设置页走一趟了（用户点了允许、只等服务绑上）：别再来一层确认页
        if (pendingEnable && !stalled) {
            return;
        }
        if (stalled) {
            controlEnabled = false;
            StreamManager.getScreen().setControlEnabled(false);
        }
        String who = StringUtils.isEmpty(peer) ? webPeer : peer;
        if (!StringUtils.isEmpty(who)) {
            pendingLabel = who;
            pendingMode = Device.WEB;
        }
        raiseControlGuide(context, false, stalled);
    }

    /**
     * 弹出授权引导：前台直接起确认页，后台改走高优先级通知。
     * <p>输入帧是 60~120Hz，两条路共用这一份限流：CAST_REQUEST_INTERVAL_MS 内最多一次，
     * 用户刚拒绝过则整段冷静期里都不再打扰，免得变成催确认。</p>
     *
     * @param castControl 申请是否来自软件内投屏（另一台设备），决定确认页文案
     * @param stalled 系统无障碍开关还开着、服务却已被判死，文案要改成"重新开关一次"
     */
    private void raiseControlGuide(Context context, boolean castControl, boolean stalled) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now < castRequestBlockUntil || now - lastCastRequestAt < CAST_REQUEST_INTERVAL_MS) {
            android.util.Log.d("TouchController", "control guide throttled");
            return;
        }
        lastCastRequestAt = now;
        ensureListener();
        Intent intent = new Intent(context, ScreenControlActivity.class);
        intent.putExtra(ScreenControlActivity.EXTRA_CAST_CONTROL, castControl);
        intent.putExtra(ScreenControlActivity.EXTRA_A11Y_STALLED, stalled);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // 应用在前台时直接弹确认页，零额外步骤
        if (App.isForeground()) {
            try {
                context.startActivity(intent);
                android.util.Log.d("TouchController", "control guide raised cast=" + castControl);
                return;
            } catch (Exception e) {
                android.util.Log.w("TouchController", "control guide failed: " + e);
            }
        }
        // 发送端很可能在刷视频/看别的应用（本机不在前台）：Android 10+ 会直接吞掉
        // 后台 startActivity（BAL_BLOCK）。用高优先级通知兜底：亮屏弹 heads-up，
        // 并常驻通知栏供随时点进确认页。
        showCastRequestNotification(context, intent);
        try {
            context.startActivity(intent);
            android.util.Log.d("TouchController",
                    "control guide retried after notification cast=" + castControl);
        } catch (Exception ignored) {
        }
    }

    private void showCastRequestNotification(Context context, Intent intent) {
        try {
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(CAST_REQUEST_CHANNEL,
                        App.getResString(R.string.screen_control_cast_request_channel),
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(
                        App.getResString(R.string.screen_control_cast_request_notification_text));
                manager.createNotificationChannel(channel);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(context,
                    CAST_REQUEST_NOTIFICATION_ID, intent, flags);
            Notification notification = new NotificationCompat.Builder(context, CAST_REQUEST_CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(App.getResString(
                            R.string.screen_control_cast_request_notification_title))
                    .setContentText(App.getResString(
                            R.string.screen_control_cast_request_notification_text))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setContentIntent(pi)
                    // 不用 setFullScreenIntent：部分 ROM 的 USE_FULL_SCREEN_INTENT 是 ignore，
                    // 通知会被打上 FSI_REQUESTED_BUT_DENIED 只闪一下横幅、下拉栏里找不到，
                    // 用户错过就没入口了。高优先级普通通知亮屏弹 heads-up 且常驻通知栏。
                    .setAutoCancel(true)
                    .setTimeoutAfter(300_000)
                    .build();
            manager.notify(CAST_REQUEST_NOTIFICATION_ID, notification);
            android.util.Log.d("TouchController", "cast control request notification posted");
        } catch (Throwable e) {
            android.util.Log.w("TouchController", "cast control notification failed: " + e);
        }
    }

    /** 确认页起来后收掉申请通知，避免用户再点一次又弹一层 */
    public static void cancelCastRequest(Context context) {
        try {
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(CAST_REQUEST_NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    public void disable(Context context) {
        pendingEnable = false;
        // 用户主动停止：撤销跨会话授权，下次要重新确认
        setCastControlGranted(false);
        resetLiveGestures();
        if (controlEnabled) {
            controlEnabled = false;
            StreamManager.getScreen().setControlEnabled(false);
            cancelNotification(context);
        } else {
            StreamManager.getScreen().setControlEnabled(false);
        }
        // 如实告诉发起方"现在摸不动了"，不然画面上看着还在投、实际没反应
        ScreenCastSender.pushControlStatus();
    }

    /**
     * 用户在确认页同意后调用。无障碍服务尚未开启时先记下意图，跳设置页，
     * 服务连上后自动完成开启，避免用户来回确认两次。
     */
    public void confirmEnable(Context context) {
        pendingEnable = false;
        // 用户点过"允许"，记到偏好里：系统无障碍只需开这一次，后续会话自动恢复
        setCastControlGranted(true);
        if (!ScreenControlService.isConnected()) {
            pendingEnable = true;
            // 系统里没开要去开；开着但服务已被判死（宽限期内等不来重绑）也得去设置页
            // 关一次再开，光在应用里等是等不回来的。只有刚重启那几秒才是真的"等重绑就行"。
            if (!isSystemAccessibilityEnabled(context) || isA11yStalled(context)) {
                Intent intent = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
            } else {
                android.util.Log.d("TouchController",
                        "accessibility already enabled, waiting for service rebind");
            }
            return;
        }
        enableNow(context);
    }

    public void cancelRequest() {
        pendingEnable = false;
        // 用户明确点了"取消"：这段时间里对方再怎么摸也不重弹，避免变成催确认
        castRequestBlockUntil = android.os.SystemClock.elapsedRealtime() + CAST_REQUEST_BLOCK_MS;
        StreamManager.getScreen().setControlEnabled(controlEnabled);
        ScreenCastSender.pushControlStatus();
    }

    void onAccessibilityConnected() {
        Context context = App.getInstance();
        if (context == null) {
            return;
        }
        boolean systemOn = isSystemAccessibilityEnabled(context);
        if ((pendingEnable || (castControlGranted() && systemOn)) && !controlEnabled) {
            pendingEnable = false;
            enableNow(context);
        } else if (!controlEnabled) {
            StreamManager.getScreen().setControlEnabled(false);
        }
        // 被控方可能在同意投屏后才去开无障碍，状态要立刻同步给发起方
        ScreenCastSender.pushControlStatus();
    }

    void onAccessibilityDisconnected() {
        resetLiveGestures();
        Context context = App.getInstance();
        if (controlEnabled && context != null) {
            controlEnabled = false;
            clearController();
            StreamManager.getScreen().setControlEnabled(false);
            cancelNotification(context);
        }
        ScreenCastSender.pushControlStatus();
    }

    /**
     * 解析网页发来的一整段手势。pointers 里每个元素是一根手指的完整轨迹，
     * 时间戳是相对手势起点的毫秒数。
     */
    /**
     * 解析网页触摸。新协议用 phase 字段区分 begin/move/end，单指拖动可实时续接；
     * 不带 phase 的是老的一次性完整手势，多指捏合仍走这条。
     *
     * @param peer 发这笔触摸的网页是谁，没开放控制时用它拼授权引导和"谁在控制"明细
     */
    public void handleTouch(JSONObject data, String peer) {
        if (data == null) {
            return;
        }
        // 判"此刻通不通"而不是"开关开没开"：服务被系统判死时开关仍是 true，
        // 那种情况下也要把用户带回设置页，而不是把触摸悄悄吃掉
        if (!isControlActive()) {
            onWebInputWithoutControl(peer);
            return;
        }
        retarget(peer, Device.WEB);
        String phase = data.getString("phase");
        if (phase == null || phase.isEmpty()) {
            handleLegacyTouch(data);
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // 老系统不支持续接，网页端会退回一次性发送，这里直接忽略流式包
            return;
        }
        handleLiveTouch(data, phase);
    }

    /**
     * 软件内投屏的触控：接收端是通过 V5 握手 + 用户在本机主动选择投屏才接进来的，
     * 不再走网页那套开关流程，但开关语义必须一致 —— 用户点过"停止控制"之后，
     * 只要服务还绑着就照样能注入手势，等于把通知撤了还在被控，所以这里
     * {@link #controlEnabled} 和服务连接状态两个都要判。
     */
    public void handleCastTouch(JSONObject data) {
        if (data == null || !controlEnabled || !isAccessibilityConnected()) {
            return;
        }
        String phase = data.getString("phase");
        if (phase == null || phase.isEmpty()) {
            handleLegacyTouch(data);
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        handleLiveTouch(data, phase);
    }

    /**
     * 网页鼠标滚轮：转成单指甩动注入。
     * <p>
     * 原先用双指平行滑动，理由是单指会选中内容。实测这个前提在竖向 pager 上站不住：
     * 抖音信息流对双指同向滑动完全不响应（系统侧 ScrollScenario 一条 scrollStart 都没有），
     * 而单指快速甩动是 fling 不是拖拽，列表/网页/地图都按滚动处理，不会触发选中。
     * </p>
     * <p>
     * 轨迹两端留出安全边距，光标贴边时整段平移而不是被截短，否则越靠屏幕边缘滚轮越没劲。
     * </p>
     *
     * @param data 含归一化的 x/y 与 dx/dy（dy 已由网页按视口高度折算过）
     * @param peer 滚这笔的网页是谁，和触摸共用同一份"谁在控制"信息
     */
    public void handleScroll(JSONObject data, String peer) {
        if (data == null) {
            return;
        }
        if (!isControlActive()) {
            onWebInputWithoutControl(peer);
            return;
        }
        retarget(peer, Device.WEB);
        float nx = clamp((float) data.getDoubleValue("x"));
        float ny = clamp((float) data.getDoubleValue("y"));
        // dx/dy 是有符号的位移，不能套 clamp()：向下滚是负的，夹到 0 就等于整条手势被丢掉
        float dx = (float) data.getDoubleValue("dx");
        float dy = (float) data.getDoubleValue("dy");
        if (dx == 0f && dy == 0f) {
            return;
        }
        boolean vertical = Math.abs(dy) >= Math.abs(dx);
        float edge = vertical ? SCROLL_EDGE_V : SCROLL_EDGE_H;
        float cross = vertical ? SCROLL_EDGE_H : SCROLL_EDGE_V;
        float travel = vertical ? dy : dx;
        float maxTravel = 1f - 2f * edge;
        if (Math.abs(travel) > maxTravel) {
            travel = Math.copySign(maxTravel, travel);
        }
        // 轨迹中点尽量跟着光标，但保证整段落在安全区里；起终点必须带符号，否则方向会被抹平
        float half = Math.abs(travel) * 0.5f;
        float mid = clampRange(vertical ? ny + dy * 0.5f : nx + dx * 0.5f, edge + half, 1f - edge - half);
        float alongFrom = mid - travel * 0.5f;
        float alongTo = mid + travel * 0.5f;
        float crossPos = clampRange(vertical ? nx : ny, cross, 1f - cross);
        float fromX = vertical ? crossPos : alongFrom;
        float toX = vertical ? crossPos : alongTo;
        float fromY = vertical ? alongFrom : crossPos;
        float toY = vertical ? alongTo : crossPos;

        int duration = (int) clampRange(Math.abs(travel) * 1000f / SCROLL_SPEED,
                SCROLL_MIN_MS, SCROLL_MAX_MS);
        JSONArray path = new JSONArray();
        path.add(point(fromX, fromY, 0));
        path.add(point((fromX + toX) / 2f, (fromY + toY) / 2f, duration / 2));
        path.add(point(toX, toY, duration));
        JSONObject stroke = new JSONObject();
        stroke.put("path", path);
        stroke.put("end", duration);
        JSONArray pointers = new JSONArray();
        pointers.add(stroke);
        JSONObject gesture = new JSONObject();
        gesture.put("pointers", pointers);
        handleLegacyTouch(gesture);
    }

    /** 区间裁剪，毫秒数一类的浮点量也用这个 */
    private static float clampRange(float value, float lo, float hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private JSONArray point(float x, float y, long t) {
        JSONArray array = new JSONArray();
        array.add(x);
        array.add(y);
        array.add(t);
        return array;
    }

    /**
     * 实时触摸：这里只做一件事——把点塞进队列。
     * 坐标换算、拖动判定、手势组装全在消费线程里做，别在收包线程上花时间。
     */
    private void handleLiveTouch(JSONObject data, String phase) {
        int[] screen = screenSize();
        float px = clamp((float) data.getDoubleValue("x")) * screen[0];
        float py = clamp((float) data.getDoubleValue("y")) * screen[1];

        long dt = data.getLongValue("dt");

        // 丢点自检：seq 是发送端每包自增的。TCP 不会乱序，所以缺口只可能来自
        // 发送端在系统派发前就丢掉，或者这里队列满丢最旧——两者用这个数就能分开。
        int seq = data.getIntValue("seq");
        if (seq > 0) {
            if (lastSeq >= 0 && seq > lastSeq + 1) {
                statSeqGap += seq - lastSeq - 1;
            }
            lastSeq = seq;
        }
        statRecv++;

        int id = data.getIntValue("id");
        if ("begin".equals(phase)) {
            offer(id, PHASE_BEGIN, px, py, 0L);
            ensureWorker();
            return;
        }

        // 一帧可能带好几个历史采样点（快速滑动时 2~4 个），按顺序全部入队：
        // 少一个点，圆就少一段弧。这里只负责照抄，不合并、不算时间戳
        JSONArray pts = data.getJSONArray("pts");
        if (pts != null) {
            for (int i = 0, n = pts.size(); i < n; i++) {
                JSONArray p = pts.getJSONArray(i);
                if (p == null || p.size() < 2) {
                    continue;
                }
                offer(id, PHASE_MOVE,
                        clamp((float) p.getDoubleValue(0)) * screen[0],
                        clamp((float) p.getDoubleValue(1)) * screen[1],
                        p.size() > 2 ? p.getLongValue(2) : dt);
            }
        }
        if ("move".equals(phase)) {
            offer(id, PHASE_MOVE, px, py, dt);
        } else {
            offer(id, PHASE_END, px, py, dt);
        }
        ensureWorker();
    }

    /**
     * 每秒把触摸链路的自检数据写一行到私有目录。
     * <p>被控机是 MIUI，应用 logcat 会被过滤，只能落文件再 su cat。</p>
     */
    private void statTick(int dur) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (statAt == 0) {
            statAt = now;
            return;
        }
        statSeg++;
        statDurSum += dur;
        if (now - statAt < 1000) {
            return;
        }
        long span = now - statAt;
        String line = "recv/s=" + (statRecv * 1000 / span)
                + " seg/s=" + (statSeg * 1000 / span)
                + " pts=" + statPts
                + " seqGap=" + statSeqGap
                + " idle=" + statIdle
                + " trim=" + statTrim
                + " noSlot=" + statNoSlot
                + " cancel=" + statCancel
                + " lag=" + (statLagCount > 0 ? statLagSum / statLagCount : 0)
                + " lagMax=" + statLagMax
                + " avgDur=" + (statSeg > 0 ? statDurSum / statSeg : 0);
        statAt = now;
        statRecv = 0;
        statPts = 0;
        statSeqGap = 0;
        statSeg = 0;
        statIdle = 0;
        statTrim = 0;
        statNoSlot = 0;
        statCancel = 0;
        statLagSum = 0L;
        statLagCount = 0;
        statLagMax = 0L;
        statDurSum = 0;
        try {
            java.io.File f = new java.io.File(App.getInstance().getFilesDir(), "touch_stat.log");
            if (f.length() > 48 * 1024) {
                // 只保留最近一段，别把用户存储写满
                f.delete();
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line + "\n");
            w.close();
        } catch (Exception ignored) {
        }
    }

    private void offer(int id, int phase, float x, float y, long dt) {
        TouchPoint p = new TouchPoint();
        p.id = id;
        p.phase = phase;
        p.x = x;
        p.y = y;
        p.dt = dt;
        p.localAt = android.os.SystemClock.elapsedRealtime();
        statPts++;
        synchronized (touchQueue) {
            if (touchQueue.size() >= TOUCH_QUEUE_MAX) {
                // 满了先丢最旧的 MOVE：起笔和抬手是状态变化，丢了会让某根手指
                // 一直停在按下状态或者干脆不出来
                TouchPoint victim = null;
                for (TouchPoint q : touchQueue) {
                    if (q.phase == PHASE_MOVE) {
                        victim = q;
                        break;
                    }
                }
                if (victim != null) {
                    touchQueue.remove(victim);
                } else {
                    touchQueue.pollFirst();
                }
            }
            touchQueue.addLast(p);
            touchQueue.notifyAll();
        }
        lastQueueX = x;
        lastQueueY = y;
        lastQueueDt = dt;
        // 入队即保证消费者在跑：调用方不用（也不该）关心线程什么时候起来
        ensureWorker();
    }

    /**
     * 一次把队列取空。
     *
     * <p>为什么不是一个点一个点取：一次 dispatch 里要放"当前所有按着的手指"，
     * 而每根手指的采样各自入队。如果每轮只取一个点，双指时队列的点就是采样量的两倍，
     * 消费速度（每段 30~60ms）根本追不上，积压后只能丢点——丢的是任意一根手指的点，
     * 于是两根手指互相干扰。改成每轮取空、按手指归并，消费速度就和手指数无关了。</p>
     *
     * <p>取空之后不在这里丢点：中间点都是轨迹的一部分，要不要丢由
     * {@link #trimAndMeasure} 按时间预算逐根手指决定，只裁最旧的，起笔和抬手永远保留。</p>
     *
     * @param block 手里没有手指按着时才能阻塞等，有手指按着必须尽快返回（空也要返回），
     *              否则一段播完到下一段之间会出现空档，系统会把链收掉（长按断触）
     */
    private List<TouchPoint> takeBatch(boolean block) throws InterruptedException {
        List<TouchPoint> out = new ArrayList<>(8);
        synchronized (touchQueue) {
            if (block) {
                while (touchQueue.isEmpty()) {
                    touchQueue.wait();
                }
            } else if (touchQueue.isEmpty()) {
                // 段与段之间的接缝。下一包通常只晚几毫秒，稍等一下就能接上，
                // 总比立刻补一段"手指不动"强：插进去的静止会稀释掉最近的速度样本。
                // 但这里不能等太久 —— 等的每一毫秒都是白攒的落后，所以只给 4ms。
                touchQueue.wait(4);
            }
            while (!touchQueue.isEmpty() && out.size() < TOUCH_QUEUE_MAX) {
                out.add(touchQueue.pollFirst());
            }
        }
        return out;
    }

    private void ensureWorker() {
        if (touchWorker != null) {
            return;
        }
        synchronized (this) {
            if (touchWorker != null) {
                return;
            }
            Thread t = new Thread(this::touchLoop, "lan-share-touch");
            t.setDaemon(true);
            touchWorker = t;
            t.start();
        }
    }

    /**
     * 消费线程：取点 -> 给所有按着的手指各画一段 -> 等播完 -> 再取。
     * 全程顺序执行，同一时刻只有一条手势在飞。
     * <p>
     * 多指不是"每根手指各发一条手势"：一个 {@link GestureDescription} 里可以放多条
     * stroke，系统把它们当成同时按下的多根手指。所以每段都把当前所有按着的手指一起提交，
     * 只提交其中一根会让其它手指的指针编号错位，表现出来就是手指瞬移。</p>
     */
    private void touchLoop() {
        Finger[] fingers = new Finger[MAX_FINGERS];
        for (int i = 0; i < MAX_FINGERS; i++) {
            fingers[i] = new Finger();
        }
        // 对端 pointerId → 本地手指槽位。pointerId 在同一次多指手势里是递增且不复用的
        // （抬起一根再按一根会拿到 3），直接拿它当数组下标会让后面的手指静默失效，
        // 表现出来就是"第三指没反应"。
        int[] slotId = new int[MAX_FINGERS];
        java.util.Arrays.fill(slotId, -1);
        int active = 0;

        while (true) {
            List<TouchPoint> batch;
            try {
                // 有手指按着时必须尽快返回（哪怕队列是空的）：一段播完要马上接下一段，
                // 中间空太久系统就会认为这条链已经结束，下一次 dispatch 变成
                // "取消旧手势 + 重新按下"，表现出来就是长按自己断触。
                batch = takeBatch(active == 0);
            } catch (InterruptedException e) {
                synchronized (this) {
                    touchWorker = null;
                }
                return;
            }
            ScreenControlService service = ScreenControlService.getInstance();
            if (service == null) {
                for (Finger f : fingers) {
                    f.reset();
                }
                java.util.Arrays.fill(slotId, -1);
                active = 0;
                continue;
            }

            if (batch.isEmpty()) {
                // 手指按着但这一轮没有新采样（按住不动时对端不产生 MOVE）。
                // 立刻补一段原地微漂手势把链接住，段长由每根手指自己按静止时长逐级加长。
                if (active > 0) {
                    dispatchSegment(service, fingers);
                }
                continue;
            }

            for (TouchPoint p : batch) {
                int slot = slotOf(slotId, p.id);
                if (p.phase == PHASE_BEGIN) {
                    if (slot < 0) {
                        slot = freeSlot(slotId, fingers);
                        if (slot < 0) {
                            statNoSlot++;   // 手指数超上限：整根忽略，不会错位到别的手指上
                            continue;
                        }
                        slotId[slot] = p.id;
                    }
                    Finger f = fingers[slot];
                    f.reset();
                    f.down = true;
                    f.x = p.x;
                    f.y = p.y;
                    f.downX = p.x;
                    f.downY = p.y;
                    f.prevDt = p.dt;
                    f.beginAtLocal = p.localAt;
                    f.lastPtDt = 0L;
                    continue;
                }
                if (slot < 0) {
                    continue;   // 没登记过的手指：begin 丢了或超出上限，孤立点不认
                }
                Finger f = fingers[slot];
                if (!f.down) {
                    continue;
                }
                // MOVE 和 END 一样照抄进本批轨迹：少一个点，圆就少一段弧。
                // END 点同样是轨迹的一部分，位移和时间都取真实的，
                // 系统算出来的抬手速度才等于手指最后那一段，不需要再乘系数去"补"。
                if (f.segPts.isEmpty()) {
                    f.roundStartDt = f.prevDt;
                }
                f.prevDt = p.dt;
                f.lastPtDt = p.dt;
                if (f.segPts.size() < 96) {
                    f.segPts.add(new float[]{p.x, p.y, (float) p.dt});
                }
                f.hasTarget = true;
                f.targetX = p.x;
                f.targetY = p.y;
                if (p.phase == PHASE_MOVE) {
                    if (!f.moved && Math.hypot(p.x - f.downX, p.y - f.downY) < DRAG_SLOP_PX) {
                        // 还在按下点附近抖，先当点击：这个点已经记进 segPts，
                        // 位移不足会在组 Path 时被 0.5px 阈值自然合并掉
                        f.segPts.remove(f.segPts.size() - 1);
                        f.hasTarget = false;
                        f.roundStartDt = f.prevDt;
                        continue;
                    }
                    f.moved = true;
                } else {
                    f.ending = true;
                    slotId[slot] = -1;   // 抬起之后这个 id 就还回去，下一笔手势重新分配
                }
            }

            active = activeCount(fingers);
            dispatchSegment(service, fingers);
            active = activeCount(fingers);
        }
    }

    /** 该 pointerId 当前占用的手指槽位，没占用返回 -1 */
    private static int slotOf(int[] slotId, int id) {
        for (int i = 0; i < slotId.length; i++) {
            if (slotId[i] == id) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 找一个空槽位：既没登记 pointerId，也没有还按着的手指。
     * <p>正在抬手（等下一段播完才抬）的那根不能占，否则新手指会把它的抬手段顶掉。</p>
     */
    private static int freeSlot(int[] slotId, Finger[] fingers) {
        for (int i = 0; i < slotId.length; i++) {
            if (slotId[i] < 0 && !fingers[i].down) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 按时间预算裁掉本批里最旧的采样点，并算出这一段该播多久。
     * <p>预算是 {@link #SEG_MAX_MS}（抬手用更短的 {@link #END_SEG_MAX_MS}）。裁掉旧点之后，
     * 链尾到第一个保留点之间的位移会被压进同一个窗口里播完 —— 等于让注入主动追上手指，
     * 落后被钉死在预算上，而不是每轮多攒一点越拖越钝。</p>
     * <p>时长从 {@code roundStartDt}（上一段结束的时刻）算起，接缝也算进播放时间，
     * 这样播出来的速度就是手指的真实速度，不会因为少算接缝而抢跑。</p>
     */
    private int trimAndMeasure(Finger f) {
        int cap = f.ending ? END_SEG_MAX_MS : SEG_MAX_MS;
        java.util.ArrayList<float[]> pts = f.segPts;
        int n = pts.size();
        float lastT = pts.get(n - 1)[2];
        int first = n - 1;
        while (first > 0 && lastT - pts.get(first - 1)[2] <= cap) {
            first--;
        }
        if (first > 0) {
            statTrim += first;
            pts.subList(0, first).clear();
        }
        long start = Math.min(f.roundStartDt, (long) pts.get(0)[2]);
        long span = (long) lastT - start;
        if (span < SEG_MIN_MS) {
            return SEG_MIN_MS;
        }
        return span > cap ? cap : (int) span;
    }

    private static int activeCount(Finger[] fingers) {
        int n = 0;
        for (Finger f : fingers) {
            if (f.down) {
                n++;
            }
        }
        return n;
    }

    /**
     * 提交一段手势：当前所有按着的手指各一条 stroke，放进同一个 GestureDescription。
     * <p>每条 stroke 都从自己那条链的链尾起笔（起点必须等于上一段终点，否则系统会判成新路径），
     * 没有新采样的手指原地微漂续一段，把链接下去。</p>
     * <p>每根手指的播放时长各自算（{@link #trimAndMeasure}），互不牵连：一根手指停住不动时
     * 不会把另一根正在滑的手指一起拖慢。</p>
     *
     * @return 这一段是否播完；false 表示链被系统取消，下一次会从当前位置重新按下
     */
    private boolean dispatchSegment(ScreenControlService service, Finger[] fingers) {
        // 有手指是这一帧才开始按下的（还没有父 stroke），它要在已有手指的链上
        // 插一条新 pointer。实测 40ms 的短段在这种"新旧混批"时会被系统整体取消
        // （5/5 稳定复现），所以这一帧所有 stroke 的下限都抬到保活段的长度。
        int minDur = SEG_MIN_MS;
        for (Finger f : fingers) {
            if (f.down && f.stroke == null) {
                minDur = KEEPALIVE_SEG_MS;
                break;
            }
        }
        int maxDur = minDur;
        GestureDescription.Builder builder = new GestureDescription.Builder();
        int strokes = 0;
        for (Finger f : fingers) {
            if (!f.down) {
                continue;
            }
            // 每条 stroke 必须有自己的 Path：StrokeDescription 持有的是引用不是拷贝
            Path path = new Path();
            path.moveTo(f.x, f.y);
            float tx = f.hasTarget ? f.targetX : f.x;
            float ty = f.hasTarget ? f.targetY : f.y;
            boolean slid = false;
            if (!f.segPts.isEmpty()) {
                // 这一批的全部采样点，按原顺序写进 Path。
                // 只留最后一个点等于把中间轨迹扔掉，"起点→终点"一条直线，画圆会变多边形。
                float px = f.x;
                float py = f.y;
                for (int k = 0, n = f.segPts.size(); k < n; k++) {
                    float[] q = f.segPts.get(k);
                    if (Math.hypot(q[0] - px, q[1] - py) < 0.5f) {
                        continue;   // 重复点会生成零位移事件，VelocityTracker 会降权
                    }
                    path.lineTo(q[0], q[1]);
                    px = q[0];
                    py = q[1];
                    slid = true;
                }
                if (slid) {
                    tx = px;
                    ty = py;
                }
                f.wander = 0f;
                f.idleDur = KEEPALIVE_SEG_MS;
            }
            // 本批一个点都没落进 Path（完全没采样，或采样全被 0.5px 去重吃掉）= 这一帧手指
            // 就是没动。零长度段系统不认，实测 ~9ms 就 onCancelled，链一断就变成抬手重按，
            // 长按计时器每 ~10ms 被清零，永远触发不了。所以必须补一点位移，但把它做成
            // 慢三角波（见 WANDER_BOUND_PX）并把段长逐级拉长，而不是原来的高频方波。
            int holdDur = f.idleDur;
            if (!slid) {
                float base = f.x - f.wander;   // 把上一段的微漂还回去，才是手指真正的目标点
                float step = f.wanderDir * WANDER_STEP_PX;
                if (Math.abs(f.wander + step) > WANDER_BOUND_PX) {
                    f.wanderDir = -f.wanderDir;
                    step = f.wanderDir * WANDER_STEP_PX;
                }
                f.wander += step;
                tx = base + f.wander;
                ty = f.y;
                f.idleDur = Math.min(IDLE_SEG_MAX_MS, holdDur * 2);
            }
            path.lineTo(tx, ty);

            // 播多久 = 这批点真实覆盖多久（再受时间预算裁剪）。不压缩、不拉长、
            // 不做任何速度补偿：时间轴和手指 1:1，才不会自己给自己制造延迟。
            int dur = f.segPts.isEmpty() ? holdDur : trimAndMeasure(f);
            // 这一段的起播时刻（近似 dispatch 发出的时刻）：注入侧速度曲线按它排时间轴
            long wall = android.os.SystemClock.elapsedRealtime();
            if (!f.segPts.isEmpty()) {
                // 落后量：本轮有真实新点时才成立（按住不动没有新内容，测出来的是静止时长）
                long lag = (wall - f.beginAtLocal) - f.lastPtDt;
                if (lag > 0) {
                    statLagSum += lag;
                    statLagCount++;
                    if (lag > statLagMax) {
                        statLagMax = lag;
                    }
                }
            }
            if (dur < minDur) {
                dur = minDur;   // 混批（有手指还没父 stroke）时短段会被系统整体取消
            }
            if (!f.hasTarget) {
                statIdle++;   // 这一段没有任何真实采样，只是原地把链接下去
            }
            if (dur > maxDur) {
                maxDur = dur;
            }
            boolean willContinue = !f.ending;
            GestureDescription.StrokeDescription stroke = null;
            if (f.stroke != null) {
                try {
                    stroke = f.stroke.continueStroke(path, 0, dur, willContinue);
                } catch (Exception e) {
                    stroke = null;   // 链被系统回收了，下面重开一条
                }
            }
            if (stroke == null) {
                try {
                    stroke = new GestureDescription.StrokeDescription(path, 0, dur, willContinue);
                } catch (Exception e) {
                    continue;
                }
            }
            builder.addStroke(stroke);
            f.nextStroke = stroke;
            f.nextX = tx;
            f.nextY = ty;
            strokes++;
        }

        if (strokes == 0) {
            for (Finger f : fingers) {
                f.hasTarget = false;
                f.ending = false;
                f.nextStroke = null;
                f.segPts.clear();
            }
            return true;
        }

        boolean ok;
        try {
            ok = dispatchAndWait(service, builder.build(), maxDur);
        } catch (Exception e) {
            ok = false;
        }
        statTick(maxDur);
        commitFingers(fingers, ok);
        return ok;
    }

    /**
     * 一段播完后推进每根手指的链尾状态。
     * <p>只有真正播完（ok）才把 nextStroke 认作当前链；失败说明系统已经取消这段，
     * 下一批要从新位置重新按下，所以把 stroke 置空。抬手的手指无论播成没有都要落地抬起，
     * 否则这根手指会一直按着，后面所有手势都被拖成"多指"。</p>
     */
    private void commitFingers(Finger[] fingers, boolean ok) {
        for (Finger f : fingers) {
            if (!f.down) {
                continue;
            }
            if (ok && f.nextStroke != null) {
                f.stroke = f.nextStroke;
                f.x = f.nextX;
                f.y = f.nextY;
            } else {
                f.stroke = null;   // 链断了，下一段从当前位置重新按下
            }
            if (f.ending) {
                f.down = false;
                f.stroke = null;
            }
            f.hasTarget = false;
            f.ending = false;
            f.nextStroke = null;
            f.segPts.clear();
        }
    }

    /** 发出去并等它播完；回调丢了也不能把消费线程卡死，所以带超时 */
    private boolean dispatchAndWait(ScreenControlService service,
                                    GestureDescription gesture, int duration) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] cancelled = new boolean[1];
        boolean ok;
        try {
            ok = service.dispatch(gesture, new AccessibilityService.GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gesture) {
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gesture) {
                    cancelled[0] = true;
                    latch.countDown();
                }
            }, gesture());
        } catch (Exception e) {
            return false;
        }
        if (!ok) {
            return false;
        }
        try {
            // 正常情况下 onCompleted/onCancelled 会在段尾准时唤醒，超时只是"回调丢了"的兜底。
            // 余量给到 80ms：回调真丢时，这段余量就是每轮的固定延迟，给 300ms 会让
            // 一条链每轮白等两三百毫秒，手感直接变成"拖不动"。
            latch.await(duration + 80L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (cancelled[0]) {
            statCancel++;
            // 被系统取消说明这条链已经作废（continueStroke 也续不上），
            // 必须让上层丢链重按，否则后续每一段都会往死链上续。
            // 按住不动时原地续段，正常情况下不会走到这里。
            return false;
        }
        return true;
    }

    /** 屏幕尺寸懒缓存（getRealScreenSize 每次都要走 WindowManager，没必要每帧都问） */
    private int[] screenSize() {
        long now = android.os.SystemClock.elapsedRealtime();
        int[] size = realScreen;
        if (size == null || size[0] <= 0 || size[1] <= 0 || now - realScreenAt > SCREEN_CACHE_TTL_MS) {
            size = App.getRealScreenSize();
            realScreen = size;
            realScreenAt = now;
        }
        return size;
    }

    /** 老协议：pointers 里每个元素是一根手指的完整轨迹，一次性 dispatch。 */
    @TargetApi(Build.VERSION_CODES.N)
    private void handleLegacyTouch(JSONObject data) {
        ScreenControlService service = ScreenControlService.getInstance();
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        JSONArray pointers = data.getJSONArray("pointers");
        if (pointers == null || pointers.isEmpty() || pointers.size() > MAX_POINTERS) {
            return;
        }
        int[] screen = App.getRealScreenSize();
        float screenWidth = screen[0];
        float screenHeight = screen[1];
        GestureDescription.Builder builder = new GestureDescription.Builder();
        int strokes = 0;
        for (int i = 0; i < pointers.size(); i++) {
            JSONObject pointer = pointers.getJSONObject(i);
            JSONArray path = pointer.getJSONArray("path");
            if (path == null || path.isEmpty() || path.size() > MAX_PATH_POINTS) {
                continue;
            }
            JSONArray first = path.getJSONArray(0);
            long start = first == null ? 0 : first.getLongValue(2);
            long end = pointer.getLongValue("end");
            long duration = end - start;
            if (duration < 1 || duration > MAX_DURATION_MS) {
                continue;
            }
            Path gesturePath = new Path();
            for (int j = 0; j < path.size(); j++) {
                JSONArray point = path.getJSONArray(j);
                if (point == null || point.size() < 2) {
                    continue;
                }
                float x = clamp((float) point.getDoubleValue(0)) * screenWidth;
                float y = clamp((float) point.getDoubleValue(1)) * screenHeight;
                if (j == 0) {
                    gesturePath.moveTo(x, y);
                } else {
                    gesturePath.lineTo(x, y);
                }
            }
            builder.addStroke(new GestureDescription.StrokeDescription(gesturePath, start, duration));
            strokes++;
        }
        if (strokes == 0) {
            return;
        }
        try {
            service.dispatch(builder.build(), null, mainHandler);
        } catch (Exception ignored) {
            // 非法手势（比如坐标越界）不能让控制链路崩掉
        }
    }

    /**
     * 系统按键：返回 / 主页 / 最近任务。
     */
    public void handleKey(String key) {
        if (!isControlActive()) {
            // 金刚键摸不动的理由和触摸是同一个，别只让触摸那条路有提示。
            // 按键帧没带对端信息，交给 onWebInputWithoutControl 里那份"最近的投屏页"兜底
            onWebInputWithoutControl(null);
            return;
        }
        ScreenControlService service = ScreenControlService.getInstance();
        if (service == null) {
            return;
        }
        int action;
        if ("back".equals(key)) {
            action = AccessibilityService.GLOBAL_ACTION_BACK;
        } else if ("home".equals(key)) {
            action = AccessibilityService.GLOBAL_ACTION_HOME;
        } else if ("recents".equals(key)) {
            action = AccessibilityService.GLOBAL_ACTION_RECENTS;
        } else {
            return;
        }
        try {
            service.performGlobal(action);
        } catch (Exception ignored) {
        }
    }

    private static float clamp(float value) {
        if (value < 0f) {
            return 0f;
        }
        return value > 1f ? 1f : value;
    }

    private void showNotification(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    App.getResString(R.string.screen_control_channel),
                    NotificationManager.IMPORTANCE_HIGH);
            manager.createNotificationChannel(channel);
        }
        Intent stop = new Intent(context, ScreenControlActivity.class);
        stop.setAction(ScreenControlActivity.ACTION_STOP);
        // 点通知正文看"是谁在控制"，"停止"这个动作留在按钮上，避免一点就掐断
        Intent detail = new Intent(context, ScreenControlActivity.class);
        detail.setAction(ScreenControlActivity.ACTION_DETAIL);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent stopIntent = PendingIntent.getActivity(context, NOTIFICATION_ID, stop, flags);
        PendingIntent detailIntent =
                PendingIntent.getActivity(context, NOTIFICATION_ID + 1, detail, flags);
        String body = App.getResString(R.string.screen_control_notification);
        if (!StringUtils.isEmpty(controllerLabel)) {
            body = context.getString(R.string.screen_control_notification_fmt, controllerLabel);
        }
        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(App.getResString(R.string.screen_control_active))
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(detailIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        App.getResString(R.string.stream_stop), stopIntent)
                .build();
        manager.notify(NOTIFICATION_ID, notification);
    }

    private void cancelNotification(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_ID);
        }
    }

    /**
     * 控制关闭/服务断开时把还按着的手指抬起来，别让远端一直停在按下状态。
     * 每根手指各塞一个抬手指令，没按着的那几根自然被忽略。
     */
    private void resetLiveGestures() {
        synchronized (touchQueue) {
            touchQueue.clear();
        }
        for (int i = 0; i < MAX_FINGERS; i++) {
            offer(i, PHASE_END, lastQueueX, lastQueueY, lastQueueDt);
        }
        ensureWorker();
    }

    /** 注入线程（懒创建）：主线程卡顿时不能让它吃掉续接窗口 */
    private Handler gesture() {
        if (gestureHandler == null) {
            synchronized (this) {
                if (gestureHandler == null) {
                    gestureThread = new HandlerThread("lan-share-gesture");
                    gestureThread.start();
                    gestureHandler = new Handler(gestureThread.getLooper());
                }
            }
        }
        return gestureHandler;
    }

    /** 软件内投屏结束时调用：抬起残留手指，不触碰网页那套控制开关。 */
    public void resetCastGestures() {
        resetLiveGestures();
    }

}
