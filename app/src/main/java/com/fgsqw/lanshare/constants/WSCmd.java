package com.fgsqw.lanshare.constants;

/**
 * WebSocket 命令号常量，与网页端 WSCmd.js 保持一致
 *
 * @author fgsq
 * @version 1.0
 */
public class WSCmd {
    public static final int SEND_MSSAGE = 1;
    public static final int SYNC_DEVICE_LIST = 2;
    public static final int CHANGE_THEME = 3;
    public static final int DRAW_EVENT = 4;
    /** 客户端心跳ping */
    public static final int PING = 5;
    /** 服务端心跳pong响应 */
    public static final int PONG = 6;
    /** 网页请求开始投屏 */
    public static final int SCREEN_START = 7;
    /** 网页请求停止投屏 */
    public static final int SCREEN_STOP = 8;
    /** 投屏状态推送 */
    public static final int SCREEN_STATUS = 9;
    /** 网页请求开始远程相机 */
    public static final int CAMERA_START = 10;
    /** 网页请求停止远程相机 */
    public static final int CAMERA_STOP = 11;
    /** 远程相机状态推送 */
    public static final int CAMERA_STATUS = 12;
    /** 网页请求切换前后摄像头 */
    public static final int CAMERA_SWITCH = 13;
    /** 网页开关投屏声音（携带 on 字段） */
    public static final int SCREEN_AUDIO = 14;
    /** 网页请求开启远程控制 */
    public static final int SCREEN_CONTROL_ENABLE = 15;
    /** 网页请求停止远程控制 */
    public static final int SCREEN_CONTROL_DISABLE = 16;
    /** 网页注入触摸手势 */
    public static final int SCREEN_TOUCH = 17;
    /** 远程控制状态推送 */
    public static final int SCREEN_CONTROL_STATUS = 18;
    /** 网页发送系统按键（back/home/recents） */
    public static final int SCREEN_KEY = 19;
    /** 网页直发一段文本，输入法可用时按输入法语义提交，否则走无障碍写节点 */
    public static final int SCREEN_TEXT = 20;
    /** 网页按键事件（含修饰键与按下/抬起），映射成真实 KeyEvent */
    public static final int SCREEN_KEY_EVENT = 21;
    /** 网页鼠标滚轮，手机端转成双指平行滑动 */
    public static final int SCREEN_SCROLL = 22;
    /** 原生滚轮（CSS 像素位移）：只有对端是电脑时网页才发，安卓收到忽略 */
    public static final int SCREEN_WHEEL = 23;
}
