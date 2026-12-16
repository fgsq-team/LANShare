package com.fgsqw.lanshare.activity;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.dialog.InfoDialog;
import com.fgsqw.lanshare.utils.CastAuth;

/**
 * 被控方的同意/拒绝页：通知或隐身启动拉起的透明 Activity，
 * 用户选择后唤醒等待中的协议线程；无障碍授权在对方开始触摸时另行申请。
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenCastControlRequestActivity extends Activity {

    // 不走 BaseActivity，语言得自己接：见 LanguageUtils
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LanguageUtils.wrap(newBase));
    }


    private InfoDialog dialog;
    private boolean resolved;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String deviceName = namedDevice();
        // 对端没有稳定标识（老版本、手输 IP）时不记住，宁可下次再问一遍
        final String deviceKey = getIntent()
                .getStringExtra(ScreenCastControlRequest.EXTRA_DEVICE_KEY);

        // 本页主题是系统 Translucent，不套应用弹窗主题时文字和勾选框都会退回系统样式，
        // 和应用内其它确认弹窗对不上，所以整页（含标题、按钮、勾选行）统一走 AlertDialogTheme
        Context themed = new ContextThemeWrapper(this, R.style.AlertDialogTheme);
        InfoDialog d = new InfoDialog(themed);
        d.setTitle(getString(R.string.screen_cast_control_request_title));
        d.setText(getString(R.string.screen_cast_control_request_message, deviceName));
        d.setLeftButtonText(getString(R.string.screen_cast_control_request_reject));
        d.setRightButtonText(getString(R.string.screen_cast_control_request_accept));

        CheckBox remember = null;
        if (deviceKey != null && !deviceKey.isEmpty()) {
            // 勾选行复用应用内多选弹窗的通用行布局：整行可点、文字随主题、勾选框置左
            View row = LayoutInflater.from(themed)
                    .inflate(R.layout.info_dialog_list_item, new LinearLayout(themed), false);
            remember = row.findViewById(R.id.list_item_check);
            remember.setVisibility(View.VISIBLE);
            ((TextView) row.findViewById(R.id.list_item_text))
                    .setText(R.string.screen_cast_trust_this_device);
            final CheckBox box = remember;
            row.setOnClickListener(v -> box.toggle());
            d.setExtraView(row);
        }
        final CheckBox keep = remember;

        // 这里只决定“是否同意投屏并被控制”。无障碍服务在对方真正触摸时
        // 由本机的 TouchController 单独申请，不在同意页抢先跳系统设置。
        d.setOnClickListener(agree -> {
            if (agree && keep != null && keep.isChecked()) {
                CastAuth.trust(this, deviceKey, deviceName);
            }
            finishWith(agree);
        });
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

    private String namedDevice() {
        String deviceName = getIntent().getStringExtra(ScreenCastControlRequest.EXTRA_DEVICE_NAME);
        if (deviceName == null || deviceName.isEmpty()) {
            deviceName = getString(R.string.screen_cast_control_request_unknown_device);
        }
        return deviceName;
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
