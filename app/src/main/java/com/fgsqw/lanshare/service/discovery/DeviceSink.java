package com.fgsqw.lanshare.service.discovery;

import com.fgsqw.lanshare.pojo.Device;

/**
 * 设备上报口：所有发现渠道共用的出口。
 *
 * <p>由 {@link DiscoveryManager} 实现，内部对接 DeviceManager 的在线列表。
 * 渠道只管把"看到的设备"和"离线设备"丢进来，去重、时间戳、列表维护统一在这里做。</p>
 */
public interface DeviceSink {

    /**
     * 上报一台发现的设备（重复上报同一台是安全的，会按 uuid/IP 合并并刷新心跳）。
     */
    void onDeviceFound(Device device);

    /**
     * 上报一台离线设备。
     *
     * @param address 形如 "IP:Port"，传 null 时由实现方按设备自身的地址推算
     */
    void onDeviceLost(String address, Device device);
}
