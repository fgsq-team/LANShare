package com.fgsqw.lanshare.utils;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.config.PreConfig;

import java.util.Locale;

/**
 * 应用内语言切换。
 *
 * <p>安卓 13+ 走系统的 {@link android.app.LocaleManager#setApplicationLocales}，见
 * {@link #setMode}；项目用的 appcompat 1.0.0 还没有 {@code AppCompatDelegate.setApplicationLocales}，
 * 拿不到它的封装，只能自己调系统服务。</p>
 *
 * <p>13 以下（含 appcompat 1.0.0 原本覆盖的场景）只能自己把语言塞进 {@link Configuration}：
 * Activity 在 {@code attachBaseContext} 里换，Application 在 {@code attachBaseContext} 里
 * 刷一次全局配置，这样服务和通知文案这些不走界面的上下文也一起跟着变。</p>
 *
 * <p>选「跟随系统」时：13+ 传空语言列表交还给系统，13 以下一律不改配置。</p>
 */
public final class LanguageUtils {

    /** 跟随系统 */
    public static final int MODE_SYSTEM = 0;
    /** 简体中文 */
    public static final int MODE_ZH_CN = 1;
    /** English */
    public static final int MODE_EN = 2;

    private LanguageUtils() {
    }

    public static int getMode(Context ctx) {
        return new PrefUtil(ctx).getInt(PreConfig.LANGUAGE, MODE_SYSTEM);
    }

    /** 手动指定的语言；跟随系统返回 null */
    public static Locale localeOf(int mode) {
        switch (mode) {
            case MODE_ZH_CN:
                return Locale.SIMPLIFIED_CHINESE;
            case MODE_EN:
                return Locale.ENGLISH;
            default:
                return null;
        }
    }

    @SuppressWarnings("deprecation")
    public static Locale systemLocale(Context ctx) {
        Configuration cfg = ctx.getResources().getConfiguration();
        if (Build.VERSION.SDK_INT >= 24) {
            Locale first = cfg.getLocales().get(0);
            if (first != null) {
                return first;
            }
        }
        // API 24 以下只有这个字段；之后虽然标记废弃，但系统仍然维护它
        return cfg.locale;
    }

    /** 当前实际生效的语言，用来给 Activity 打语言戳 */
    public static Locale currentLocale(Context ctx) {
        Locale target = localeOf(getMode(ctx));
        return target != null ? target : systemLocale(ctx);
    }

    /**
     * 写偏好并让新语言立刻生效。
     *
     * <p>安卓 13 起「应用语言」归系统管：应用自己塞进 {@link Configuration} 的语言会在下一次
     * 配置更新时被系统改回去。实测 API 37，{@link #wrap} 出来的上下文刚建好还是 zh_CN，
     * 到 Activity 的 onCreate 就变回 en_US 了。所以 33+ 只能调
     * {@link android.app.LocaleManager#setApplicationLocales}，由系统记住并下发，
     * 低版本才继续用 attachBaseContext 的老办法。</p>
     *
     * @return true 表示系统已接管（界面会被系统重建），调用方不必再自己 recreate
     */
    public static boolean setMode(Context ctx, int mode) {
        new PrefUtil(ctx).saveInt(PreConfig.LANGUAGE, mode);
        if (Build.VERSION.SDK_INT >= 33) {
            android.app.LocaleManager lm = ctx.getSystemService(android.app.LocaleManager.class);
            if (lm != null) {
                Locale target = localeOf(mode);
                lm.setApplicationLocales(target == null
                        ? LocaleList.getEmptyLocaleList()
                        : new LocaleList(target));
                return true;
            }
        }
        return false;
    }

    /**
     * 13+ 的自愈：偏好里存的语言和系统记的应用语言对不上时补设一次。
     * 老用户升级、或者在系统「应用语言」里被动过之后，靠这一步恢复成应用内选的语言。
     */
    public static void syncApplicationLocales(Context ctx) {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        android.app.LocaleManager lm = ctx.getSystemService(android.app.LocaleManager.class);
        if (lm == null) {
            return;
        }
        Locale target = localeOf(getMode(ctx));
        LocaleList want = target == null ? LocaleList.getEmptyLocaleList() : new LocaleList(target);
        if (!lm.getApplicationLocales().toLanguageTags().equals(want.toLanguageTags())) {
            lm.setApplicationLocales(want);
        }
    }

    /** Activity 用：把基础上下文换成目标语言后再交给 AppCompat */
    @SuppressWarnings("deprecation")
    public static Context wrap(Context base) {
        Locale target = localeOf(getMode(base));
        if (target == null) {
            // 从强制语言切回跟随系统时，JVM 默认语言要还回去，否则日期格式还留着上一个语言
            Locale.setDefault(systemLocale(base));
            return base;
        }
        Locale.setDefault(target);
        Configuration cfg = new Configuration(base.getResources().getConfiguration());
        if (Build.VERSION.SDK_INT >= 17) {
            cfg.setLocale(target);
            return base.createConfigurationContext(cfg);
        }
        // API 14~16 没有 createConfigurationContext，只能直接改 Resources
        cfg.locale = target;
        base.getResources().updateConfiguration(cfg, base.getResources().getDisplayMetrics());
        return base;
    }

    /**
     * Application 用：启动时改一次全局配置，服务和通知这些不走界面的上下文才跟着换。
     *
     * <p>网上常见的 {@code applyOverrideConfiguration} 在公开 android.jar 里是 hidden，
     * 编译不过，所以这里只能用 {@code updateConfiguration}；各界面另靠 {@link #wrap} 兜底。</p>
     */
    public static void applyToApplication(Application app) {
        Locale target = localeOf(getMode(app));
        if (target == null) {
            return;
        }
        applyToApplicationResources(app, target);
    }

    /**
     * 运行中改语言后，补一次 Application 资源刷新。
     * 新建的 Activity 走 {@link #wrap} 自带正确配置，这里管的是已经跑着的服务和通知文案。
     */
    @SuppressWarnings("deprecation")
    public static void refreshApplicationResources(Application app) {
        Locale target = localeOf(getMode(app));
        if (target == null) {
            target = systemLocale(app);
        }
        applyToApplicationResources(app, target);
    }

    @SuppressWarnings("deprecation")
    private static void applyToApplicationResources(Application app, Locale target) {
        Locale.setDefault(target);
        Configuration cfg = new Configuration(app.getResources().getConfiguration());
        cfg.locale = target;
        if (Build.VERSION.SDK_INT >= 17) {
            cfg.setLocale(target);
        }
        app.getResources().updateConfiguration(cfg, app.getResources().getDisplayMetrics());
    }

    /** 设置页选项，顺序和 {@link #MODE_SYSTEM} 等常量一致 */
    public static String[] optionLabels(Context ctx) {
        return new String[]{
                ctx.getString(R.string.follow_system),
                "简体中文",
                "English"
        };
    }

    public static String labelOf(Context ctx, int mode) {
        switch (mode) {
            case MODE_ZH_CN:
                return "简体中文";
            case MODE_EN:
                return "English";
            default:
                return ctx.getString(R.string.follow_system);
        }
    }
}
