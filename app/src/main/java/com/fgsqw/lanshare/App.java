package com.fgsqw.lanshare;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import androidx.appcompat.app.AppCompatDelegate;

import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.utils.LLog;
import com.fgsqw.lanshare.utils.PrefUtil;
import com.fgsqw.lanshare.utils.mUtil;

import java.io.File;


public class App extends Application {
    private PrefUtil prefUtil;

    public static App app;

    /** 已 start 但未 stop 的 Activity 数：判断应用是否在前台 */
    private static volatile int foregroundActivities;

    /** Android 10+ 限制后台启动 Activity，接收端拉起观看页前要先看这个 */
    public static boolean isForeground() {
        return foregroundActivities > 0;
    }

    public static App getInstance() {
        return app;
    }

    public static PrefUtil getPrefUtil() {
        return getInstance().prefUtil;
    }

    public static String getResString(int resid) {
        if (app == null) {
            return "";
        }
        return app.getString(resid);
    }

    /** 带占位符的文案，给拿不到 Context 的静态调用点用 */
    public static String getResString(int resid, Object... args) {
        if (app == null) {
            return "";
        }
        return app.getString(resid, args);
    }

    /**
     * 屏幕真实物理像素尺寸（包含状态栏/导航栏区域）。
     *
     * <p>getDisplayMetrics() 返回的是应用可用区，会扣掉状态栏和导航栏；而 MediaProjection
     * 抓屏和无障碍手势坐标系用的都是整块物理屏。投屏画面比例、网页归一化坐标、手势注入
     * 三处必须统一到这个基准，否则越靠屏幕边缘偏差越大（典型表现：左边更左、右边更右、
     * 下边更靠上）。</p>
     *
     * @return int[]{widthPixels, heightPixels}，取不到时返回 {0, 0}
     */
    @SuppressWarnings("deprecation")
    public static int[] getRealScreenSize() {
        if (app == null) {
            return new int[]{0, 0};
        }
        WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            DisplayMetrics dm = app.getResources().getDisplayMetrics();
            return new int[]{dm.widthPixels, dm.heightPixels};
        }
        // 注意：不能用 getCurrentWindowMetrics().getBounds()，那是应用窗口区域（不含
        // 状态栏/导航栏）；getRealMetrics 虽在 API 30 标记废弃，但仍是返回整块物理屏
        // 尺寸的最直接方式，与 MediaProjection 抓屏范围一致。
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // 启动阶段就把语言写进全局配置，服务、通知这些拿 app 上下文的文案才跟界面一致
        LanguageUtils.applyToApplication(this);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 13+ 的应用语言归系统记，这里把应用内选的语言补设回去（刚升级、或在系统设置里被改过都能自愈）
        LanguageUtils.syncApplicationLocales(this);
        if (mUtil.isDebug(this)) {
            Config.SAVE_LOG_PATH = "/sdcard/logs";
            Config.SAVE_LOG = true;
        } else {
            Config.SAVE_LOG_PATH = getCacheDir().getPath() + "/logs";
            Config.SAVE_LOG = false;
        }
        File file = new File(Config.SAVE_LOG_PATH);
        if (!file.exists()) {
            file.mkdirs();
        }
        LLog.debug("App Create");
        prefUtil = new PrefUtil(this);
        int themeMode = prefUtil.getInt(PreConfig.THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        // 翠绿主题(值=3)基于浅色模式，强制使用 MODE_NIGHT_NO 作为基础
        if (themeMode == 3) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO);
        } else {
            AppCompatDelegate.setDefaultNightMode(themeMode);
        }
        app = this;
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(android.app.Activity activity) {
                foregroundActivities++;
            }

            @Override
            public void onActivityStopped(android.app.Activity activity) {
                foregroundActivities = Math.max(0, foregroundActivities - 1);
            }

            @Override
            public void onActivityCreated(android.app.Activity activity, android.os.Bundle savedInstanceState) {
            }

            @Override
            public void onActivityResumed(android.app.Activity activity) {
            }

            @Override
            public void onActivityPaused(android.app.Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(android.app.Activity activity, android.os.Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(android.app.Activity activity) {
            }
        });
    }


}
