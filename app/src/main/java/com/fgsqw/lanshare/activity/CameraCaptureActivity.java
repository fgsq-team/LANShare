package com.fgsqw.lanshare.activity;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import androidx.core.content.ContextCompat;

import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.service.CameraCaptureService;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.toast.T;

/**
 * 相机授权页：Android 6 以上必须由用户先授予相机权限，服务才能打开相机。
 *
 * @author fgsq
 * @version 1.0
 */
public class CameraCaptureActivity extends Activity {

    // 不走 BaseActivity，语言得自己接：见 LanguageUtils
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LanguageUtils.wrap(newBase));
    }


    private static final int REQUEST_CODE = 0x5C81;
    private static final String EXTRA_FRONT = "front";

    public static void start(Context context, boolean front) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            StreamManager.getCamera().onCaptureError(App.getResString(R.string.camera_unsupported));
            return;
        }
        Intent intent = new Intent(context, CameraCaptureActivity.class);
        intent.putExtra(EXTRA_FRONT, front);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            startService();
            finish();
            return;
        }
        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CODE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CODE && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startService();
        } else {
            StreamManager.getCamera().onCaptureError(App.getResString(R.string.camera_permission_denied));
            T.s(R.string.camera_permission_denied);
        }
        finish();
    }

    private void startService() {
        CameraCaptureService.start(this, getIntent().getBooleanExtra(EXTRA_FRONT, false));
    }
}
