package com.fgsqw.lanshare.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.os.Handler;
import android.view.accessibility.AccessibilityEvent;

/**
 * 网页远程控制用的无障碍服务。
 * <p>
 * 只承担「把 GestureDescription 注入系统」这一件事，控制开关、坐标换算和命令解析都在
 * {@link TouchController} 里。服务是否连接由 {@link #isConnected()} 暴露给控制器，
 * 这样网页端能准确知道手机侧是否具备注入手势的能力。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public class ScreenControlService extends AccessibilityService {

    private static ScreenControlService instance;

    public static boolean isConnected() {
        return instance != null;
    }

    public static ScreenControlService getInstance() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        TouchController.get().onAccessibilityConnected();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不需要监听事件，只用到手势注入与全局动作
    }

    @Override
    public void onInterrupt() {
        // 什么都不做，控制权状态由 onDestroy 统一收尾
    }

    @Override
    public void onDestroy() {
        instance = null;
        TouchController.get().onAccessibilityDisconnected();
        super.onDestroy();
    }

    boolean dispatch(GestureDescription gesture,
                     AccessibilityService.GestureResultCallback callback, Handler handler) {
        return dispatchGesture(gesture, callback, handler);
    }

    void performGlobal(int action) {
        performGlobalAction(action);
    }
}
