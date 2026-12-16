package com.fgsqw.lanshare.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.dialog.UpdateDialog;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.FileUtil;
import com.fgsqw.lanshare.utils.HttpClientUtils;
import com.fgsqw.lanshare.utils.LLog;
import com.fgsqw.lanshare.utils.PrefUtil;
import com.fgsqw.lanshare.utils.StringUtils;
import com.fgsqw.lanshare.utils.ThreadUtils;
import com.fgsqw.lanshare.utils.mUtil;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 更新流程的总入口：选渠道、取信息、弹窗、下载、拉起安装。
 * <p>
 * 两个渠道只有"去哪儿问"和"怎么认版本"不同，下载与安装完全共用，所以判定一律落到
 * {@link UpdateInfo#isUpgrade()}——只认 versionCode，取不到就不比、也不假装比过。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class AppUpdater {

    private AppUpdater() {
    }

    /** 用户选的更新渠道，默认官方，和升级前的行为保持一致 */
    public static int channel(Context context) {
        return new PrefUtil(context).getInt(PreConfig.UPDATE_CHANNEL, UpdateInfo.CHANNEL_OFFICIAL);
    }

    public static void setChannel(Context context, int channel) {
        new PrefUtil(context).saveInt(PreConfig.UPDATE_CHANNEL, channel);
    }

    public static int channelNameRes(int channel) {
        return channel == UpdateInfo.CHANNEL_GITHUB
                ? R.string.update_channel_github : R.string.update_channel_official;
    }

    /**
     * 检查更新。
     *
     * @param toast      没有更新或取不到信息时是否提示（手动检查为 true，开机静默为 false）
     * @param forceShow  是否无视"忽略此版本"（关于页手动检查为 true）
     */
    public static void check(Activity activity, boolean toast, boolean forceShow) {
        final int channel = channel(activity);
        final long localCode = mUtil.getAppVersionCode(activity);
        final String localName = mUtil.getAppVersionName(activity);
        final boolean debugBuild = mUtil.isDebug(activity);
        ThreadUtils.runThread(() -> {
            UpdateInfo info = UpdateSource.fetch(channel, localCode, localName, debugBuild);
            ThreadUtils.threadUi(() -> show(activity, info, toast, forceShow));
        });
    }

    private static void show(Activity activity, UpdateInfo info, boolean toast, boolean forceShow) {
        if (activity.isFinishing()) {
            return;
        }
        if (info.status != UpdateInfo.ST_OK) {
            LLog.debug("检查更新失败: status=" + info.status + " " + info.detail);
            if (!toast) {
                // 开机静默检查：网络不通、GitHub 限流这些不该打扰人，日志里留痕即可
                return;
            }
            UpdateDialog dialog = new UpdateDialog(activity);
            dialog.setInfo(info);
            dialog.show();
            dialog.showError(activity.getString(errorRes(info)));
            bind(activity, dialog, info, null);
            return;
        }
        int ignored = new PrefUtil(activity).getInt(PreConfig.NO_UPDATE_VERSION, -1);
        if (!info.isUpgrade() || (!forceShow && info.remoteCode <= ignored)) {
            if (toast) {
                T.s(R.string.already_up_to_date);
            }
            return;
        }
        UpdateDialog dialog = new UpdateDialog(activity);
        dialog.setInfo(info);
        dialog.show();
        bind(activity, dialog, info, null);
    }

    /** 弹窗按钮和下载线程之间靠这个 Session 串起来，取消标志必须两边共用一个 */
    private static void bind(Activity activity, UpdateDialog dialog, UpdateInfo info, AtomicBoolean cancel) {
        final AtomicBoolean cancelling = cancel == null ? new AtomicBoolean(false) : cancel;
        dialog.setOnAction(action -> {
            switch (action) {
                case UpdateDialog.ACTION_UPDATE:
                    download(activity, dialog, info, cancelling);
                    break;
                case UpdateDialog.ACTION_LATER:
                    if (info.hasRemoteCode()) {
                        new PrefUtil(activity).saveInt(PreConfig.NO_UPDATE_VERSION, (int) info.remoteCode);
                    }
                    dialog.dismiss();
                    break;
                case UpdateDialog.ACTION_CANCEL_DOWNLOAD:
                    cancelling.set(true);
                    T.s(R.string.update_cancelled);
                    break;
                case UpdateDialog.ACTION_OPEN_PAGE:
                    openPage(activity, info);
                    break;
                case UpdateDialog.ACTION_RETRY:
                    dialog.dismiss();
                    check(activity, true, true);
                    break;
                default:
                    break;
            }
        });
    }

    private static void download(Activity activity, UpdateDialog dialog, UpdateInfo info,
                                 AtomicBoolean cancelling) {
        // 决定要更了就把"忽略此版本"清掉，中途失败下次开机还能再提醒
        new PrefUtil(activity).saveInt(PreConfig.NO_UPDATE_VERSION, -1);
        cancelling.set(false);
        dialog.startDownload();
        File dir = activity.getExternalCacheDir();
        if (dir == null) {
            dialog.stopDownload(activity.getString(R.string.update_download_failed, "no cache dir"));
            return;
        }
        String path = dir.getPath() + "/update.apk";
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "LANShare/" + (info.localName == null ? "?" : info.localName));
        ThreadUtils.runThread(() -> HttpClientUtils.download(info.downloadUrl, path, headers, cancelling,
                new HttpClientUtils.DownloadListener() {
                    @Override
                    public void onLength(long total) {
                        ThreadUtils.threadUi(() -> dialog.setProgress(0, total));
                    }

                    @Override
                    public void onProgress(long done, long total) {
                        ThreadUtils.threadUi(() -> dialog.setProgress(done, total));
                    }

                    @Override
                    public void onSuccess(String file, long total) {
                        ThreadUtils.threadUi(() -> {
                            dialog.stopDownload(null);
                            dialog.dismiss();
                            install(activity, file);
                        });
                    }

                    @Override
                    public void onFail(String message) {
                        ThreadUtils.threadUi(() -> dialog.stopDownload(
                                activity.getString(R.string.update_download_failed, String.valueOf(message))));
                    }
                }));
    }

    private static void install(Activity activity, String path) {
        File file = new File(path);
        if (!file.exists()) {
            LLog.debug("安装包不存在，无法安装: " + path);
            T.s(R.string.update_err_network);
            return;
        }
        FileUtil.openFile(activity, file);
    }

    private static void openPage(Activity activity, UpdateInfo info) {
        String url = info.pageUrl;
        if (StringUtils.isEmpty(url)) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        if (intent.resolveActivity(activity.getPackageManager()) == null) {
            T.s(R.string.update_no_browser);
            return;
        }
        activity.startActivity(intent);
    }

    private static int errorRes(UpdateInfo info) {
        switch (info.status) {
            case UpdateInfo.ST_RATE_LIMIT:
                return R.string.update_err_rate_limited;
            case UpdateInfo.ST_NO_RELEASE:
                return R.string.update_err_no_release;
            case UpdateInfo.ST_NO_CODE:
                return R.string.update_err_no_code;
            case UpdateInfo.ST_PARSE:
                return R.string.update_err_parse;
            default:
                return R.string.update_err_network;
        }
    }
}
