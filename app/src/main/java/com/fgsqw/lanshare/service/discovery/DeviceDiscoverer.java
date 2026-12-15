package com.fgsqw.lanshare.service.discovery;

import android.content.Context;

/**
 * 设备发现渠道的统一抽象。
 *
 * <p>一个渠道只负责一件事：把自己发现的远端设备通过 {@link DeviceSink} 上报出去，
 * 不去关心设备列表怎么存、UI 怎么刷新。当前实现有 {@code UdpDiscoverer}（UDP 广播）
 * 和 {@code NsdDiscoverer}（mDNS）。以后要加扫码、蓝牙、NFC 等发现方式，
 * 只需实现本接口并在 {@link DiscoveryManager} 里注册即可，不用改动服务与界面。</p>
 */
public interface DeviceDiscoverer {

    /** 渠道名，仅用于日志区分 */
    String name();

    /**
     * 启动发现。
     *
     * @param context 上下文（服务会用 Application context）
     * @param sink    统一的设备上报口，渠道发现设备后回调它
     */
    void start(Context context, DeviceSink sink);

    /** 停止发现并释放资源，可重复调用 */
    void stop();

    /** 该渠道是否正在运行 */
    boolean isRunning();
}
