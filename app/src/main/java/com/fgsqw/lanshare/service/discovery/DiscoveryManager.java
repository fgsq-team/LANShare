package com.fgsqw.lanshare.service.discovery;

import android.content.Context;

import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.service.manager.DeviceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 设备发现管理器：渠道注册表 + 统一设备上报出口。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>注册/移除发现渠道，统一 start/stop 生命周期；</li>
 *   <li>实现 {@link DeviceSink} 汇总所有渠道发现的设备，按 uuid 或 IP:Port 合并去重，
 *       刷新心跳时间后写入 DeviceManager 的在线列表；</li>
 *   <li>渠道不必关心彼此，新增发现方式不改动这里以外的代码。</li>
 * </ul>
 */
public class DiscoveryManager implements DeviceSink {

    private static final Logger logger = LoggerFactory.getLogger(DiscoveryManager.class);

    private final DeviceManager deviceManager;
    private final List<DeviceDiscoverer> discoverers = new CopyOnWriteArrayList<>();
    private Context appContext;
    /** 当前生效的搜索模式，默认混合；由 applyMode 统一驱动渠道启停 */
    private int mode = DiscoveryMode.DEFAULT;
    private boolean started;

    public DiscoveryManager(DeviceManager deviceManager) {
        this.deviceManager = deviceManager;
    }

    /** 注册一个发现渠道（重复注册同一实例会被忽略） */
    public synchronized void register(DeviceDiscoverer discoverer) {
        if (discoverer == null || discoverers.contains(discoverer)) {
            return;
        }
        discoverers.add(discoverer);
        // 服务已启动后动态注册时，立即启动该渠道
        if (appContext != null) {
            startOne(discoverer);
        }
    }

    public synchronized void unregister(DeviceDiscoverer discoverer) {
        if (discoverer == null) {
            return;
        }
        discoverer.stop();
        discoverers.remove(discoverer);
    }

    /** 按类型查找已注册渠道，便于获取特定渠道实例 */
    @SuppressWarnings("unchecked")
    public <T extends DeviceDiscoverer> T find(Class<T> clazz) {
        for (DeviceDiscoverer d : discoverers) {
            if (clazz.isInstance(d)) {
                return (T) d;
            }
        }
        return null;
    }

    /** 按配置的搜索模式启动渠道（服务启动时调用） */
    public synchronized void startAll(Context context) {
        appContext = context.getApplicationContext();
        started = true;
        // 本机网卡枚举和 5 秒一轮的刷新跟走哪条通道无关：只选 mDNS 时 UDP 渠道压根不启动，
        // 这段原来挂在 UdpDiscoverer.start() 里，于是顶栏 IP 取不到、发送也从 getDevice 拿到 null。
        // 先同步刷一次，紧接着起的 UDP 渠道广播本机上线时才不会读到空表。
        deviceManager.refreshSelfDevices();
        deviceManager.scanDevices();
        applyMode(DiscoveryMode.read(appContext));
    }

    /**
     * 运行时切换搜索模式：只启停对应渠道，不重建服务。
     * 切换时清空在线列表，避免旧渠道发现的设备残留。
     */
    public synchronized void applyMode(int newMode) {
        int target = DiscoveryMode.normalize(newMode);
        if (started && target != mode) {
            deviceManager.clearOnLineDevices();
        }
        mode = target;
        if (appContext == null) {
            return;
        }
        setChannelEnabled(UdpDiscoverer.class, DiscoveryMode.useUdp(target));
        setChannelEnabled(NsdDiscoverer.class, DiscoveryMode.useMdns(target));
        logger.debug("设备搜索模式已应用: " + target);
    }

    public int currentMode() {
        return mode;
    }

    private <T extends DeviceDiscoverer> void setChannelEnabled(Class<T> clazz, boolean enable) {
        T d = find(clazz);
        if (d == null) {
            return;
        }
        if (enable && !d.isRunning()) {
            startOne(d);
        } else if (!enable && d.isRunning()) {
            try {
                d.stop();
            } catch (Throwable e) {
                logger.error("停止发现渠道失败: " + d.name(), e);
            }
        }
    }

    private void startOne(DeviceDiscoverer d) {
        try {
            d.start(appContext, this);
        } catch (Throwable e) {
            logger.error("启动发现渠道失败: " + d.name(), e);
        }
    }

    /** 停止全部渠道 */
    public synchronized void stopAll() {
        for (DeviceDiscoverer d : new ArrayList<>(discoverers)) {
            try {
                d.stop();
            } catch (Throwable e) {
                logger.error("停止发现渠道失败: " + d.name(), e);
            }
        }
    }

    /** 当前在线设备数（仅用于状态展示/调试） */
    public int onlineCount() {
        Map<String, Device> map = deviceManager.getOnLineDevices();
        return map == null ? 0 : map.size();
    }

    // ==================== DeviceSink 实现 ====================

    @Override
    public void onDeviceFound(Device device) {
        if (device == null || device.getDevIP() == null || device.getDevIP().isEmpty()) {
            return;
        }
        if (deviceManager.getOnLineDevices() == null) {
            return;
        }
        // 刷新心跳时间（UDP 渠道靠定时广播刷新，其它渠道靠各自的机制）
        device.setSetTime(System.currentTimeMillis());
        // 去重在 DeviceManager.addDevice 里统一按 uuid 处理，所有渠道一致
        deviceManager.addDevice(device);
    }

    @Override
    public void onDeviceLost(String address, Device device) {
        String key = address;
        if ((key == null || key.isEmpty()) && device != null && device.getDevIP() != null) {
            key = addressOf(device);
        }
        if (key != null && !key.isEmpty()) {
            deviceManager.removeDevice(key);
        }
    }

    /** 生成在线列表使用的主键，与 DeviceManager 约定一致：IP:Port */
    public static String addressOf(Device device) {
        if (device == null) {
            return "";
        }
        return device.getDevIP() + ":" + device.getDevPort();
    }
}
