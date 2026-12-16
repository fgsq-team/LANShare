package com.fgsqw.lanshare.activity;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.service.ScreenCaptureService;
import com.fgsqw.lanshare.toast.T;

/**
 * 投屏授权页：每次投屏都必须由用户在系统界面上手动确认，无法静默启动。
 * 顺手申请录音权限（用于系统内录），拒绝也不影响无声投屏。
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenCaptureActivity extends Activity {

    // 不走 BaseActivity，语言得自己接：见 LanguageUtils
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LanguageUtils.wrap(newBase));
    }


    private static final int REQUEST_CODE = 0x5C7E;
    private static final int REQUEST_AUDIO_PERMISSION = 0x5C7D;
    private static final String EXTRA_CAST = "screen_cast_to_device";

    public static void start(Context context) {
        start(context, false);
    }

    /**
     * @param castToDevice true 表示软件内投屏（V5 直连另一台设备），仅影响提示文案
     */
    public static void start(Context context, boolean castToDevice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            StreamManager.getScreen().onCaptureError(
                    App.getResString(R.string.screen_cast_unsupported));
            return;
        }
        Intent intent = new Intent(context, ScreenCaptureActivity.class);
        intent.putExtra(EXTRA_CAST, castToDevice);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private boolean castToDevice;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        castToDevice = getIntent().getBooleanExtra(EXTRA_CAST, false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                    REQUEST_AUDIO_PERMISSION);
            return;
        }
        requestProjection();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_AUDIO_PERMISSION) {
            requestProjection();
        }
    }

    private void requestProjection() {
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            StreamManager.getScreen().onCaptureError(
                    App.getResString(R.string.screen_cast_unsupported));
            finish();
            return;
        }
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE && resultCode == RESULT_OK && data != null) {
            // 软件内投屏走 V5 直连 + 原生硬解：对端不经过 MSE，给原始分辨率和高帧率
            ScreenCaptureService.start(this, resultCode, data, castToDevice);
        } else {
            StreamManager.getScreen().onCaptureError(
                    App.getResString(R.string.screen_cast_denied));
            T.s(R.string.screen_cast_denied);
        }
        finish();
    }
}
