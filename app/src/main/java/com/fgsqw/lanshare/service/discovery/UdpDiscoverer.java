package com.fgsqw.lanshare.service.discovery;

import android.content.Context;

import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.service.manager.DeviceManager;
import com.fgsqw.lanshare.service.manager.UdpServerManager;

/**
 * 设备发现渠道：UDP 广播（原有方案）。
 *
 * <p>这是把旧的发现路径包装成渠道的适配层。真正的收发、上线/下线通知、
 * 消息广播仍在 {@link UdpServerManager} 与 {@link DeviceManager} 中，行为不变；
 * 这里只负责在统一生命周期里启动/停止它们。这样抽象后不改变任何既有协议。</p>
 */
public class UdpDiscoverer implements DeviceDiscoverer {

    private final LANService service;
    private final DeviceManager deviceManager;
    private final UdpServerManager udpServerManager;
    private boolean running;

    public UdpDiscoverer(LANService service, DeviceManager deviceManager,
                         UdpServerManager udpServerManager) {
        this.service = service;
        this.deviceManager = deviceManager;
        this.udpServerManager = udpServerManager;
    }

    @Override
    public String name() {
        return "UDP 广播";
    }

    @Override
    public void start(Context context, DeviceSink sink) {
        if (running) {
            return;
        }
        running = true;
        // 启动 UDP 接收（发现包、上下线、消息都走它）
        udpServerManager.startServer();
        // 定时广播本机上线并剔除超时设备
        deviceManager.setRunning(true);
        deviceManager.scanDevices();
        deviceManager.notifyAllDevicesOnline();
    }

    @Override
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        udpServerManager.stop();
        deviceManager.setRunning(false);
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
