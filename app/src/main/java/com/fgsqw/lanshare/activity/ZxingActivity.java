package com.fgsqw.lanshare.activity;

import android.content.pm.PackageManager;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ImageView;

import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseActivity;
import com.journeyapps.barcodescanner.CaptureManager;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;

public class ZxingActivity extends BaseActivity implements View.OnClickListener {

    private DecoratedBarcodeView decoratedBarcodeView;
    private CaptureManager captureManager;
    private ImageView torchView;
    private boolean torchOn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        useDarkStatusBar();
        setContentView(R.layout.activity_qr);
        decoratedBarcodeView = findViewById(R.id.decorated);
        bind(R.id.scan_back).setOnClickListener(this);
        torchView = bind(R.id.scan_torch);
        torchView.setOnClickListener(this);
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            torchView.setVisibility(View.GONE);
        }
        captureManager = new CaptureManager(this, decoratedBarcodeView);
        captureManager.initializeFromIntent(getIntent(), savedInstanceState);
        captureManager.decode();
    }

    /** 主题把状态栏设成浅底深字，压在黑色相机预览上等于看不见 */
    private void useDarkStatusBar() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(Color.BLACK);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    @Override
    public void onClick(View v) {
        if (v.getId() == R.id.scan_back) {
            finish();
        } else if (v.getId() == R.id.scan_torch) {
            torchOn = !torchOn;
            if (torchOn) {
                decoratedBarcodeView.setTorchOn();
            } else {
                decoratedBarcodeView.setTorchOff();
            }
            showTorchState();
        }
    }

    private void showTorchState() {
        torchView.setImageResource(torchOn ? R.drawable.ic_flash_on : R.drawable.ic_flash_off);
        int tint = ContextCompat.getColor(this, torchOn ? R.color.scanTorchOn : R.color.scanOverlayText);
        ImageViewCompat.setImageTintList(torchView, ColorStateList.valueOf(tint));
    }

    @Override
    public void onSaveInstanceState(Bundle outState, PersistableBundle outPersistentState) {
        super.onSaveInstanceState(outState, outPersistentState);
        captureManager.onSaveInstanceState(outState);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return decoratedBarcodeView.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        captureManager.onPause();
        // 相机随 onPause 释放，闪光灯跟着熄灭，回来时图标要和真实状态一致
        torchOn = false;
        showTorchState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        captureManager.onResume();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        captureManager.onDestroy();
    }
}
