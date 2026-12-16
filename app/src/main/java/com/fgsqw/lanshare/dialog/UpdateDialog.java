package com.fgsqw.lanshare.dialog;

import android.content.Context;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseDialog;
import com.fgsqw.lanshare.update.UpdateInfo;
import com.fgsqw.lanshare.utils.FileUtil;
import com.fgsqw.lanshare.utils.StringUtils;

/**
 * 更新弹窗。
 * <p>
 * 一次对话里要能回答四个问题：从哪个渠道更、更到哪个版本（versionName + versionCode）、更新了什么、
 * 下载进行到哪了。所以下载进度、失败重试、"未标注版本号"的说明都收在这同一块里，不再另开一个
 * 系统 ProgressDialog——那个既不能取消也没有失败回调，GitHub 偶尔断流时会一直转圈。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public class UpdateDialog extends BaseDialog {

    public static final int ACTION_UPDATE = 1;
    public static final int ACTION_LATER = 2;
    public static final int ACTION_OPEN_PAGE = 3;
    public static final int ACTION_CANCEL_DOWNLOAD = 4;
    public static final int ACTION_RETRY = 5;

    private TextView title;
    private TextView from;
    private TextView to;
    private TextView meta;
    private TextView note;
    private LinearLayout progressArea;
    private ProgressBar progress;
    private TextView progressText;
    private TextView warn;
    private LinearLayout layoutLeft;
    private LinearLayout layoutMid;
    private LinearLayout layoutRight;
    private TextView textLeft;
    private TextView textMid;
    private TextView textRight;

    private UpdateInfo info;
    private boolean downloading;
    private boolean fetchFailed;
    private OnAction onAction;

    public UpdateDialog(@NonNull Context context) {
        super(context, R.style.AlertDialogTheme);
    }

    public void setInfo(UpdateInfo info) {
        this.info = info;
        if (isShowing()) {
            render();
        }
    }

    public void setOnAction(OnAction listener) {
        this.onAction = listener;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setContentView(R.layout.dialog_update);

        Window window = getWindow();
        if (window != null) {
            DisplayMetrics metrics = getContext().getResources().getDisplayMetrics();
            // 比常规确认页更宽一档：这里要塞版本对照、大小、更新说明和进度，85% 的宽度
            // 放 Markdown 说明基本两三行就见底了
            window.setLayout((int) (metrics.widthPixels * 0.93f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        title = findViewById(R.id.update_title);
        from = findViewById(R.id.update_from);
        to = findViewById(R.id.update_to);
        meta = findViewById(R.id.update_meta);
        note = findViewById(R.id.update_note);
        progressArea = findViewById(R.id.update_progress_area);
        progress = findViewById(R.id.update_progress);
        progressText = findViewById(R.id.update_progress_text);
        warn = findViewById(R.id.update_warn);
        layoutLeft = findViewById(R.id.update_layout_left);
        layoutMid = findViewById(R.id.update_layout_mid);
        layoutRight = findViewById(R.id.update_layout_right);
        textLeft = findViewById(R.id.update_text_left);
        textMid = findViewById(R.id.update_text_mid);
        textRight = findViewById(R.id.update_text_right);

        note.setMovementMethod(new ScrollingMovementMethod());
        layoutLeft.setOnClickListener(v -> fire(downloading ? ACTION_CANCEL_DOWNLOAD : ACTION_LATER));
        layoutMid.setOnClickListener(v -> fire(ACTION_OPEN_PAGE));
        layoutRight.setOnClickListener(v -> fire(downloading || fetchFailed ? ACTION_RETRY : ACTION_UPDATE));
        render();
    }

    private void fire(int action) {
        if (onAction != null) {
            onAction.onAction(action);
        }
    }

    private void render() {
        if (info == null || title == null) {
            return;
        }
        boolean github = info.channel == UpdateInfo.CHANNEL_GITHUB;
        title.setText(github ? R.string.update_found_title_github : R.string.update_found_title);
        from.setText(versionLabel(info.localName, info.localCode));
        to.setText(StringUtils.isEmpty(info.remoteName)
                ? String.valueOf(info.remoteCode)
                : versionLabel(info.remoteName, info.remoteCode));
        meta.setText(getContext().getString(github ? R.string.update_meta_github : R.string.update_meta_official,
                info.size > 0 ? FileUtil.computeSize(info.size) : getContext().getString(R.string.update_size_unknown)));
        CharSequence body = noteText(info);
        note.setText(body);
        note.setVisibility(body == null || body.length() == 0 ? View.GONE : View.VISIBLE);
        layoutMid.setVisibility(github && !StringUtils.isEmpty(info.pageUrl) ? View.VISIBLE : View.GONE);
        textMid.setText(R.string.update_open_page);
        // 强制更新不给"稍后"，和官方渠道原有语义一致
        textLeft.setText(R.string.update_later);
        layoutLeft.setVisibility(info.forceUpdate && !downloading ? View.GONE : View.VISIBLE);
        setCancelable(!info.forceUpdate);
        textRight.setText(R.string.update);
        progressArea.setVisibility(downloading ? View.VISIBLE : View.GONE);
        // 只在非下载态、且确实装不上时占一行，否则把位置留给说明和进度
        boolean showWarn = !downloading && info.installWillFail;
        warn.setVisibility(showWarn ? View.VISIBLE : View.GONE);
        if (showWarn) {
            warn.setText(R.string.update_warn_debug_signature);
        }
    }

    /** 进入下载态：按钮换成取消，右侧留空，说明区让位给进度 */
    public void startDownload() {
        downloading = true;
        fetchFailed = false;
        if (progress == null) {
            return;
        }
        progress.setProgress(0);
        progressText.setText(R.string.update_connecting);
        render();
        progressArea.setVisibility(View.VISIBLE);
        textLeft.setText(R.string.update_cancel_download);
        layoutLeft.setVisibility(View.VISIBLE);
        layoutRight.setVisibility(View.GONE);
    }

    public void setProgress(long done, long total) {
        if (progress == null) {
            return;
        }
        if (total > 0) {
            int percent = (int) (done * 100 / total);
            progress.setIndeterminate(false);
            progress.setProgress(percent);
            progressText.setText(getContext().getString(R.string.update_progress_fmt,
                    percent + "%", FileUtil.computeSize(done), FileUtil.computeSize(total)));
        } else {
            // 服务端没给 Content-Length：只能显示已下载量，进度条改不确定态，别画一个假百分比
            progress.setIndeterminate(true);
            progressText.setText(getContext().getString(R.string.update_progress_unknown,
                    FileUtil.computeSize(done)));
        }
    }

    /** 退出下载态。detail 为空表示成功（随即拉起系统安装页，弹窗自己关） */
    public void stopDownload(String detail) {
        downloading = false;
        if (progress == null) {
            return;
        }
        progressArea.setVisibility(View.GONE);
        layoutRight.setVisibility(View.VISIBLE);
        textRight.setText(StringUtils.isEmpty(detail) ? R.string.update : R.string.update_retry);
        textLeft.setText(R.string.update_later);
        layoutLeft.setVisibility(View.VISIBLE);
        if (!StringUtils.isEmpty(detail)) {
            warn.setVisibility(View.VISIBLE);
            warn.setText(detail);
        } else {
            render();
        }
    }

    /** 失败但不必拉起重试的场景（比如压根没取到信息） */
    public void showError(String message) {
        downloading = false;
        // 这时连下载地址都没有，右侧再走"更新"就成空下载了，标记出来让它改走重新检查
        fetchFailed = true;
        if (progress == null) {
            return;
        }
        progressArea.setVisibility(View.GONE);
        warn.setVisibility(View.VISIBLE);
        warn.setText(message);
        textLeft.setText(R.string.cancel);
        textRight.setText(R.string.update_retry);
    }

    private String versionLabel(String name, long code) {
        if (code > 0) {
            return name + " · " + code;
        }
        // GitHub 上历史包没在文件名里写版本号，这里就只报名字，不假装比过
        return name == null ? "?" : name;
    }

    private CharSequence noteText(UpdateInfo source) {
        String raw = source.note;
        if (StringUtils.isEmpty(raw)) {
            return "";
        }
        if (source.noteFormat == UpdateInfo.NOTE_HTML) {
            return html(raw);
        }
        if (source.noteFormat == UpdateInfo.NOTE_MARKDOWN) {
            return markdown(raw);
        }
        return raw;
    }

    @SuppressWarnings("deprecation")
    private static CharSequence html(String source) {
        return android.text.Html.fromHtml(source);
    }

    /**
     * GitHub 的发布说明是 Markdown。项目里没有 markdown 渲染库，也不想为一个弹窗引一个，
     * 这里只做把噪声字符去掉、把层级留住的轻量转换：井号标题、星号加粗、反引号、列表符号、链接。
     */
    static CharSequence markdown(String source) {
        String text = source.replace("\r\n", "\n").replace('\r', '\n');
        text = text.replaceAll("(?m)^```.*$", "");
        text = text.replaceAll("!\\[([^\\]]*)]\\([^)]*\\)", "$1");
        text = text.replaceAll("\\[([^\\]]*)]\\([^)]*\\)", "$1");
        text = text.replaceAll("(?m)^#{1,6}\\s*", "");
        text = text.replaceAll("(\\*\\*|__|\\*|`)", "");
        text = text.replaceAll("(?m)^\\s*[-*+]\\s+", "• ");
        text = text.replaceAll("\\n{3,}", "\n\n");
        return text.trim();
    }

    public interface OnAction {
        void onAction(int action);
    }
}
