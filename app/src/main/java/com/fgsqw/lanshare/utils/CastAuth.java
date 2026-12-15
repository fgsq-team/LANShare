package com.fgsqw.lanshare.utils;

import android.content.Context;

import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 被控方对「投屏授权」的本地记忆，两件事各一个开关：
 * <ul>
 *     <li><b>设备白名单</b>：同意时勾了「以后自动允许这台设备」的对端，下次直接放行，
 *     不再弹应用内的同意页。带 30 天有效期，过期必须重新确认。</li>
 *     <li><b>录屏保活时长</b>：一次投屏结束后，系统的 MediaProjection 会话再保留多久，
 *     让同一台设备重连时免掉那个系统录屏弹窗（见 ScreenCaptureService）。</li>
 * </ul>
 * 白名单按 {@code Device.uniqueUUid} 存，不按 IP——IP 会被 DHCP 改，设备 id 才是稳定身份。
 *
 * @author fgsq
 * @version 1.0
 */
public final class CastAuth {

    /** 形如 {"<uuid>":{"n":"设备名","e":1700000000000}}，整表一个 key，方便一次性管理 */
    private static final String KEY_TRUSTED = "cast_trusted_devices";
    private static final String KEY_KEEP_ALIVE = "cast_keep_alive_min";

    /** 默认给 10 分钟：够重连、开盖再投，又不至于让录屏会话一直挂着 */
    public static final int DEFAULT_KEEP_ALIVE_MIN = 10;
    /** 设置页的可选项，0 = 不保活（每次都重新申请系统录屏权限） */
    public static final int[] KEEP_ALIVE_OPTIONS = {0, 5, 10, 30, 60};
    /** 白名单有效期：不能因为很久以前点过一次同意就永久放行 */
    private static final long TRUST_TTL_MS = 30L * 24 * 60 * 60 * 1000;

    private CastAuth() {
    }

    /** 这台设备此前授权过、且还在有效期内 */
    public static synchronized boolean isTrusted(Context context, String uuid) {
        if (isEmpty(uuid)) {
            return false;
        }
        JSONObject all = read(context);
        JSONObject entry = all.getJSONObject(uuid);
        if (entry == null) {
            return false;
        }
        if (entry.getLongValue("e") <= System.currentTimeMillis()) {
            all.remove(uuid);
            write(context, all);
            return false;
        }
        return true;
    }

    public static synchronized void trust(Context context, String uuid, String name) {
        if (isEmpty(uuid)) {
            return;
        }
        JSONObject all = read(context);
        JSONObject entry = new JSONObject();
        entry.put("n", name == null ? "" : name);
        entry.put("e", System.currentTimeMillis() + TRUST_TTL_MS);
        all.put(uuid, entry);
        write(context, all);
    }

    public static synchronized void revoke(Context context, String uuid) {
        if (isEmpty(uuid)) {
            return;
        }
        JSONObject all = read(context);
        if (all.remove(uuid) != null) {
            write(context, all);
        }
    }

    public static synchronized void clear(Context context) {
        new PrefUtil(context).saveString(KEY_TRUSTED, "");
    }

    /** 已授权设备，按到期时间从近到远；过期项顺手清掉 */
    public static synchronized List<Entry> list(Context context) {
        JSONObject all = read(context);
        List<Entry> out = new ArrayList<>();
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (String uuid : all.keySet()) {
            JSONObject entry = all.getJSONObject(uuid);
            if (entry == null) {
                changed = true;
                continue;
            }
            long expire = entry.getLongValue("e");
            if (expire <= now) {
                all.remove(uuid);
                changed = true;
                continue;
            }
            out.add(new Entry(uuid, entry.getString("n"), expire));
        }
        if (changed) {
            write(context, all);
        }
        Collections.sort(out, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return Long.compare(b.expireAt, a.expireAt);
            }
        });
        return out;
    }

    /** 保活分钟数，0 表示不保活 */
    public static int keepAliveMinutes(Context context) {
        return new PrefUtil(context).getInt(KEY_KEEP_ALIVE, DEFAULT_KEEP_ALIVE_MIN);
    }

    public static void setKeepAliveMinutes(Context context, int minutes) {
        new PrefUtil(context).saveInt(KEY_KEEP_ALIVE, minutes);
    }

    private static JSONObject read(Context context) {
        String json = new PrefUtil(context).getString(KEY_TRUSTED, "");
        if (json != null && !json.isEmpty()) {
            try {
                JSONObject parsed = JSONObject.parseObject(json);
                if (parsed != null) {
                    return parsed;
                }
            } catch (Exception ignored) {
            }
        }
        return new JSONObject();
    }

    private static void write(Context context, JSONObject all) {
        new PrefUtil(context).saveString(KEY_TRUSTED, all.toJSONString());
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    /** 一条白名单记录 */
    public static final class Entry {
        public final String uuid;
        public final String name;
        public final long expireAt;

        Entry(String uuid, String name, long expireAt) {
            this.uuid = uuid;
            this.name = name;
            this.expireAt = expireAt;
        }
    }
}
