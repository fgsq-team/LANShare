package com.fgsqw.lanshare.activity;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.utils.CastAuth;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 被控方的“同意/拒绝”确认：后台服务线程阻塞等待用户在透明确认页上做出选择。
 * <p>后台启动时 Activity 会被系统拦，用高优先级通知（fullScreenIntent）兜底，
 * 保证对方发起控制时本机一定能看到并处理请求。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class ScreenCastControlRequest {

    public static final String EXTRA_DEVICE_NAME = "cast_request_device_name";
    /** 对端设备的稳定标识（{@code Device.uniqueUUid}），同意时可凭它写入白名单 */
    public static final String EXTRA_DEVICE_KEY = "cast_request_device_key";
    private static final String CHANNEL_ID = "screen_cast_control_request";
    private static final int NOTIFICATION_ID = 0x5C82;
    /** 用户长时间不处理就按拒绝处理，避免对方一直卡在等待中 */
    private static final long TIMEOUT_SEC = 90L;

    private static volatile CountDownLatch latch;
    private static volatile boolean agreed;

    private ScreenCastControlRequest() {
    }

    /**
     * 在协议线程调用：弹确认页并等待用户选择，true=同意投屏并被控制。
     * <p>此前勾过「以后自动允许这台设备」的对端直接放行，不再打扰用户；授权在设置页
     * 可随时撤销，且带有效期，不会一次同意永久生效。</p>
     */
    public static boolean confirm(Context context, String deviceName, String deviceKey) {
        if (CastAuth.isTrusted(context, deviceKey)) {
            android.util.Log.d("CastControlRequest", "trusted device, skip consent");
            return true;
        }
        final CountDownLatch mine = new CountDownLatch(1);
        latch = mine;
        agreed = false;

        Intent intent = new Intent(context, ScreenCastControlRequestActivity.class);
        intent.putExtra(EXTRA_DEVICE_NAME, deviceName);
        intent.putExtra(EXTRA_DEVICE_KEY, deviceKey);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        postNotification(context, intent, deviceName);
        try {
            context.startActivity(intent);
        } catch (Throwable ignored) {
            // 后台启动受限时还有通知入口，不在这里判失败
        }

        try {
            mine.await(TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (latch == mine) {
                latch = null;
            }
        }
        return agreed;
    }

    /** 确认页按钮回调：唤醒等待中的协议线程 */
    public static void resolve(Context context, boolean agree) {
        agreed = agree;
        try {
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
        }
        CountDownLatch waiting = latch;
        if (waiting != null) {
            waiting.countDown();
        }
    }

    private static void postNotification(Context context, Intent intent, String deviceName) {
        try {
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                        context.getString(R.string.screen_cast_control_request_channel),
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(
                        context.getString(R.string.screen_cast_control_request_notification_text,
                                deviceName));
                manager.createNotificationChannel(channel);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(context, NOTIFICATION_ID, intent, flags);
            Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(context.getString(
                            R.string.screen_cast_control_request_notification_title))
                    .setContentText(context.getString(
                            R.string.screen_cast_control_request_notification_text, deviceName))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setContentIntent(pi)
                    .setFullScreenIntent(pi, true)
                    .setAutoCancel(true)
                    .setTimeoutAfter(300_000L)
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
        } catch (Throwable e) {
            android.util.Log.w("CastControlRequest", "notification failed: " + e);
        }
    }
}
