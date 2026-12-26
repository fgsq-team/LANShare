package com.fgsqw.lanshare.config;

// key配置
public class PreConfig {
    // 主题模式
    public static final String THEME_MODE = "theme_mode";
    // 语言模式，见 LanguageUtils
    public static final String LANGUAGE = "language_mode";
    // 文件储存路径
    public static String FILE_PATH = "filePath";
    // 用户名
    public static String USER_NAME = "userName";
    // 使用内置工具打开媒体
    public static String POEN_MEDIA_PLAYER = "open_media_on_internal_player";
    // 接收文件无需确认
    public static String NOT_RECV_DIALOG = "not_recv_dialog";
    // 选择媒体模式
    public static String MEDIA_SELECT_MODEL = "media_select_model";
    // 保存消息
    public static String SAVE_MESSAGE = "save_message";
    // 隐私政策同意状态
    public static String PRIVACY_AGREE = "privacy_agree";
    // 隐私政策版本
    public static String PRIVACY_VERSION = "privacy_version";
    // 保存媒体到相册
    public static String SAVE_TO_GALLERY = "save_to_gallery";
    // 是否显示隐藏文件夹
    public static String SHOW_HIDDEN_FILES = "show_hidden_files";
    // tcpPort
    public static String TCP_PORT = "tcpPort";
    // udpPort
    public static String UDP_PORT = "udpPort";
    // 显示系统软件
    public static String DISPLAY_SYSTEM_APP = "display_system_app";
    // 开机自启
    public static String AUTO_START = "auto_start";
    // 广播收到的消息
    public static String BROADCAST_MESSASGE = "broadcast_message";
    // 接收系统广播消息
    public static String RECEIVE_BROADCAST_MESSAGES = "receive_broadcast_messages";
    // 发送静音
    public static String SEND_MUTE = "send_mute";
    // 接收静音
    public static String RECEIVE_MUTE = "receivce_mute";
    // 消息密钥
    public static String MESSAGE_KEY = "message_key";
    // 设备唯一id
    public static String UNIQUE_UUID = "unique_uuid";
    // 是否加密传输数据
    public static String ENC_DATA = "enc_data";
    // 开启网页服务
    public static String WEB_SERCICE = "web_serviec";
    // 同步通知消息
    public static String SYNC_NOTIFICATION = "sync_notification";
    // 网页开放访问
    public static String WEB_OPEN = "web_open";
    // 新消息通知
    public static String MESSAGE_NOTIFICAION = "message_notification";
    // 上次文件路径
    public static String LAST_FILE_PATH = "last_file_path";
    public static String S_LAST_FILE_PATH = "s_last_file_path";
    // 分类文件存储
    public static String SAVE_FILES_CATEGORY = "save_files_category";
    // 媒体同步
    public static String MEDIA_SYNC = "media_sync";
    // 不更新版本
    public static String NO_UPDATE_VERSION = "no_update_version";
    // 更新渠道：0=官方服务器 1=GitHub 开发版（见 update.UpdateInfo.CHANNEL_*）
    public static String UPDATE_CHANNEL = "update_channel";
    // 全局顶部外边距
    public static String ACTIVITY_TOP_MARGIN = "activity_top_margin";
    // 文件排序方式
    public static String FILE_SORT_METHOD = "file_sort_method";
    // 文件搜索类型
    public static String SEARCH_FILE_TYPES = "search_file_types";
    // 设备发现模式：0=UDP 1=mDNS 2=混合（见 DiscoveryMode）
    public static String DISCOVERY_MODE = "discovery_mode";
    public static String DEFAULT_SELECT_ONLY_ONE_DEVICE = "setting_default_select_only_one_device_switch";
    // 收到同名文件/文件夹时直接覆盖（默认关，加 (n) 避重名）
    public static String OVERWRITE_EXISTING_FILE = "overwrite_existing_file";
//    public static String MEDIA_SYNC_FOLDER_TO_USER_UUID = "media_sync_folder_to_user_uuid";


}
