package com.fgsqw.lanshare.service.discovery;

import android.content.Context;

import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.utils.PrefUtil;

/**
 * 设备搜索模式：UDP 广播 / mDNS 服务发现 / 两者混合。
 *
 * <p>只描述"用哪些发现渠道"，不包含渠道实现。默认值是混合模式，
 * 保证存量用户升级后行为与之前一致（UDP + mDNS 双轨）。</p>
 */
public final class DiscoveryMode {

    /** 仅 UDP 广播（旧方案，零配置、兼容性最好） */
    public static final int UDP = 0;
    /** 仅 mDNS / DNS-SD（上下线由系统通知，依赖组播可达） */
    public static final int MDNS = 1;
    /** UDP + mDNS 双轨并行，互相兜底 */
    public static final int HYBRID = 2;

    public static final int DEFAULT = HYBRID;

    private DiscoveryMode() {
    }

    /** 读取当前配置，非法值回落到默认模式 */
    public static int read(Context context) {
        if (context == null) {
            return DEFAULT;
        }
        return normalize(new PrefUtil(context).getInt(PreConfig.DISCOVERY_MODE, DEFAULT));
    }

    public static int normalize(int mode) {
        return (mode == UDP || mode == MDNS || mode == HYBRID) ? mode : DEFAULT;
    }

    public static boolean useUdp(int mode) {
        return mode == UDP || mode == HYBRID;
    }

    public static boolean useMdns(int mode) {
        return mode == MDNS || mode == HYBRID;
    }
}
