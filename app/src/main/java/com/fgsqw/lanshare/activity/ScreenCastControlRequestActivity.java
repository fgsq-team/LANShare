package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.os.Bundle;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.dialog.InfoDialog;

/**
 * 被控方的同意/拒绝页：通知或隐身启动拉起的透明 Activity，
 * 用户选择后唤醒等待中的协议线程；无障碍授权在对方开始触摸时另行申请。
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenCastControlRequestActivity extends Activity {

    private InfoDialog dialog;
    private boolean resolved;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String deviceName = getIntent().getStringExtra(ScreenCastControlRequest.EXTRA_DEVICE_NAME);
        if (deviceName == null || deviceName.isEmpty()) {
            deviceName = getString(R.string.screen_cast_control_request_unknown_device);
        }

        InfoDialog d = new InfoDialog(this);
        d.setTitle(getString(R.string.screen_cast_control_request_title));
        d.setText(getString(R.string.screen_cast_control_request_message, deviceName));
        d.setLeftButtonText(getString(R.string.screen_cast_control_request_reject));
        d.setRightButtonText(getString(R.string.screen_cast_control_request_accept));
        // 这里只决定“是否同意投屏并被控制”。无障碍服务在对方真正触摸时
        // 由本机的 TouchController 单独申请，不在同意页抢先跳系统设置。
        d.setOnClickListener(agree -> finishWith(agree));
        d.setOnCancelListener(di -> finishWith(false));
        d.setOnDismissListener(di -> {
            if (!resolved) {
                finishWith(false);
            }
            finish();
        });
        d.show();
        dialog = d;
    }

    private void finishWith(boolean agree) {
        if (resolved) {
            return;
        }
        resolved = true;
        ScreenCastControlRequest.resolve(this, agree);
    }

    @Override
    protected void onDestroy() {
        finishWith(false);
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
        dialog = null;
        super.onDestroy();
    }
}
