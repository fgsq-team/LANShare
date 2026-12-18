package com.fgsqw.lanshare.dialog;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import android.view.View;
import android.widget.TextView;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseDialog;
import com.fgsqw.lanshare.dialog.adapter.DeviceDialogAdapter;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.utils.StringUtils;
import com.fgsqw.lanshare.utils.ThreadUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class FileSendDialog extends BaseDialog implements DeviceDialogAdapter.OnItemClickListener, Runnable {

    private RecyclerView recyclerView;
    private TextView tvCount;
    private TextView tvNotDev;
    private int count;
    private boolean flag = false;
    /** 是否给出「所有设备」这一行。重发一条已有记录时不开：那套「换设备就换新 fileId」的判定只认一台目标 */
    private boolean showAllDevices = true;
    private DeviceDialogAdapter adapter;

    public FileSendDialog(@NonNull Context context, int count) {
        super(context, R.style.AlertDialogTheme);
        this.count = count;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.device_select);
        flag = true;
        initView();
        initList();
        ThreadUtils.runThread(this);
    }

    public void initView() {
        recyclerView = findViewById(R.id.dev_dialog_recy);
        tvCount = findViewById(R.id.dev_dialog_count_tv);
        tvNotDev = findViewById(R.id.dev_dialog_not_dev_tv);
        adapter = new DeviceDialogAdapter(getContext());
        adapter.setOnItemClickListener(this);
        LinearLayoutManager layoutManager = new LinearLayoutManager(getContext());
        recyclerView.setLayoutManager(layoutManager);
        recyclerView.setAdapter(adapter);
    }

    @SuppressLint("SetTextI18n")
    public void initList() {
        tvCount.setText(String.format(getContext().getString(R.string.selected_x_file), count));
        adapter.refresh(buildRows());
    }

    /**
     * 弹窗要显示的行：够两台以上才在首行加「所有设备」，与文本消息那个挑设备弹窗同一套占位法
     * （占位项只填设备名、{@code devIP} 留空）。只有一台时这行和下面的设备行等价，留着只是多一次误点。
     */
    private List<Device> buildRows() {
        List<Device> online = getDeviceList();
        if (!showAllDevices || online.size() < 2) {
            return online;
        }
        List<Device> rows = new ArrayList<>();
        Device all = new Device();
        all.setDevName(getContext().getString(R.string.all_devices));
        rows.add(all);
        rows.addAll(online);
        return rows;
    }

    private List<Device> getDeviceList() {
        LANService instance = LANService.getInstance();
        Map<String, Device> deviceMap = null;
        if (instance != null) {
            deviceMap = LANService.getInstance().getOnLineDevices();
        }
        List<Device> deviceList;
        if (deviceMap != null && !deviceMap.isEmpty()) {
            deviceList = new ArrayList<>(deviceMap.values());
        } else {
            deviceList = new ArrayList<>();
        }
        return deviceList;
    }

    private OnDeviceSelect onDeviceSelect;

    public void setOnDeviceSelect(OnDeviceSelect onDeviceSelect) {
        this.onDeviceSelect = onDeviceSelect;
    }

    public void setShowAllDevices(boolean showAllDevices) {
        this.showAllDevices = showAllDevices;
    }

    @Override
    public void onClick(Device device, int position) {
        if (onDeviceSelect != null) {
            dismiss();
            // 点「所有设备」时现取一遍在线表，不用列表里那份快照：列表每秒刷一次，
            // 从看到点到这一下的间隙里可能已经有设备掉线（判定占位项的办法与文本群发那处一致）。
            onDeviceSelect.deviceSelect(StringUtils.isEmpty(device.getDevIP())
                    ? getDeviceList() : Collections.singletonList(device));
        }
    }

    @Override
    public void run() {
        while (flag) {
            List<Device> deviceList = buildRows();
            boolean hasOnline = false;
            for (Device device : deviceList) {
                if (!StringUtils.isEmpty(device.getDevIP())) {
                    hasOnline = true;
                    break;
                }
            }
            final boolean showDevices = hasOnline;
            ThreadUtils.threadUi(() -> {
                tvNotDev.setVisibility(showDevices ? View.GONE : View.VISIBLE);
                adapter.refresh(deviceList);
            });
            try {
                TimeUnit.SECONDS.sleep(1);
            } catch (InterruptedException ignored) {
            }
        }
    }

    @Override
    protected void onStop() {
        flag = false;
    }

    public interface OnDeviceSelect {
        /** @param devices 要发到的设备；点「所有设备」时是当时全部在线设备，点某一行时只有那一台 */
        void deviceSelect(List<Device> devices);
    }

}
