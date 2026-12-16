package com.fgsqw.lanshare.update;

/**
 * 一条更新信息的完整快照：从哪个渠道来、要不要升、怎么升。
 * <p>
 * 官方渠道和 GitHub 开发版返回的字段不一样（一个给 versionCode，一个只在 APK 文件名里带
 * versionCode），所以这里统一成同一份模型，弹窗只管展示，不用关心来源差别。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public class UpdateInfo {

    /** 更新渠道：官方服务器（lanshares.com/get_version） */
    public static final int CHANNEL_OFFICIAL = 0;
    /** 更新渠道：GitHub 开发版（fgsq-team/LANShare 的 Release） */
    public static final int CHANNEL_GITHUB = 1;

    /** 说明正文的格式 */
    public static final int NOTE_NONE = 0;
    public static final int NOTE_HTML = 1;
    public static final int NOTE_MARKDOWN = 2;

    /** 取回来的结果 */
    public static final int ST_OK = 0;
    /** 连不上：DNS、超时、断网都算这里 */
    public static final int ST_NETWORK = 1;
    /** GitHub 匿名接口限流（每个 IP 每小时 60 次） */
    public static final int ST_RATE_LIMIT = 2;
    /** 渠道上一条发布都没有 */
    public static final int ST_NO_RELEASE = 3;
    /** 有发布、但安装包文件名里不带 versionCode —— 按约定不做比对 */
    public static final int ST_NO_CODE = 4;
    /** 返回的内容不是预期结构 */
    public static final int ST_PARSE = 5;
    public int status = ST_OK;

    /** 当前渠道 */
    public int channel = CHANNEL_OFFICIAL;
    /** 远端 versionCode；取不到就是 -1，此时不参与比较 */
    public long remoteCode = -1;
    /** 远端可读版本名，仅用于展示 */
    public String remoteName;
    /** 本机 versionCode，弹窗里做"当前 → 最新"对照 */
    public long localCode;
    /** 本机版本名 */
    public String localName;
    /** 安装包直链 */
    public String downloadUrl;
    /** 发布页，取不到 versionCode 时让用户自己去看 */
    public String pageUrl;
    /** 原始错误信息，只进日志，不往界面上摆 */
    public String detail;
    /** 更新说明正文 */
    public String note;
    public int noteFormat = NOTE_NONE;
    /** 安装包字节数，-1 表示未知 */
    public long size = -1;
    /** 官方渠道的强制更新判定，GitHub 侧恒为 false */
    public boolean forceUpdate;
    /**
     * 本机是调试构建、而对端的包是发布签名——这种情况下系统会拒绝覆盖安装，
     * 必须提前说明，不能让人点了更新之后去猜一个系统报错。
     */
    public boolean installWillFail;

    public boolean hasRemoteCode() {
        return remoteCode > 0;
    }

    /** 是否该提示更新：只认 versionCode，取不到就不比 */
    public boolean isUpgrade() {
        return hasRemoteCode() && remoteCode > localCode;
    }
}
