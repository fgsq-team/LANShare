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
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.stream.H264Encoder;
import com.fgsqw.lanshare.stream.H264StreamDrainer;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.toast.T;

import java.io.IOException;
import java.util.Collections;

/**
 * 远程相机前台服务：Camera2 直接把预览画面送进 MediaCodec(H.264) 的输入 Surface，
 * 编码结果经 fMP4 封装后由 {@link StreamManager} 推送给网页端。
 *
 * @author fgsq
 * @version 1.0
 */
public class CameraCaptureService extends Service {

    private static final String ACTION_START = "com.fgsqw.lanshare.action.CAMERA_START";
    private static final String ACTION_STOP = "com.fgsqw.lanshare.action.CAMERA_STOP";
    private static final String EXTRA_FRONT = "front";

    private static final String CHANNEL_ID = "camera_cast_alert";
    private static final String LEGACY_CHANNEL_ID = "camera_cast";
    private static final int NOTIFICATION_ID = 0x5C80;

    private static final int MAX_LONG_SIDE = 1280;
    private static final int FPS = 20;

    private final StreamManager streamManager = StreamManager.getCamera();

    private CameraManager cameraManager;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private MediaCodec encoder;
    private Surface inputSurface;
    private H264StreamDrainer drainer;
    private Thread drainThread;

    private volatile boolean running;
    private boolean startedNotified;
    private boolean front;
    private int width;
    private int height;
    private int rotate;

    public static void start(Context context, boolean front) {
        Intent intent = new Intent(context, CameraCaptureService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_FRONT, front);
        startServiceCompat(context, intent);
    }

    public static void switchCamera(Context context, boolean front) {
        start(context, front);
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, CameraCaptureService.class);
        intent.setAction(ACTION_STOP);
        startServiceCompat(context, intent);
    }

    private static void startServiceCompat(Context context, Intent intent) {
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
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean front = intent.getBooleanExtra(EXTRA_FRONT, false);
        if (running) {
            if (front != this.front) {
                this.front = front;
                closeCapture(false);
                startOrFail();
            }
            return START_NOT_STICKY;
        }
        this.front = front;
        startedNotified = false;
        startOrFail();
        return START_NOT_STICKY;
    }

    private void startOrFail() {
        try {
            startCapture();
        } catch (Exception e) {
            streamManager.onCaptureError(e.getMessage());
            stopSelf();
        }
    }

    private void startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.camera_cast), NotificationManager.IMPORTANCE_HIGH);
            channel.setShowBadge(true);
            manager.createNotificationChannel(channel);
            // 旧版静默通道已不再使用，避免设置里出现重复条目
            if (manager.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
                manager.deleteNotificationChannel(LEGACY_CHANNEL_ID);
            }
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.camera_cast))
                .setContentText(getString(R.string.camera_cast_notification))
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
            try {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } catch (SecurityException e) {
                // Android 14 起缺少相机权限时不允许以 camera 类型进入前台
                streamManager.onCaptureError(getString(R.string.camera_permission_denied));
                stopSelf();
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private PendingIntent stopPendingIntent() {
        Intent stop = new Intent(this, CameraCaptureService.class).setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(this, NOTIFICATION_ID, stop, flags);
        }
        return PendingIntent.getService(this, NOTIFICATION_ID, stop, flags);
    }

    private void startCapture() throws IOException, CameraAccessException {
        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);
        if (cameraManager == null) {
            throw new IOException("camera service unavailable");
        }
        String cameraId = selectCameraId(front);
        if (cameraId == null) {
            throw new IOException("no camera found");
        }
        CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(cameraId);
        Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        rotate = orientation == null ? 0 : orientation;
        Size size = selectSize(characteristics);
        width = size.getWidth();
        height = size.getHeight();

        cameraThread = new HandlerThread("camera-codec");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        encoder = H264Encoder.create(width, height, FPS);
        inputSurface = encoder.createInputSurface();
        encoder.start();

        running = true;
        final H264StreamDrainer worker =
                new H264StreamDrainer(encoder, width, height, FPS, rotate, streamManager);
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
        }, "camera-drain");
        drainThread.start();

        openCamera(cameraId);
    }

    private String selectCameraId(boolean front) throws CameraAccessException {
        int wanted = front
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        String fallback = null;
        for (String id : cameraManager.getCameraIdList()) {
            Integer facing = cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == wanted) {
                return id;
            }
            if (fallback == null) {
                fallback = id;
            }
        }
        return fallback;
    }

    private Size selectSize(CameraCharacteristics characteristics) {
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(MediaCodec.class);
        if (sizes == null || sizes.length == 0) {
            sizes = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
        }
        Size best = null;
        Size smallest = null;
        if (sizes != null) {
            for (Size size : sizes) {
                if (size.getWidth() < 2 || size.getHeight() < 2
                        || (size.getWidth() & 1) != 0 || (size.getHeight() & 1) != 0) {
                    continue;
                }
                if (smallest == null || area(size) < area(smallest)) {
                    smallest = size;
                }
                if (Math.max(size.getWidth(), size.getHeight()) > MAX_LONG_SIDE) {
                    continue;
                }
                if (best == null || area(size) > area(best)) {
                    best = size;
                }
            }
        }
        if (best == null) {
            best = smallest;
        }
        return best != null ? best : new Size(1280, 720);
    }

    private static long area(Size size) {
        return (long) size.getWidth() * size.getHeight();
    }

    private void openCamera(String cameraId) throws IOException, CameraAccessException {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("camera permission denied");
        }
        cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice device) {
                cameraDevice = device;
                startSession();
            }

            @Override
            public void onDisconnected(CameraDevice device) {
                device.close();
                cameraDevice = null;
                stopSelf();
            }

            @Override
            public void onError(CameraDevice device, int error) {
                device.close();
                cameraDevice = null;
                streamManager.onCaptureError("camera error " + error);
                stopSelf();
            }
        }, cameraHandler);
    }

    private void startSession() {
        try {
            cameraDevice.createCaptureSession(Collections.singletonList(inputSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            captureSession = session;
                            try {
                                CaptureRequest.Builder builder =
                                        cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                builder.addTarget(inputSurface);
                                builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                                builder.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                session.setRepeatingRequest(builder.build(), null, cameraHandler);
                                if (!startedNotified) {
                                    startedNotified = true;
                                    T.s(R.string.camera_cast_started);
                                }
                            } catch (Exception e) {
                                streamManager.onCaptureError(e.getMessage());
                                stopSelf();
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            streamManager.onCaptureError("camera session configure failed");
                            stopSelf();
                        }
                    }, cameraHandler);
        } catch (CameraAccessException e) {
            streamManager.onCaptureError(e.getMessage());
            stopSelf();
        }
    }

    /**
     * 释放相机与编码器。切换摄像头时不需要通知网页端，网页端会按新的 session 重置播放器。
     */
    private void closeCapture(boolean notify) {
        running = false;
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
        if (captureSession != null) {
            try {
                captureSession.close();
            } catch (Exception ignored) {
            }
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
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
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
            cameraHandler = null;
        }
        if (notify) {
            streamManager.onCaptureStopped();
        }
    }

    @Override
    public void onDestroy() {
        closeCapture(true);
        super.onDestroy();
    }
}
