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
import android.annotation.TargetApi;

import androidx.core.app.NotificationCompat;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.activity.ScreenControlActivity;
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

    private static final int MAX_POINTERS = 5;
    private static final int MAX_PATH_POINTS = 256;
    private static final long MAX_DURATION_MS = 10_000L;

    private static final TouchController INSTANCE = new TouchController();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean controlEnabled;
    private volatile boolean pendingEnable;
    private volatile boolean listenerRegistered;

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
                disable(context);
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

    public boolean isAccessibilityConnected() {
        return ScreenControlService.isConnected();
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

    public void disable(Context context) {
        pendingEnable = false;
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
        if (!ScreenControlService.isConnected()) {
            pendingEnable = true;
            Intent intent = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return;
        }
        controlEnabled = true;
        StreamManager.getScreen().setControlEnabled(true);
        showNotification(context);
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
        if (pendingEnable && !controlEnabled) {
            pendingEnable = false;
            controlEnabled = true;
            StreamManager.getScreen().setControlEnabled(true);
            showNotification(context);
        } else if (!controlEnabled) {
            StreamManager.getScreen().setControlEnabled(false);
        }
    }

    void onAccessibilityDisconnected() {
        resetLiveGestures();
        Context context = App.getInstance();
        if (controlEnabled && context != null) {
            controlEnabled = false;
            StreamManager.getScreen().setControlEnabled(false);
            cancelNotification(context);
        }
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
}
