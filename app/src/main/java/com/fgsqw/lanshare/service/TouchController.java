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
import android.os.Looper;
import android.provider.Settings;
import android.annotation.TargetApi;

import androidx.core.app.NotificationCompat;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.activity.ScreenControlActivity;
import com.fgsqw.lanshare.stream.ScreenCastSender;
import com.fgsqw.lanshare.stream.StreamManager;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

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
    /** 软件内投屏反向控制的申请节流：一次手势会连发几十个 TOUCH 帧，不能反复弹确认页 */
    private volatile long lastCastRequestAt;
    private static final long CAST_REQUEST_INTERVAL_MS = 5_000L;
    /** 用户在确认页点过"允许"：跨会话记住，避免每轮投屏都重新开一次无障碍 */
    private static final String PREF_CAST_CONTROL_GRANTED = "cast_control_granted";
    /** 用户主动停止过远程控制：优先于授权标记，直到再次点"允许" */
    private static final String PREF_CAST_CONTROL_REVOKED = "cast_control_revoked";
    /** enabled_accessibility_services 里可能出现的两种组件名写法 */
    private static final String A11Y_SHORT = "com.fgsqw.lanshare/.service.ScreenControlService";
    private static final String A11Y_FULL =
            "com.fgsqw.lanshare/com.fgsqw.lanshare.service.ScreenControlService";

    // 实时手势：每根手指维护一条 stroke 链，按下保持、移动续接、抬手松开。
    // 同一时刻只允许一个 gesture 在飞行，避免系统拒绝续接。
    private static final int LIVE_MIN_MS = 16;
    private static final int LIVE_MAX_MS = 200;
    private static final int LIVE_TAP_MS = 60;
    private static final float LIVE_PX_PER_MS = 3f;
    private static final float DRAG_THRESHOLD_PX = 12f;

    private final Map<Integer, LiveFinger> liveFingers = new HashMap<>();
    private final Map<Integer, JSONObject> compatPointers = new HashMap<>();
    private boolean liveDispatching;

    private static final class LiveFinger {
        float downX;
        float downY;
        float lastX;
        float lastY;
        float targetX;
        float targetY;
        long t0;
        long lastT;
        boolean streaming;
        boolean finishing;
        boolean inFlight;
        boolean hasTarget;
        long targetSeq;
        boolean lifted;
        GestureDescription.StrokeDescription stroke;

        GestureDescription.StrokeDescription pendingStroke;
        float pendingX;
        float pendingY;
        long pendingSeq;
        boolean pendingLift;
    }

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
        StreamManager.getScreen().setControlEnabled(false);
        cancelNotification(context);
    }

    private void enableNow(Context context) {
        controlEnabled = true;
        StreamManager.getScreen().setControlEnabled(true);
        showNotification(context);
    }

    /**
     * 网页请求开启控制：拉起确认页，由用户决定是否授权。
     */
    public void requestEnable(Context context) {
        ensureListener();
        // 没在投屏就不接受控制，避免看不到画面却把手机操作暴露出去
        if (!StreamManager.getScreen().isCapturing()) {
            StreamManager.getScreen().setControlEnabled(false);
            return;
        }
        if (controlEnabled || (pendingEnable && ScreenControlService.isConnected())) {
            StreamManager.getScreen().setControlEnabled(controlEnabled);
            return;
        }
        // 上次跳了无障碍设置但没真正开启，这次重新走确认流程
        pendingEnable = false;
        Intent intent = new Intent(context, ScreenControlActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /**
     * 软件内投屏的反向控制申请：接收端一开始触摸画面就调用。
     * <p>网页端是用户在页面上主动点"开启控制"才走 {@link #requestEnable(Context)}；
     * 应用内观看页没有这个按钮，只能由第一个触摸帧触发。这里复用同一个确认页和
     * 无障碍设置流程，成功后 {@link #onAccessibilityConnected()} 会自动置位
     * {@code controlEnabled}，后续触摸就能被 {@link #handleCastTouch} 注入。</p>
     */
    public void requestCastControl(Context context) {
        if (controlEnabled || pendingEnable || context == null) {
            android.util.Log.d("TouchController", "cast control request skipped enabled="
                    + controlEnabled + " pending=" + pendingEnable
                    + " ctx=" + (context != null));
            return;
        }
        // 系统里已经开启过一次且用户授权过：直接恢复，不再弹确认页、不再甩设置页。
        // 服务尚未重绑时 handleCastTouch 会自然跳过几帧，onServiceConnected 到达即恢复。
        if (castControlGranted() && isSystemAccessibilityEnabled(context)) {
            enableNow(context);
            android.util.Log.d("TouchController",
                    "cast control auto resumed from system accessibility setting");
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastCastRequestAt < CAST_REQUEST_INTERVAL_MS) {
            android.util.Log.d("TouchController", "cast control request throttled");
            return;
        }
        lastCastRequestAt = now;
        ensureListener();
        // 只有软件内投屏会话的 TOUCH 帧会走到这里，此时投屏必然在进行中。
        // 不再依赖 StreamManager.isCapturing()：那是网页端 fMP4 状态机，
        // 与直连会话不是一回事，某些时序下它还没置位会让申请被静默吞掉。
        Intent intent = new Intent(context, ScreenControlActivity.class);
        intent.putExtra(ScreenControlActivity.EXTRA_CAST_CONTROL, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // 应用在前台时直接弹确认页，零额外步骤
        if (App.isForeground()) {
            try {
                context.startActivity(intent);
                android.util.Log.d("TouchController", "cast control request raised");
                return;
            } catch (Exception e) {
                android.util.Log.w("TouchController", "cast control request failed: " + e);
            }
        }
        // 发送端很可能在刷视频/看别的应用（本机不在前台）：Android 10+ 会直接吞掉
        // 后台 startActivity（BAL_BLOCK）。用高优先级通知兜底：亮屏弹 heads-up，
        // 并常驻通知栏供随时点进确认页。
        showCastRequestNotification(context, intent);
        try {
            context.startActivity(intent);
            android.util.Log.d("TouchController", "cast control request retried after notification");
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
            if (!isSystemAccessibilityEnabled(context)) {
                // 只有系统里确实没开，才需要去设置页；否则只是进程重启后服务还没重绑，
                // 等 onServiceConnected() 自动完成，不要把用户反复甩到系统设置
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
        StreamManager.getScreen().setControlEnabled(controlEnabled);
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
     */
    public void handleTouch(JSONObject data) {
        if (!controlEnabled || data == null) {
            return;
        }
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
     * 不再走网页那套开关，但仍要求无障碍服务已连接，否则注入无效。
     */
    public void handleCastTouch(JSONObject data) {
        if (data == null || !isAccessibilityConnected()) {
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

    /** 单指实时手势：按下先挂起，确认是拖动后再分段续接，抬手/点击各自收尾。 */
    @TargetApi(Build.VERSION_CODES.O)
    private void handleLiveTouch(JSONObject data, String phase) {
        ScreenControlService service = ScreenControlService.getInstance();
        if (service == null) {
            return;
        }
        int[] screen = App.getRealScreenSize();
        int id = data.getIntValue("id");
        float px = clamp((float) data.getDoubleValue("x")) * screen[0];
        float py = clamp((float) data.getDoubleValue("y")) * screen[1];
        long t = data.getLongValue("t");

        if ("begin".equals(phase)) {
            LiveFinger finger = new LiveFinger();
            finger.downX = finger.lastX = finger.targetX = px;
            finger.downY = finger.lastY = finger.targetY = py;
            finger.t0 = t;
            finger.lastT = t;
            liveFingers.put(id, finger);
            return;
        }

        LiveFinger finger = liveFingers.get(id);
        if (finger == null) {
            return;
        }
        if ("move".equals(phase)) {
            finger.targetX = px;
            finger.targetY = py;
            finger.lastT = t;
            float dist = (float) Math.hypot(px - finger.downX, py - finger.downY);
            if (!finger.streaming && dist >= DRAG_THRESHOLD_PX) {
                // 判定为拖动：立刻注入第一段，之后边移动边续接
                finger.streaming = true;
                dispatchLiveSegment(service, id, finger, false);
            } else if (finger.streaming) {
                pumpLive(service);
            }
        } else if ("end".equals(phase)) {
            finger.targetX = px;
            finger.targetY = py;
            if (!finger.streaming) {
                // 纯点击/长按/小幅移动：和原来一样一次性发，保证响应最快
                liveFingers.remove(id);
                dispatchLegacyTap(service, finger, t);
            } else {
                finger.finishing = true;
                pumpLive(service);
            }
        } else if ("cancel".equals(phase)) {
            liveFingers.remove(id);
            if (finger.streaming && !finger.lifted) {
                finishSegment(service, id, finger, finger.lastX, finger.lastY, false);
            }
        }
    }

    /** 有手势在飞时只更新目标点，等回调后再发下一段，避免同一根手指出现两段并存。 */
    @TargetApi(Build.VERSION_CODES.O)
    private void pumpLive(ScreenControlService service) {
        if (liveDispatching) {
            return;
        }
        for (Map.Entry<Integer, LiveFinger> entry : liveFingers.entrySet()) {
            LiveFinger finger = entry.getValue();
            if (!finger.streaming || finger.inFlight || finger.lifted) {
                continue;
            }
            boolean last = finger.finishing;
            float dx = finger.targetX - finger.lastX;
            float dy = finger.targetY - finger.lastY;
            if (!last && Math.hypot(dx, dy) < 0.5f) {
                continue;
            }
            dispatchLiveSegment(service, entry.getKey(), finger, last);
            return;
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private void dispatchLiveSegment(ScreenControlService service, final int id,
                                     final LiveFinger finger, final boolean last) {
        Path path = new Path();
        path.moveTo(finger.lastX, finger.lastY);
        if (finger.targetX != finger.lastX || finger.targetY != finger.lastY) {
            path.lineTo(finger.targetX, finger.targetY);
        }
        float dist = (float) Math.hypot(finger.targetX - finger.lastX,
                finger.targetY - finger.lastY);
        int duration = Math.max(LIVE_MIN_MS,
                Math.min(LIVE_MAX_MS, (int) (dist / LIVE_PX_PER_MS)));
        GestureDescription.StrokeDescription stroke;
        try {
            if (finger.stroke == null) {
                stroke = new GestureDescription.StrokeDescription(path, 0, duration, true);
            } else {
                stroke = finger.stroke.continueStroke(path, 0, duration, !last);
            }
        } catch (Exception ignored) {
            return;
        }
        // 关键：把本次 stroke 存成新的链尾，下一段才能从它的终点继续
        finger.stroke = stroke;
        finger.inFlight = true;
        finger.pendingX = finger.targetX;
        finger.pendingY = finger.targetY;
        finger.pendingSeq = ++finger.targetSeq;
        finger.pendingLift = last;
        liveDispatching = true;
        boolean ok;
        try {
            ok = service.dispatch(new GestureDescription.Builder().addStroke(stroke).build(),
                    new AccessibilityService.GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription gesture) {
                            onSegmentDone(id);
                        }

                        @Override
                        public void onCancelled(GestureDescription gesture) {
                            onSegmentDone(id);
                        }
                    }, mainHandler);
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            onSegmentDone(id);
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private void onSegmentDone(int id) {
        liveDispatching = false;
        LiveFinger finger = liveFingers.get(id);
        if (finger == null || !finger.inFlight) {
            return;
        }
        finger.inFlight = false;
        finger.lastX = finger.pendingX;
        finger.lastY = finger.pendingY;
        // 回调期间目标又变了，保留最新目标等下一轮；否则清除避免重复发送
        if (finger.pendingSeq == finger.targetSeq) {
            finger.hasTarget = false;
        }
        if (finger.pendingLift) {
            finger.lifted = true;
            liveFingers.remove(id);
        }
        ScreenControlService service = ScreenControlService.getInstance();
        if (service != null) {
            pumpLive(service);
        }
    }

    /** 流式手势收尾失败时的兜底：直接抬手，不让手指卡在按下状态。 */
    @TargetApi(Build.VERSION_CODES.O)
    private void finishSegment(ScreenControlService service, int id,
                               LiveFinger finger, float x, float y, boolean continueFlag) {
        if (finger.stroke == null) {
            return;
        }
        try {
            Path path = new Path();
            path.moveTo(finger.lastX, finger.lastY);
            if (x != finger.lastX || y != finger.lastY) {
                path.lineTo(x, y);
            }
            GestureDescription.StrokeDescription stroke =
                    finger.stroke.continueStroke(path, 0, LIVE_MIN_MS, continueFlag);
            service.dispatch(new GestureDescription.Builder().addStroke(stroke).build(),
                    null, mainHandler);
            finger.lifted = true;
        } catch (Exception ignored) {
        }
    }

    /** 点击/长按：一次性注入完整手势，和旧实现一致。 */
    @TargetApi(Build.VERSION_CODES.N)
    private void dispatchLegacyTap(ScreenControlService service, LiveFinger finger, long endT) {
        Path path = new Path();
        path.moveTo(finger.downX, finger.downY);
        if (finger.targetX != finger.downX || finger.targetY != finger.downY) {
            path.lineTo(finger.targetX, finger.targetY);
        }
        long duration = Math.max(1, Math.min(MAX_DURATION_MS, endT - finger.t0));
        try {
            service.dispatch(new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                    .build(), null, mainHandler);
        } catch (Exception ignored) {
        }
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
        if (!controlEnabled) {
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
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(context, NOTIFICATION_ID, stop, flags);
        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(App.getResString(R.string.screen_control_active))
                .setContentText(App.getResString(R.string.screen_control_notification))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        App.getResString(R.string.stream_stop), pendingIntent)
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

    /** 控制关闭/服务断开时收掉所有未抬起的流式手指，避免屏幕一直处于按下状态。 */
    @TargetApi(Build.VERSION_CODES.O)
    private void resetLiveGestures() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !liveFingers.isEmpty()) {
            ScreenControlService service = ScreenControlService.getInstance();
            if (service != null) {
                for (Map.Entry<Integer, LiveFinger> entry : liveFingers.entrySet()) {
                    LiveFinger finger = entry.getValue();
                    if (finger.stroke == null || finger.lifted) {
                        continue;
                    }
                    finishSegment(service, entry.getKey(), finger,
                            finger.lastX, finger.lastY, false);
                }
            }
        }
        liveFingers.clear();
        liveDispatching = false;
    }

    /** 软件内投屏结束时调用：抬起残留手指，不触碰网页那套控制开关。 */
    public void resetCastGestures() {
        resetLiveGestures();
    }
}
