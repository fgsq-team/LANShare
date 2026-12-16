package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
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
    /** 点常驻通知正文：展开"是哪台设备在控制本机"，停止动作仍留在通知按钮和这个弹窗里二次确认 */
    public static final String ACTION_DETAIL = "com.fgsqw.lanshare.action.SCREEN_CONTROL_DETAIL";
    /** true 表示申请来自软件内投屏的反向控制（另一台设备），而非网页端 */
    public static final String EXTRA_CAST_CONTROL = "cast_control";
    /** true 表示系统无障碍开关是开着的、服务却没绑上，文案要改成"重新开关一次" */
    public static final String EXTRA_A11Y_STALLED = "a11y_stalled";

    private InfoDialog dialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TouchController.cancelCastRequest(this);
        String action = getIntent().getAction();
        if (ACTION_STOP.equals(action)) {
            showStopDialog();
        } else if (ACTION_DETAIL.equals(action)) {
            showDetailDialog();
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
        // 只看"现在能不能注入"：授权状态位可能在服务被系统判死之后仍然留着 true，
        // 拿它当出口条件会让确认页直接 finish，用户什么都看不见。
        if (TouchController.get().isControlActive()) {
            finish();
            return;
        }
        boolean castControl = getIntent().getBooleanExtra(EXTRA_CAST_CONTROL, false);
        boolean stalled = getIntent().getBooleanExtra(EXTRA_A11Y_STALLED, false);
        InfoDialog d = new InfoDialog(this);
        d.setTitle(getString(stalled ? R.string.screen_control_stalled_title
                : castControl ? R.string.screen_control_cast_request_title
                        : R.string.screen_control_request_title));
        d.setText(getString(stalled ? R.string.screen_control_stalled_message
                : castControl ? R.string.screen_control_cast_request_message
                        : R.string.screen_control_request_message));
        d.setLeftButtonText(getString(R.string.cancel));
        d.setRightButtonText(getString(R.string.screen_control_allow));
        d.setOnClickListener(agree -> {
            if (agree) {
                TouchController.get().confirmEnable(this);
                if (stalled) {
                    T.s(R.string.screen_control_reopen_guide);
                } else if (!TouchController.get().isAccessibilityReady()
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

    /** 点通知或主界面横幅展开的"谁在用本机"：通道、对端、状态、时长，控制中再给一条停止入口 */
    private void showDetailDialog() {
        boolean controlling = TouchController.get().isControlActive();
        String detail = TouchController.get().controlDetail(this);
        InfoDialog d = new InfoDialog(this);
        d.setTitle(getString(R.string.screen_control_detail_title));
        d.setText(detail == null ? getString(R.string.screen_control_detail_none) : detail);
        d.setLeftButtonText(getString(R.string.close));
        if (controlling) {
            d.setRightButtonText(getString(R.string.screen_control_detail_stop));
            d.setOnClickListener(agree -> {
                if (agree) {
                    // 不在这儿直接 disable：停止会把跨会话授权一并撤销，得走原来那个二次确认
                    Intent next = new Intent(this, ScreenControlActivity.class);
                    next.setAction(ACTION_STOP);
                    next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(next);
                }
            });
        } else {
            // 只在看、没开放控制：这里没有可停的东西。空串 = 只留一个"关闭"，
            // 别兜底出一颗点了没动作的"确定"
            d.setRightButtonText("");
        }
        bindDismiss(d);
    }

    /** 弹窗关闭（含按钮、返回键、点外部）后收掉透明 Activity */
    private void bindDismiss(InfoDialog d) {
        d.setOnDismissListener(di -> finish());
        d.show();
        dialog = d;
    }
}
