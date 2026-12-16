package com.fgsqw.lanshare.constants;

/**
 * 软件内投屏（V5 直连）的帧协议。
 * <p>TCP 上所有帧统一为：{@code int type; int length; byte[length] payload}，
 * 这样接收端可以跳过未知类型，不会被后续版本新增帧打乱。</p>
 * <p>payload 结构：</p>
 * <ul>
 *   <li>VIDEO_CONFIG: int width; int height; byte[] SPS+PPS(Annex-B)</li>
 *   <li>VIDEO_FRAME:  byte keyFrame; long ptsUs; byte[] Annex-B</li>
 *   <li>AUDIO_CONFIG: int sampleRate; int channels; byte[] AudioSpecificConfig</li>
 *   <li>AUDIO_FRAME:  long ptsUs; byte[] AAC</li>
 *   <li>TOUCH:        UTF-8 JSON</li>
 *   <li>CONTROL_STATUS: UTF-8 JSON {@code {"enabled":bool}}</li>
 * </ul>
 *
 * @author fgsq
 * @version 1.0
 */
public final class ScreenCastProtocol {

    /** 视频解码参数（SPS/PPS） */
    public static final int TYPE_VIDEO_CONFIG = 1;
    /** 视频帧（Annex-B，含关键帧标记） */
    public static final int TYPE_VIDEO_FRAME = 2;
    /** 音频解码参数（AudioSpecificConfig） */
    public static final int TYPE_AUDIO_CONFIG = 3;
    /** 音频帧（AAC 裸帧） */
    public static final int TYPE_AUDIO_FRAME = 4;
    /**
     * 触控回传（接收端 → 发送端）：UTF-8 JSON
     * {@code {"phase":"begin|move|end|cancel","id":..,"x":0..1,"y":0..1,"dt":..,"t":..,"seq":..,"btn":..,"pts":[[..]],"via":"touch"}}。
     * <p>{@code btn} 是网页那套键位号（0 左 1 中 2 右 3 后退 4 前进），安卓发送端不读它；
     * {@code via} 只在对面是电脑时带：{@code "touch"} 表示这笔要注入成真触摸点而不是鼠标事件。
     * 字段与网页 {@code WSCmd.SCREEN_TOUCH}（17 号）同一套，两条路共用发送端的注入代码。</p>
     */
    public static final int TYPE_TOUCH = 5;
    /** 结束会话 */
    public static final int TYPE_STOP = 6;
    /**
     * 请求关键帧（接收端 → 发送端）。
     * <p>关键帧间隔拉长到几秒后，接收端一旦漏帧（缓冲不够/解码报错）不能干等下一个自然 IDR，
     * 由它主动要一帧，发送端让编码器立刻吐 IDR，画面才能马上恢复。</p>
     */
    public static final int TYPE_KEY_FRAME_REQUEST = 7;
    /**
     * 反向控制可用状态（发送端 → 接收端）：UTF-8 JSON
     * {@code {"enabled":true/false,"input":"touch"/"cursor","kb":"ime"/"node"/"none"}}。
     * <p>发送端没开无障碍服务时，接收端触摸会石沉大海。会话建立和每次触摸时把状态
     * 推给对端，接收端据此提示"已向对方发送无障碍开启申请"，并驱动发送端拉起申请流程。
     * {@code input} 是本机的指针输入模型（与网页 {@code /initConfig} 同名同值，缺省按
     * {@code touch} 处理）：手机据此判断对面是不是电脑，决定悬浮菜单里给不给"鼠标指针"那一档。
     * {@code kb} 是远程键盘当前走哪条通道（与网页状态命令 {@code StreamManager} 的 {@code kb}
     * 同名同值）：{@code ime} 表示本机已把 LANShare 选为输入法、按键功能完整，{@code node} 只能
     * 改焦点输入框的文本，{@code none} 表示打字进不去。老版本不发这个字段，观看端缺字段时按可用处理。</p>
     */
    public static final int TYPE_CONTROL_STATUS = 8;
    /**
     * 系统按键（接收端 → 发送端）：UTF-8 JSON {@code {"key":"home"/"back"/"recents"}}。
     * <p>三大金刚键不是"手指位移"，用触摸链表达不了（没有起笔点，也不该被当成一次点击），
     * 所以单独一帧，发送端直接走无障碍的全局动作。</p>
     */
    public static final int TYPE_KEY = 9;
    /**
     * 声音开关（接收端 → 发送端）：UTF-8 JSON {@code {"enabled":true/false}}。
     * <p>静音首先是接收端本机的事（把 PCM 丢掉就行），这一帧是给发送端<b>省资源</b>用的：
     * 关掉之后可以停掉系统内录与 AAC 编码器，一次会话少 128kbps 上行。老版本不认识它
     * 也只是静音不生效、声音照推，链路不会断。</p>
     */
    public static final int TYPE_AUDIO_MUTE = 10;
    /**
     * 滚动回传（接收端 → 发送端）：UTF-8 JSON {@code {"x":0..1,"y":0..1,"dx":..,"dy":..}}。
     * <p>位移按<b>发送端屏幕</b>归一化（"滚了零点几屏"），正号 = 向上/向右，字段与网页
     * {@code WSCmd.SCREEN_SCROLL}（22 号）逐字相同，所以发送端两条路共用同一段注入代码。
     * 不并进 TOUCH 是因为滚轮和"手指在屏上滑"是两件事：前者不该留下触摸轨迹。</p>
     */
    public static final int TYPE_SCROLL = 11;
    /**
     * 文本回传（观看端 → 被控端）：UTF-8 JSON {@code {"text":"一段文本"}}。
     * <p>整段直接送进本机当前输入框，不经过键码，所以中文、假名、emoji、粘贴出来的长文本
     * 都走这一条。字段与网页 {@code WSCmd.SCREEN_TEXT}（20 号）逐字相同，执行体同为
     * {@code RemoteKeyboard.sendText}（输入法优先、无障碍节点兜底）。</p>
     */
    public static final int TYPE_TEXT = 12;
    /**
     * 按键回传（观看端 → 被控端）：UTF-8 JSON
     * {@code {"type":"down","code":"ArrowUp","key":"","mods":1}}。
     * <p>用于不产生字符的键（回车、退格、方向键、翻页）和带 Ctrl/Alt/Win 的组合键。
     * {@code code} 是网页 {@code KeyboardEvent.code} 那套键位名，{@code mods} 是
     * 1=Ctrl、2=Alt、4=Shift、8=Win 的掩码，字段与网页 21 号 {@code SCREEN_KEY_EVENT} 同一套，
     * 解析同为 {@code RemoteKeyboard.onKeyEvent}（只认 down，重复由观看端按键连发驱动）。</p>
     */
    public static final int TYPE_KEY_EVENT = 13;

    private ScreenCastProtocol() {
    }
}
