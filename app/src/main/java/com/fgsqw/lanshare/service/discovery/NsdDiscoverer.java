package com.fgsqw.lanshare.service.discovery;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.pojo.Device;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 设备发现渠道：mDNS / DNS-SD（Android NsdManager）。
 *
 * <p>注册 {@code _lanshare._tcp} 服务广播本机，同时发现同网段内注册了相同服务的设备，
 * 解析出 IP/端口/设备名后通过 {@link DeviceSink} 上报。相比 UDP 广播，
 * 上下线由系统通知、不依赖 20 秒心跳超时。</p>
 *
 * <p>注意：NsdManager 的 register/discover/resolve 必须串行调用，否则会报
 * PROTOCOL_SPECIFIC_FAILURE。这里所有调用都 post 到主线程，并用队列保证一次只 resolve 一个。</p>
 */
public class NsdDiscoverer implements DeviceDiscoverer {

    private static final Logger logger = LoggerFactory.getLogger(NsdDiscoverer.class);

    private static final String SERVICE_TYPE = "_lanshare._tcp";
    private static final String NAME_PREFIX = "LANShare-";
    private static final String KEY_UUID = "uuid";
    private static final String KEY_NAME = "name";
    private static final String KEY_VER = "ver";
    private static final String KEY_MODE = "mode";

    /** 已发现设备缓存，定期重报以刷新心跳，避免被 UDP 渠道的超时清理误删 */
    private final Map<String, Device> discovered = new ConcurrentHashMap<>();
    private final List<NsdServiceInfo> resolveQueue = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private NsdManager nsdManager;
    private DeviceSink sink;
    private boolean running;
    private boolean registered;
    private boolean discovering;
    private boolean resolving;
    private int nameSuffix;

    private final NsdManager.RegistrationListener registrationListener =
            new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo info) {
                    registered = true;
                    logger.debug("mDNS 注册成功: " + info.getServiceName());
                    post(NsdDiscoverer.this::startDiscovery);
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                    registered = false;
                    logger.debug("mDNS 注册失败, error=" + errorCode);
                    // 注册失败（常见为名称冲突）时换后缀重试几次
                    if (nameSuffix < 5 && running) {
                        nameSuffix++;
                        post(NsdDiscoverer.this::doRegister);
                    }
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo info) {
                    registered = false;
                    logger.debug("mDNS 注销成功");
                }

                @Override
                public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {
                    registered = false;
                }
            };

    private final NsdManager.DiscoveryListener discoveryListener =
            new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    discovering = false;
                    logger.debug("mDNS 发现启动失败, error=" + errorCode);
                    retry(() -> startDiscovery());
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    discovering = false;
                }

                @Override
                public void onDiscoveryStarted(String serviceType) {
                    discovering = true;
                    logger.debug("mDNS 发现已启动");
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                    discovering = false;
                }

                @Override
                public void onServiceFound(NsdServiceInfo info) {
                    if (info == null || info.getServiceName() == null) {
                        return;
                    }
                    if (!info.getServiceName().startsWith(NAME_PREFIX)) {
                        return;
                    }
                    post(() -> enqueueResolve(info));
                }

                @Override
                public void onServiceLost(NsdServiceInfo info) {
                    if (info == null) {
                        return;
                    }
                    post(() -> {
                        String key = info.getServiceName();
                        Device device = discovered.remove(key);
                        if (sink != null) {
                            sink.onDeviceLost(null, device);
                        }
                    });
                }
            };

    private final NsdManager.ResolveListener resolveListener = new NsdManager.ResolveListener() {
        @Override
        public void onResolveFailed(NsdServiceInfo info, int errorCode) {
            resolving = false;
            post(NsdDiscoverer.this::drainResolve);
        }

        @Override
        public void onServiceResolved(NsdServiceInfo info) {
            resolving = false;
            post(() -> {
                handleResolved(info);
                drainResolve();
            });
        }
    };

    /** 定期重报已发现设备，刷新心跳；mDNS 设备不走 UDP 的 20 秒超时剔除 */
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            if (sink != null) {
                for (Device device : discovered.values()) {
                    sink.onDeviceFound(device);
                }
            }
            mainHandler.postDelayed(this, 15000);
        }
    };

    @Override
    public String name() {
        return "mDNS (NSD)";
    }

    @Override
    public void start(Context context, DeviceSink deviceSink) {
        if (running || Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) {
            return;
        }
        this.sink = deviceSink;
        try {
            nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        } catch (Throwable e) {
            logger.error("获取 NsdManager 失败", e);
            return;
        }
        if (nsdManager == null) {
            return;
        }
        running = true;
        nameSuffix = 0;
        post(this::doRegister);
        mainHandler.postDelayed(refreshTask, 15000);
    }

    @Override
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        mainHandler.removeCallbacks(refreshTask);
        // 通知上层移除本渠道发现的设备：mDNS 设备标记为不可超时剔除，
        // 若不主动移除，切到纯 UDP 模式后会永远残留在在线列表里。
        if (sink != null) {
            for (Device device : discovered.values()) {
                sink.onDeviceLost(null, device);
            }
        }
        discovered.clear();
        synchronized (resolveQueue) {
            resolveQueue.clear();
        }
        post(() -> {
            try {
                if (discovering) {
                    nsdManager.stopServiceDiscovery(discoveryListener);
                }
            } catch (Throwable e) {
                logger.debug("停止 mDNS 发现异常: " + e.getMessage());
            }
            try {
                if (registered) {
                    nsdManager.unregisterService(registrationListener);
                }
            } catch (Throwable e) {
                logger.debug("注销 mDNS 服务异常: " + e.getMessage());
            }
            discovering = false;
            registered = false;
        });
        sink = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void post(Runnable r) {
        mainHandler.post(r);
    }

    private void retry(Runnable r) {
        if (running) {
            mainHandler.postDelayed(r, 3000);
        }
    }

    private void doRegister() {
        if (!running || nsdManager == null) {
            return;
        }
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceType(SERVICE_TYPE);
        info.setServiceName(NAME_PREFIX + Config.uniqueUUid
                + (nameSuffix > 0 ? "-" + nameSuffix : ""));
        info.setPort(Config.FILE_SERVER_PORT);
        putAttribute(info, KEY_UUID, Config.uniqueUUid);
        putAttribute(info, KEY_NAME, encode(Config.USER_NAME));
        putAttribute(info, KEY_VER, String.valueOf(Config.DATA_VERSION));
        putAttribute(info, KEY_MODE, String.valueOf(Device.ANDROID));
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener);
        } catch (Throwable e) {
            logger.error("注册 mDNS 服务异常", e);
        }
    }

    @SuppressLint("NewApi")
    private static void putAttribute(NsdServiceInfo info, String key, String value) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        if (value == null) {
            value = "";
        }
        info.setAttribute(key, value);
    }

    private void startDiscovery() {
        if (!running || discovering || nsdManager == null) {
            return;
        }
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Throwable e) {
            logger.error("启动 mDNS 发现异常", e);
            retry(this::startDiscovery);
        }
    }

    private void enqueueResolve(NsdServiceInfo info) {
        synchronized (resolveQueue) {
            resolveQueue.add(info);
        }
        drainResolve();
    }

    private void drainResolve() {
        if (!running || resolving || nsdManager == null) {
            return;
        }
        NsdServiceInfo next = null;
        synchronized (resolveQueue) {
            if (!resolveQueue.isEmpty()) {
                next = resolveQueue.remove(0);
            }
        }
        if (next == null) {
            return;
        }
        resolving = true;
        try {
            nsdManager.resolveService(next, resolveListener);
        } catch (Throwable e) {
            resolving = false;
            logger.debug("resolve 异常: " + e.getMessage());
            post(this::drainResolve);
        }
    }

    @SuppressLint("NewApi")
    private void handleResolved(NsdServiceInfo info) {
        InetAddress host;
        try {
            host = info.getHost();
        } catch (Throwable e) {
            host = null;
        }
        if (host == null) {
            return;
        }
        String uuid = getAttribute(info, KEY_UUID);
        if (uuid == null || uuid.isEmpty()) {
            // 老版本无 TXT 记录时，从实例名里取 uuid
            String serviceName = info.getServiceName();
            if (serviceName != null && serviceName.startsWith(NAME_PREFIX)) {
                uuid = serviceName.substring(NAME_PREFIX.length());
            }
        }
        // 排除自己
        if (Config.uniqueUUid != null && Config.uniqueUUid.equals(uuid)) {
            return;
        }

        Device device = new Device();
        device.setDevIP(formatIp(host));
        device.setDevPort(info.getPort() > 0 ? info.getPort() : Config.FILE_SERVER_PORT);
        device.setIPv4(host instanceof Inet4Address);
        device.setUniqueUUid(uuid);
        device.setDevName(decode(getAttribute(info, KEY_NAME)));
        device.setDevMode(parseInt(getAttribute(info, KEY_MODE), Device.ANDROID));
        device.setDataVersion(parseInt(getAttribute(info, KEY_VER), Config.DATA_VERSION));
        device.setSetTime(System.currentTimeMillis());
        // 生命周期由 mDNS 的 serviceLost 管理，不走 UDP 的 20 秒超时剔除
        device.setCanRemove(false);

        String key = info.getServiceName();
        discovered.put(key, device);
        if (sink != null) {
            sink.onDeviceFound(device);
        }
    }

    @SuppressLint("NewApi")
    private static String getAttribute(NsdServiceInfo info, String key) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }
        try {
            Map<String, byte[]> attributes = info.getAttributes();
            if (attributes == null) {
                return null;
            }
            byte[] value = attributes.get(key);
            return value == null ? null : new String(value, StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return null;
        }
    }

    private static String formatIp(InetAddress host) {
        String address = host.getHostAddress();
        if (address == null) {
            return "";
        }
        // 去掉链路本地 IPv6 的 %scope 后缀，避免作为连接目标时出错
        int percent = address.indexOf('%');
        return percent > 0 ? address.substring(0, percent) : address;
    }

    private static String encode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (Throwable e) {
            return value;
        }
    }

    private static String decode(String value) {
        if (value == null || value.isEmpty()) {
            return "LANShare";
        }
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (Throwable e) {
            return value;
        }
    }

    private static int parseInt(String value, int def) {
        if (value == null || value.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(value);
        } catch (Throwable e) {
            return def;
        }
    }
}
