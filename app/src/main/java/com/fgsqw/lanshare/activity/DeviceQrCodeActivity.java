package com.fgsqw.lanshare.activity;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.Nullable;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseActivity;
import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.pojo.network.NetInfo;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.QrCodeUtils;
import com.fgsqw.lanshare.utils.ThreadUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class DeviceQrCodeActivity extends BaseActivity implements CompoundButton.OnCheckedChangeListener {

    /** 配对成功后由 TcpServerManager 置位，这个页面自己关掉 */
    public static volatile boolean exitFlag = false;
    private TextView tvIpAddress;
    private ImageView qrCode;
    private CheckBox qrIpv6;
    /** 二维码里编码的完整内容，长按复制用它，比只复制 IP 有用 */
    private String payload;
    private volatile boolean stopped;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_device_qrcode);
        TextView title = bind(R.id.page_toolbar_title);
        title.setText(R.string.web_qr_code);
        bind(R.id.page_toolbar_back).setOnClickListener(v -> finish());
        qrCode = bind(R.id.qr_code);
        tvIpAddress = bind(R.id.qr_tv_ip_address);
        qrIpv6 = bind(R.id.qr_ipv6);
        qrIpv6.setOnCheckedChangeListener(this);
        qrCode.setOnLongClickListener(v -> {
            copy(payload);
            return true;
        });
        tvIpAddress.setOnLongClickListener(v -> {
            copy(tvIpAddress.getText().toString());
            return true;
        });
        exitFlag = false;
        updateQrCode(false);
        ThreadUtils.runThread(() -> {
            while (!exitFlag && !stopped) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            if (exitFlag && !stopped) {
                runOnUiThread(this::finish);
            }
        });
    }

    @Override
    protected void onDestroy() {
        // 这里原来写的是 exitFlag = false，而线程循环条件是 !exitFlag，标志被复位后线程永远空转；
        // runThread 用的是固定 20 线程的池子，打开十次这个页面就把整个池子占满
        stopped = true;
        exitFlag = false;
        super.onDestroy();
    }

    /** 版面上二维码是 240dp，按屏幕密度出图，400px 的定长在 450dpi 上会显示成糊的 */
    private int qrPixelSize() {
        return (int) (240 * getResources().getDisplayMetrics().density);
    }

    /** @return false 表示当前没有可用地址，二维码没更新 */
    public boolean updateQrCode(boolean useIPv6) {
        int size = qrPixelSize();
        if (useIPv6) {
            List<NetInfo> ipv6NetInfoList = LANService.getInstance().getDeviceManager().ipv6NetInfoList;
            if (ipv6NetInfoList == null || ipv6NetInfoList.isEmpty()) {
                T.s((R.string.ipv6_address_not_found));
                return false;
            }
            NetInfo netInfo = ipv6NetInfoList.get(0);
            payload = Config.KEY + "-1-" + netInfo.getIp() + "-" + Config.FILE_SERVER_PORT;
            Bitmap qrcode = QrCodeUtils.qrcode(payload, size, size);
            qrCode.setImageBitmap(qrcode);
            tvIpAddress.setText(netInfo.getIp());
            return true;
        } else {
            Set<Device> localDevices = LANService.getInstance().getDeviceManager().localDevices;
            if (localDevices == null || localDevices.isEmpty()) {
                T.s((R.string.failed_to_get_ip));
                return false;
            }
            List<String> devices = new ArrayList<>();
            for (Device localDevice : localDevices) {
                devices.add(localDevice.getDevIP());
            }
            payload = Config.KEY + "-0-" + String.join(",", devices) + "-" + Config.FILE_SERVER_PORT;
            Bitmap qrcode = QrCodeUtils.qrcode(payload, size, size);
            qrCode.setImageBitmap(qrcode);
            tvIpAddress.setText(devices.get(0));
            return true;
        }
    }

    private void copy(String text) {
        if (TextUtils.isEmpty(text)) {
            T.s(R.string.ip_not_ready_hint);
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("text", text));
        T.s((R.string.copied_to_clipboard));
    }

    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (buttonView.getId() != R.id.qr_ipv6) {
            return;
        }
        if (updateQrCode(isChecked)) {
            return;
        }
        // 取不到地址时开关得弹回去，不然界面勾着 IPv6、显示的却还是 IPv4 的码
        buttonView.setOnCheckedChangeListener(null);
        buttonView.setChecked(!isChecked);
        buttonView.setOnCheckedChangeListener(this);
    }
}
