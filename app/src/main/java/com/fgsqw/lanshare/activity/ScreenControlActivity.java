package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.service.TouchController;
import com.fgsqw.lanshare.toast.T;

/**
 * 网页远程控制的确认页。透明 Activity，只弹一个对话框：
 * 开启时说明风险并引导用户开启无障碍服务，停止时二次确认。
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenControlActivity extends Activity {

    public static final String ACTION_STOP = "com.fgsqw.lanshare.action.SCREEN_CONTROL_STOP";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (ACTION_STOP.equals(getIntent().getAction())) {
            showStopDialog();
        } else {
            showEnableDialog();
        }
    }

    private void showEnableDialog() {
        if (TouchController.get().isControlEnabled()) {
            finish();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.screen_control_request_title)
                .setMessage(R.string.screen_control_request_message)
                .setPositiveButton(R.string.screen_control_allow, (dialog, which) -> {
                    TouchController.get().confirmEnable(this);
                    if (!TouchController.get().isAccessibilityConnected()
                            && !TouchController.get().isControlEnabled()) {
                        T.s(R.string.screen_control_guide);
                    }
                    finish();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> {
                    TouchController.get().cancelRequest();
                    finish();
                })
                .setOnCancelListener(dialog -> {
                    TouchController.get().cancelRequest();
                    finish();
                })
                .show();
    }

    private void showStopDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.screen_control_stop_title)
                .setMessage(R.string.screen_control_stop_message)
                .setPositiveButton(R.string.stream_stop, (dialog, which) -> {
                    TouchController.get().disable(this);
                    finish();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish())
                .show();
    }

}
