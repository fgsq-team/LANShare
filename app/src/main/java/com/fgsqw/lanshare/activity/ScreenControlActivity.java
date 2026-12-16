package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;

import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.dialog.InfoDialog;
import com.fgsqw.lanshare.service.TouchController;
import com.fgsqw.lanshare.toast.T;

/**
 * 远程控制的确认页。透明 Activity，只弹一个应用内自定义弹窗：
 * 开启时说明风险并引导用户开启无障碍服务，停止时二次确认。
 * <p>不用系统 {@code AlertDialog}，统一走 {@link InfoDialog}（应用自定义布局 +
 * AlertDialogTheme），视觉与其它页面的弹窗一致。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenControlActivity extends Activity {

    // 不走 BaseActivity，语言得自己接：见 LanguageUtils
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LanguageUtils.wrap(newBase));
    }


    public static final String ACTION_STOP = "com.fgsqw.lanshare.action.SCREEN_CONTROL_STOP";
    /** true 表示申请来自软件内投屏的反向控制（另一台设备），而非网页端 */
    public static final String EXTRA_CAST_CONTROL = "cast_control";

    private InfoDialog dialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TouchController.cancelCastRequest(this);
        if (ACTION_STOP.equals(getIntent().getAction())) {
            showStopDialog();
        } else {
            showEnableDialog();
        }
    }

    @Override
    protected void onDestroy() {
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
        dialog = null;
        super.onDestroy();
    }

    private void showEnableDialog() {
        if (TouchController.get().isControlEnabled()) {
            finish();
            return;
        }
        boolean castControl = getIntent().getBooleanExtra(EXTRA_CAST_CONTROL, false);
        InfoDialog d = new InfoDialog(this);
        d.setTitle(getString(castControl ? R.string.screen_control_cast_request_title
                : R.string.screen_control_request_title));
        d.setText(getString(castControl ? R.string.screen_control_cast_request_message
                : R.string.screen_control_request_message));
        d.setLeftButtonText(getString(R.string.cancel));
        d.setRightButtonText(getString(R.string.screen_control_allow));
        d.setOnClickListener(agree -> {
            if (agree) {
                TouchController.get().confirmEnable(this);
                if (!TouchController.get().isAccessibilityReady()
                        && !TouchController.get().isControlEnabled()) {
                    T.s(R.string.screen_control_guide);
                }
            } else {
                TouchController.get().cancelRequest();
            }
        });
        // 点返回键 / 点弹窗外等同于"取消"
        d.setOnCancelListener(di -> TouchController.get().cancelRequest());
        bindDismiss(d);
    }

    private void showStopDialog() {
        InfoDialog d = new InfoDialog(this);
        d.setTitle(getString(R.string.screen_control_stop_title));
        d.setText(getString(R.string.screen_control_stop_message));
        d.setLeftButtonText(getString(R.string.cancel));
        d.setRightButtonText(getString(R.string.stream_stop));
        d.setOnClickListener(agree -> {
            if (agree) {
                TouchController.get().disable(this);
            }
        });
        bindDismiss(d);
    }

    /** 弹窗关闭（含按钮、返回键、点外部）后收掉透明 Activity */
    private void bindDismiss(InfoDialog d) {
        d.setOnDismissListener(di -> finish());
        d.show();
        dialog = d;
    }
}
