package com.fgsqw.lanshare.update;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.utils.HttpClientUtils;
import com.fgsqw.lanshare.utils.LLog;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;

/**
 * 取更新信息：官方服务器一条路，GitHub 开发版一条路。
 * <p>
 * 两边给的字段完全不同。官方 {@code /get_version} 直接返回 versionCode；GitHub 的 Release 元数据
 * 里根本没有 versionCode 这个东西——tag 和标题都只到 versionName（形如 {@code 1.3.5_dev}，不含日期
 * 和当日构建序号），比对不出新旧。所以约定把 versionCode 写进安装包文件名
 * （{@code LANShare_1.3.5_dev_126121601.apk}，见 app/build.gradle 的产物命名），这里从文件名取。
 * <b>文件名里没有数字的，就当一个"没标注版本号的发布"，不参与比对</b>，绝不拿 versionName 或
 * 发布时间去猜。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class UpdateSource {

    /** 开发版发布所在的仓库（公开仓库，匿名可读） */
    public static final String REPO = "fgsq-team/LANShare";

    private static final String GITHUB_API = "https://api.github.com/repos/" + REPO
            + "/releases?per_page=20";

    /** GitHub 要求带 User-Agent，缺了直接 403；顺带把自己的版本报出去，方便排查 */
    private static final String HEADER_AGENT = "User-Agent";
    private static final String HEADER_ACCEPT = "Accept";

    private UpdateSource() {
    }

    /**
     * 按渠道取一份更新信息。任何失败都以 {@code status} 返回，不抛异常——
     * 调用方要么弹窗要么提示，都得先知道失败的确切原因。
     */
    public static UpdateInfo fetch(int channel, long localCode, String localName, boolean debugBuild) {
        UpdateInfo info = new UpdateInfo();
        info.channel = channel;
        info.localCode = localCode;
        info.localName = localName;
        if (channel == UpdateInfo.CHANNEL_GITHUB) {
            github(info, debugBuild);
        } else {
            official(info, debugBuild);
        }
        return info;
    }

    /** 官方渠道：协议和原版逐字对齐，只是补上了超时和状态码 */
    private static void official(UpdateInfo info, boolean debugBuild) {
        String url = Config.SERVER + "/get_version?type="
                + (debugBuild ? "debug_android" : "release_android")
                + "&versionCode=" + info.localCode
                + "&versionName=" + encode(info.localName);
        HttpClientUtils.Response response = HttpClientUtils.get(url, null, 8000, 12000);
        if (!response.ok()) {
            info.status = UpdateInfo.ST_NETWORK;
            info.detail = "HTTP " + response.code + " " + trim(response.body);
            return;
        }
        JSONObject json;
        try {
            json = JSON.parseObject(response.body);
        } catch (Exception e) {
            info.status = UpdateInfo.ST_PARSE;
            info.detail = "官方接口返回不是 JSON";
            return;
        }
        if (json == null) {
            info.status = UpdateInfo.ST_PARSE;
            info.detail = "官方接口返回空";
            return;
        }
        info.remoteCode = json.getIntValue("versionCode");
        info.remoteName = json.getString("versionName");
        info.note = json.getString("updateContent");
        info.noteFormat = UpdateInfo.NOTE_HTML;
        // 强制更新要同时满足"服务端说要强制"和"本机低于门槛版本"，原版就是这个语义
        info.forceUpdate = json.getBooleanValue("isForceUpdate")
                && info.localCode < json.getIntValue("forceUpdateMinVersion");
        String file = json.getString("fileUrl");
        if (file != null && !file.isEmpty()) {
            String base = file.startsWith("http") ? file : Config.SERVER + file;
            // 服务端靠这两个参数统计下载来源，原版就在下载地址后面硬拼，保持一致
            info.downloadUrl = base + (base.contains("?") ? "&" : "?") + "device=android&type=android";
        }
    }

    /**
     * GitHub 开发版：在发布列表里挑文件名带得出版本号、且号最大的那个包。
     * <p>
     * 不能用 {@code /releases/latest}——接口定义里 latest 会排除 prerelease，而开发版全标成了
     * prerelease，那条路径永远返回 404。
     * </p>
     */
    private static void github(UpdateInfo info, boolean debugBuild) {
        Map<String, String> headers = new HashMap<>();
        headers.put(HEADER_AGENT, "LANShare/" + (info.localName == null ? "?" : info.localName));
        headers.put(HEADER_ACCEPT, "application/vnd.github+json");
        HttpClientUtils.Response response = HttpClientUtils.get(GITHUB_API, headers, 8000, 15000);
        if (!response.ok()) {
            if (response.code == -1) {
                info.status = UpdateInfo.ST_NETWORK;
            } else if (isRateLimited(response.body)) {
                info.status = UpdateInfo.ST_RATE_LIMIT;
            } else {
                info.status = UpdateInfo.ST_NETWORK;
            }
            info.detail = "HTTP " + response.code + " " + trim(response.body);
            LLog.debug("GitHub 更新接口失败: " + info.detail);
            return;
        }
        JSONArray releases;
        try {
            releases = JSON.parseArray(response.body);
        } catch (Exception e) {
            info.status = UpdateInfo.ST_PARSE;
            info.detail = "GitHub 返回不是数组";
            return;
        }
        if (releases == null || releases.isEmpty()) {
            info.status = UpdateInfo.ST_NO_RELEASE;
            info.pageUrl = "https://github.com/" + REPO + "/releases";
            return;
        }
        pickGithub(info, releases, debugBuild);
    }

    /** 纯解析，不碰网络，方便单测 */
    static void pickGithub(UpdateInfo info, JSONArray releases, boolean debugBuild) {
        long best = -1;
        String bestUrl = null;
        long bestSize = -1;
        String bestTag = null;
        String bestBody = null;
        String newestPage = null;
        String newestTag = null;
        String newestBody = null;
        boolean sawApk = false;

        for (int i = 0; i < releases.size(); i++) {
            JSONObject release = releases.getJSONObject(i);
            if (release == null || release.getBooleanValue("draft")) {
                continue;
            }
            String page = release.getString("html_url");
            String tag = release.getString("tag_name");
            String body = release.getString("body");
            if (newestPage == null) {
                // 接口默认按创建时间倒序，第一条就是最新一次发布，兜底展示用
                newestPage = page;
                newestTag = tag;
                newestBody = body;
            }
            JSONArray assets = release.getJSONArray("assets");
            if (assets == null) {
                continue;
            }
            for (int j = 0; j < assets.size(); j++) {
                JSONObject asset = assets.getJSONObject(j);
                if (asset == null) {
                    continue;
                }
                String name = asset.getString("name");
                if (name == null || !name.toLowerCase().endsWith(".apk")) {
                    continue;
                }
                sawApk = true;
                long code = parseApkVersionCode(name);
                if (code > best) {
                    best = code;
                    bestUrl = asset.getString("browser_download_url");
                    bestSize = asset.getLongValue("size");
                    bestTag = tag;
                    bestBody = body;
                }
            }
        }

        info.pageUrl = newestPage != null ? newestPage : "https://github.com/" + REPO + "/releases";
        // 调试构建是本机签名，GitHub 上是发布签名，覆盖安装必然被系统拒掉——先把话说在前面
        info.installWillFail = debugBuild;

        if (best > 0) {
            info.remoteCode = best;
            info.remoteName = bestTag;
            info.note = bestBody;
            info.noteFormat = UpdateInfo.NOTE_MARKDOWN;
            info.downloadUrl = bestUrl;
            info.size = bestSize;
            return;
        }
        info.remoteName = newestTag;
        info.note = newestBody;
        info.noteFormat = UpdateInfo.NOTE_MARKDOWN;
        info.status = sawApk ? UpdateInfo.ST_NO_CODE : UpdateInfo.ST_NO_RELEASE;
    }

    /**
     * 从安装包文件名尾部的数字段取 versionCode，取不到返回 -1。
     * <p>
     * 版本号是九位（{@code 1 + YYMMDD + 两位序号}），但这里只要求"末尾一段是六位以上纯数字"，
     * 免得将来加前缀就把解析写死。{@code LANShare_1.3.5_dev.apk} 这种历史命名尾段是
     * {@code dev}，返回 -1，即"没标注版本号，不比"。
     * </p>
     */
    public static long parseApkVersionCode(String fileName) {
        if (fileName == null) {
            return -1;
        }
        String name = fileName.trim();
        int dot = name.toLowerCase().lastIndexOf(".apk");
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        int sep = name.lastIndexOf('_');
        if (sep < 0 || sep == name.length() - 1) {
            return -1;
        }
        String tail = name.substring(sep + 1);
        if (tail.length() < 6) {
            return -1;
        }
        for (int i = 0; i < tail.length(); i++) {
            if (tail.charAt(i) < '0' || tail.charAt(i) > '9') {
                return -1;
            }
        }
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 匿名访问限流时报的是 403 + 固定措辞，值得单独给用户一句人话，而不是"网络失败" */
    private static boolean isRateLimited(String body) {
        return body != null && body.contains("rate limit");
    }

    private static String trim(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 160 ? value.substring(0, 160) : value;
    }

    /** 官方接口的参数拼接要转义，versionName 现在只有数字和字母下划线，防的是以后改命名 */
    static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return value == null ? "" : value;
        }
    }
}
