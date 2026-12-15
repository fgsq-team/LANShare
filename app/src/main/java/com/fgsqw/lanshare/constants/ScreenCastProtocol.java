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
    /** 触控回传（接收端 → 发送端） */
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
     * 反向控制可用状态（发送端 → 接收端）：UTF-8 JSON {@code {"enabled":true/false}}。
     * <p>发送端没开无障碍服务时，接收端触摸会石沉大海。会话建立和每次触摸时把状态
     * 推给对端，接收端据此提示"已向对方发送无障碍开启申请"，并驱动发送端拉起申请流程。</p>
     */
    public static final int TYPE_CONTROL_STATUS = 8;
    /**
     * 系统按键（接收端 → 发送端）：UTF-8 JSON {@code {"key":"home"/"back"/"recents"}}。
     * <p>三大金刚键不是"手指位移"，用触摸链表达不了（没有起笔点，也不该被当成一次点击），
     * 所以单独一帧，发送端直接走无障碍的全局动作。</p>
     */
    public static final int TYPE_KEY = 9;

    private ScreenCastProtocol() {
    }
}
