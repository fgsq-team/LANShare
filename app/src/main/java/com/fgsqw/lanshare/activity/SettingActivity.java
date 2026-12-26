package com.fgsqw.lanshare.activity;

import android.annotation.SuppressLint;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.view.View;

import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.button.MaterialButton;

import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseActivity;
import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.dialog.EditTextDialog;
import com.fgsqw.lanshare.dialog.InfoDialog;
import com.fgsqw.lanshare.input.RemoteKeyboard;
import com.fgsqw.lanshare.pojo.StorageInfo;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.service.discovery.DiscoveryMode;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.AESUtils;
import com.fgsqw.lanshare.utils.CastAuth;
import com.fgsqw.lanshare.utils.LanguageUtils;
import com.fgsqw.lanshare.utils.LLog;
import com.fgsqw.lanshare.utils.PermissionsUtils;
import com.fgsqw.lanshare.utils.PrefUtil;
import com.fgsqw.lanshare.utils.StorageUtils;
import com.fgsqw.lanshare.utils.ThreadUtils;
import com.fgsqw.lanshare.update.AppUpdater;
import com.fgsqw.lanshare.web.LHttpServer;

import java.io.File;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class SettingActivity extends BaseActivity implements View.OnClickListener, CompoundButton.OnCheckedChangeListener,
        SeekBar.OnSeekBarChangeListener {

    public static final int SETTING_REQUEST_CODE = 0x0000f01e; // Only use bottom 16 bits
    private static final int REQUEST_PICK_SAVE_PATH = 0x0000f01f;

    ImageView setting_exit_img;
    LinearLayout setting_dev_name;
    LinearLayout setting_save_path;
    MaterialButton btn_choose_save_path;
    LinearLayout setting_message_key;
    LinearLayout setting_save_message;
    LinearLayout setting_not_recv_dialog;
    LinearLayout setting_open_media_internal_player;
    LinearLayout setting_media_select_model;
    LinearLayout setting_check_show_hidden_files;
    LinearLayout setting_overwrite_existing_file;
    LinearLayout setting_tcp_port;
    LinearLayout setting_udp_port;
    LinearLayout setting_auto_start;
    LinearLayout setting_receive_broadcast_messages;
    LinearLayout setting_broadcast_message;
    LinearLayout setting_send_mute;
    LinearLayout setting_receivce_mute;
    LinearLayout setting_enc_data;
    LinearLayout setting_web_service;
    LinearLayout setting_sync_notification;
    LinearLayout setting_web_service_open;
    LinearLayout setting_message_notification;
    LinearLayout setting_save_files_category_path;
    LinearLayout setting_media_sync;
    LinearLayout setting_save_files_path;
    LinearLayout setting_default_select_only_one_device;
    LinearLayout setting_theme; // 添加主题设置项
    LinearLayout setting_language; // 语言设置项
    LinearLayout setting_update_channel; // 更新渠道（官方 / GitHub 开发版）
    LinearLayout setting_discovery_mode; // 设备搜索模式
    LinearLayout setting_cast_keep_alive; // 被控方录屏授权保活时长
    LinearLayout setting_cast_trust; // 免确认投屏的设备白名单
    LinearLayout setting_remote_keyboard; // 远程键盘（输入法）通道
    LinearLayout setting_web_client_manager; // 网页客户端管理（从侧边栏挪进来）
    LinearLayout setting_media_client_manager; // 媒体共享管理（从侧边栏挪进来）

    Switch setting_not_recv_dialog_switch;
    Switch setting_open_media_switch;
    Switch setting_media_select_model_switch;
    Switch setting_save_message_switch;
    Switch setting_save_to_gallery_switch;
    Switch setting_show_hidden_files_switch;
    Switch setting_auto_start_switch;
    Switch setting_receive_broadcast_messages_switch;
    Switch setting_broadcast_message_switch;
    Switch setting_send_mute_switch;
    Switch setting_receivce_mute_switch;
    Switch setting_enc_data_switch;
    Switch setting_web_service_switch;
    Switch setting_sync_notification_switch;
    Switch setting_web_service_open_switch;
    Switch setting_message_notification_switch;
    Switch setting_save_files_path_switch;
    Switch setting_save_files_category_path_switch;
    Switch setting_media_sync_switch;
    Switch setting_default_select_only_one_device_switch;
    Switch setting_overwrite_existing_file_switch;
    SeekBar setting_activity_top_margin_seekbar;

    TextView tv_dev_name;
    TextView tv_recv_file_path;
    TextView tv_message_key;
    TextView tv_tcp_port;
    TextView tv_udp_port;
    TextView setting_activity_top_margin_num;
    TextView tv_theme; // 添加主题显示文本
    TextView tv_language; // 语言显示文本
    TextView tv_update_channel; // 更新渠道显示文本
    TextView tv_discovery_mode; // 设备搜索模式显示文本
    TextView tv_cast_keep_alive;
    TextView tv_cast_trust;
    TextView tv_remote_keyboard;

    // ====== 一级分类导航 ======
    TextView setting_title;
    ScrollView setting_scroll;
    View setting_category_list;
    final List<View> settingGroups = new ArrayList<>();
    View currentGroup;

    // ====== 设置搜索 ======
    View settingSearchArea;
    EditText settingSearchInput;
    View settingSearchClear;
    TextView settingSearchStatus;
    View settingSearchEmpty;
    boolean searching;

    PrefUtil prefUtil;
    boolean portUpdate = false;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_setting);
        prefUtil = App.getPrefUtil();
        initView();
        initData();
        initCategories();
    }

    public void initView() {
        setting_exit_img = bind(R.id.page_toolbar_back);
        setting_dev_name = bind(R.id.setting_dev_name);
        setting_save_path = bind(R.id.setting_save_path);
        btn_choose_save_path = bind(R.id.btn_choose_save_path);
        setting_message_key = bind(R.id.setting_message_key);
        setting_save_message = bind(R.id.setting_save_message);
        setting_not_recv_dialog = bind(R.id.setting_not_recv_dialog);
        setting_open_media_internal_player = bind(R.id.setting_open_media_internal_player);
        setting_media_select_model = bind(R.id.setting_media_select_model);
        setting_media_select_model = bind(R.id.setting_media_select_model);
        setting_check_show_hidden_files = bind(R.id.setting_check_show_hidden_files);
        setting_overwrite_existing_file = bind(R.id.setting_overwrite_existing_file);
        setting_tcp_port = bind(R.id.setting_tcp_port);
        setting_udp_port = bind(R.id.setting_udp_port);
        setting_auto_start = bind(R.id.setting_auto_start);
        setting_receive_broadcast_messages = bind(R.id.setting_receive_broadcast_messages);
        setting_broadcast_message = bind(R.id.setting_broadcast_message);
        setting_send_mute = bind(R.id.setting_send_mute);
        setting_receivce_mute = bind(R.id.setting_receivce_mute);
        setting_enc_data = bind(R.id.setting_enc_data);
        setting_web_service = bind(R.id.setting_web_service);
        setting_sync_notification = bind(R.id.setting_sync_notification);
        setting_web_service_open = bind(R.id.setting_web_service_open);
        setting_message_notification = bind(R.id.setting_message_notification);
        setting_save_files_path = bind(R.id.setting_save_files_path);
        setting_save_files_category_path = bind(R.id.setting_save_files_category_path);
        setting_media_sync = bind(R.id.setting_media_sync);
        setting_default_select_only_one_device = bind(R.id.setting_default_select_only_one_device);
        setting_theme = bind(R.id.setting_theme); // 绑定主题设置项
        setting_language = bind(R.id.setting_language);
        setting_update_channel = bind(R.id.setting_update_channel);
        setting_discovery_mode = bind(R.id.setting_discovery_mode);
        setting_cast_keep_alive = bind(R.id.setting_cast_keep_alive);
        setting_cast_trust = bind(R.id.setting_cast_trust);
        setting_remote_keyboard = bind(R.id.setting_remote_keyboard);
        setting_web_client_manager = bind(R.id.setting_web_client_manager);
        setting_media_client_manager = bind(R.id.setting_media_client_manager);

        setting_not_recv_dialog_switch = bind(R.id.setting_not_recv_dialog_switch);
        setting_open_media_switch = bind(R.id.setting_open_media_switch);
        setting_media_select_model_switch = bind(R.id.setting_media_select_model_switch);
        setting_save_message_switch = bind(R.id.setting_save_message_switch);
        setting_save_to_gallery_switch = bind(R.id.setting_save_to_gallery_switch);
        setting_show_hidden_files_switch = bind(R.id.setting_show_hidden_files_switch);
        setting_auto_start_switch = bind(R.id.setting_auto_start_switch);
        setting_receive_broadcast_messages_switch = bind(R.id.setting_receive_broadcast_messages_switch);
        setting_broadcast_message_switch = bind(R.id.setting_broadcast_message_switch);
        setting_send_mute_switch = bind(R.id.setting_send_mute_switch);
        setting_receivce_mute_switch = bind(R.id.setting_receivce_mute_switch);
        setting_enc_data_switch = bind(R.id.setting_enc_data_switch);
        setting_web_service_switch = bind(R.id.setting_web_service_switch);
        setting_sync_notification_switch = bind(R.id.setting_sync_notification_switch);
        setting_web_service_open_switch = bind(R.id.setting_web_service_open_switch);
        setting_message_notification_switch = bind(R.id.setting_message_notification_switch);
        setting_save_files_path_switch = bind(R.id.setting_save_files_path_switch);
        setting_save_files_category_path_switch = bind(R.id.setting_save_files_category_path_switch);
        setting_media_sync_switch = bind(R.id.setting_media_sync_switch);
        setting_default_select_only_one_device_switch = bind(R.id.setting_default_select_only_one_device_switch);
        setting_overwrite_existing_file_switch = bind(R.id.setting_overwrite_existing_file_switch);

        setting_activity_top_margin_seekbar = bind(R.id.setting_activity_top_margin_seekbar);
        tv_dev_name = bind(R.id.tv_dev_name);
        tv_recv_file_path = bind(R.id.tv_recv_file_path);
        tv_message_key = bind(R.id.tv_message_key);
        tv_tcp_port = bind(R.id.tv_tcp_port);
        tv_udp_port = bind(R.id.tv_udp_port);
        tv_theme = bind(R.id.tv_theme); // 绑定主题显示文本
        tv_language = bind(R.id.tv_language);
        tv_update_channel = bind(R.id.tv_update_channel);
        tv_discovery_mode = bind(R.id.tv_discovery_mode);
        tv_cast_keep_alive = bind(R.id.tv_cast_keep_alive);
        tv_cast_trust = bind(R.id.tv_cast_trust);
        tv_remote_keyboard = bind(R.id.tv_remote_keyboard);

        setting_activity_top_margin_num = bind(R.id.setting_activity_top_margin_num);

        setting_exit_img.setOnClickListener(this);
        setting_dev_name.setOnClickListener(this);
        setting_save_path.setOnClickListener(this);
        btn_choose_save_path.setOnClickListener(this);
        setting_message_key.setOnClickListener(this);
        setting_save_message.setOnClickListener(this);
        setting_not_recv_dialog.setOnClickListener(this);
        setting_open_media_internal_player.setOnClickListener(this);
        setting_media_select_model.setOnClickListener(this);
        setting_check_show_hidden_files.setOnClickListener(this);
        setting_overwrite_existing_file.setOnClickListener(this);
        setting_tcp_port.setOnClickListener(this);
        setting_udp_port.setOnClickListener(this);
        setting_auto_start.setOnClickListener(this);
        setting_receive_broadcast_messages.setOnClickListener(this);
        setting_broadcast_message.setOnClickListener(this);
        setting_send_mute.setOnClickListener(this);
        setting_receivce_mute.setOnClickListener(this);
        setting_enc_data.setOnClickListener(this);
        setting_web_service.setOnClickListener(this);
        setting_sync_notification.setOnClickListener(this);
        setting_web_service_open.setOnClickListener(this);
        setting_message_notification.setOnClickListener(this);
        setting_save_files_path.setOnClickListener(this);
        setting_save_files_category_path.setOnClickListener(this);
        setting_media_sync.setOnClickListener(this);
        setting_default_select_only_one_device.setOnClickListener(this);
        setting_theme.setOnClickListener(this); // 设置主题项点击监听
        setting_language.setOnClickListener(this);
        setting_update_channel.setOnClickListener(this);
        setting_discovery_mode.setOnClickListener(this);
        setting_cast_keep_alive.setOnClickListener(this);
        setting_cast_trust.setOnClickListener(this);
        setting_remote_keyboard.setOnClickListener(this);
        setting_web_client_manager.setOnClickListener(this);
        setting_media_client_manager.setOnClickListener(this);

        setting_not_recv_dialog_switch.setOnCheckedChangeListener(this);
        setting_open_media_switch.setOnCheckedChangeListener(this);
        setting_media_select_model_switch.setOnCheckedChangeListener(this);
        setting_save_message_switch.setOnCheckedChangeListener(this);
        setting_save_to_gallery_switch.setOnCheckedChangeListener(this);
        setting_show_hidden_files_switch.setOnCheckedChangeListener(this);
        setting_auto_start_switch.setOnCheckedChangeListener(this);
        setting_receive_broadcast_messages_switch.setOnCheckedChangeListener(this);
        setting_broadcast_message_switch.setOnCheckedChangeListener(this);
        setting_send_mute_switch.setOnCheckedChangeListener(this);
        setting_receivce_mute_switch.setOnCheckedChangeListener(this);
        setting_enc_data_switch.setOnCheckedChangeListener(this);
        setting_web_service_switch.setOnCheckedChangeListener(this);
        setting_sync_notification_switch.setOnCheckedChangeListener(this);
        setting_web_service_open_switch.setOnCheckedChangeListener(this);
        setting_message_notification_switch.setOnCheckedChangeListener(this);
        setting_save_files_path_switch.setOnCheckedChangeListener(this);
        setting_save_files_category_path_switch.setOnCheckedChangeListener(this);
        setting_media_sync_switch.setOnCheckedChangeListener(this);
        setting_default_select_only_one_device_switch.setOnCheckedChangeListener(this);
        setting_overwrite_existing_file_switch.setOnCheckedChangeListener(this);

        setting_activity_top_margin_seekbar.setOnSeekBarChangeListener(this);

    }

    /**
     * 一级分类：首页只展示 7 个分类，点进去才展开对应的条目。
     * 条目本身仍然在同一个 Activity 里（各分类布局用 include 挂进来），
     * 所以 bind() 和原有的监听器注册逻辑都不用动。
     * 33 个条目光靠翻分类不好找，所以顺带把搜索框接上，见 initSearch()。
     */
    private void initCategories() {
        setting_title = bind(R.id.page_toolbar_title);
        setting_scroll = bind(R.id.setting_scroll);
        setting_category_list = bind(R.id.setting_category_list);
        settingGroups.add(bind(R.id.setting_group_general));
        settingGroups.add(bind(R.id.setting_group_network));
        settingGroups.add(bind(R.id.setting_group_cast));
        settingGroups.add(bind(R.id.setting_group_media));
        settingGroups.add(bind(R.id.setting_group_file));
        settingGroups.add(bind(R.id.setting_group_broadcast));
        settingGroups.add(bind(R.id.setting_group_share));
        bind(R.id.setting_cat_general).setOnClickListener(this);
        bind(R.id.setting_cat_network).setOnClickListener(this);
        bind(R.id.setting_cat_cast).setOnClickListener(this);
        bind(R.id.setting_cat_media).setOnClickListener(this);
        bind(R.id.setting_cat_file).setOnClickListener(this);
        bind(R.id.setting_cat_broadcast).setOnClickListener(this);
        bind(R.id.setting_cat_share).setOnClickListener(this);
        initSearch();
        showCategoryList();
    }

    private void initSearch() {
        settingSearchArea = bind(R.id.setting_search_area);
        settingSearchInput = bind(R.id.setting_search_input);
        settingSearchClear = bind(R.id.setting_search_clear);
        settingSearchStatus = bind(R.id.setting_search_status);
        settingSearchEmpty = bind(R.id.setting_search_empty);
        settingSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applySearch(s == null ? "" : s.toString());
            }
        });
        settingSearchInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard();
                return true;
            }
            return false;
        });
        settingSearchClear.setOnClickListener(v -> {
            settingSearchInput.setText("");
            settingSearchInput.requestFocus();
        });
    }

    /**
     * 即时过滤：把 7 个分组里的条目按关键词命中数收拢，整组无命中就藏掉整组。
     * 关键词按空格分词，全部命中才算命中（"投屏 声音" 能找到"投屏声音"这类条目）。
     */
    private void applySearch(String raw) {
        String query = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (query.isEmpty()) {
            exitSearch();
            return;
        }
        boolean entered = !searching;
        searching = true;
        settingSearchArea.setVisibility(View.VISIBLE);
        setting_category_list.setVisibility(View.GONE);
        settingSearchClear.setVisibility(View.VISIBLE);
        int hits = 0;
        for (View group : settingGroups) {
            int count = filterGroup(group, query);
            hits += count;
            group.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
            View header = group.findViewById(R.id.setting_group_header);
            if (header != null) {
                header.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
            }
        }
        settingSearchStatus.setVisibility(hits > 0 ? View.VISIBLE : View.GONE);
        settingSearchStatus.setText(getString(R.string.setting_search_results, hits));
        settingSearchEmpty.setVisibility(hits > 0 ? View.GONE : View.VISIBLE);
        if (entered) {
            setting_scroll.scrollTo(0, 0);
        }
    }

    /** 命中数：条目（含标题、说明和当前值）匹配则留下，分隔线只在两侧都留条目时才显示 */
    private int filterGroup(View group, String query) {
        LinearLayout host = rowHost(group);
        if (host == null) {
            return 0;
        }
        String[] words = query.split("\\s+");
        int count = host.getChildCount();
        boolean[] keep = new boolean[count];
        int hits = 0;
        for (int i = 0; i < count; i++) {
            View child = host.getChildAt(i);
            if (child.getId() == View.NO_ID || !(child instanceof ViewGroup)) {
                continue;
            }
            String text = rowText(child).toLowerCase(Locale.ROOT);
            boolean matched = true;
            for (String word : words) {
                if (!text.contains(word)) {
                    matched = false;
                    break;
                }
            }
            keep[i] = matched;
            child.setVisibility(matched ? View.VISIBLE : View.GONE);
            if (matched) {
                hits++;
            }
        }
        for (int i = 0; i < count; i++) {
            View child = host.getChildAt(i);
            if (child instanceof ViewGroup || child.getId() != View.NO_ID) {
                continue;
            }
            boolean left = i > 0 && keep[i - 1];
            boolean right = i + 1 < count && keep[i + 1];
            child.setVisibility(left && right ? View.VISIBLE : View.GONE);
        }
        return hits;
    }

    /** 退出搜索态：恢复所有条目和分隔线，回到分类首页或原先打开的那个分类 */
    private void exitSearch() {
        if (!searching) {
            settingSearchClear.setVisibility(View.GONE);
            return;
        }
        searching = false;
        for (View group : settingGroups) {
            restoreGroup(group);
            View header = group.findViewById(R.id.setting_group_header);
            if (header != null) {
                header.setVisibility(View.GONE);
            }
            group.setVisibility(View.GONE);
        }
        settingSearchStatus.setVisibility(View.GONE);
        settingSearchEmpty.setVisibility(View.GONE);
        settingSearchClear.setVisibility(View.GONE);
        if (currentGroup != null) {
            currentGroup.setVisibility(View.VISIBLE);
            setting_category_list.setVisibility(View.GONE);
        } else {
            showCategoryList();
        }
    }

    private void restoreGroup(View group) {
        LinearLayout host = rowHost(group);
        if (host == null) {
            return;
        }
        for (int i = 0; i < host.getChildCount(); i++) {
            host.getChildAt(i).setVisibility(View.VISIBLE);
        }
    }

    /** 分组根节点 → 卡片 → 装条目的那个 LinearLayout */
    private LinearLayout rowHost(View group) {
        if (!(group instanceof ViewGroup)) {
            return null;
        }
        ViewGroup root = (ViewGroup) group;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof ViewGroup && ((ViewGroup) child).getChildCount() > 0
                    && ((ViewGroup) child).getChildAt(0) instanceof LinearLayout) {
                return (LinearLayout) ((ViewGroup) child).getChildAt(0);
            }
        }
        return null;
    }

    private StringBuilder textBuffer;

    private String rowText(View row) {
        if (textBuffer == null) {
            textBuffer = new StringBuilder(128);
        }
        textBuffer.setLength(0);
        appendText(row, textBuffer);
        return textBuffer.toString();
    }

    private void appendText(View view, StringBuilder out) {
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && text.length() > 0) {
                out.append(text).append(' ');
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                appendText(group.getChildAt(i), out);
            }
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(settingSearchInput.getWindowToken(), 0);
        }
    }

    private void clearSearch() {
        if (settingSearchInput != null && settingSearchInput.getText().length() > 0) {
            // 清空会触发 afterTextChanged → exitSearch()，这里不用重复收尾
            settingSearchInput.setText("");
            return;
        }
        if (searching) {
            exitSearch();
        }
    }

    private void openGroup(int groupId, int titleRes) {
        View group = bind(groupId);
        if (group == null) {
            return;
        }
        clearSearch();
        hideSearchArea();
        currentGroup = group;
        setting_category_list.setVisibility(View.GONE);
        for (View item : settingGroups) {
            item.setVisibility(item == group ? View.VISIBLE : View.GONE);
        }
        setting_title.setText(getString(titleRes));
        setting_scroll.scrollTo(0, 0);
    }

    private void showCategoryList() {
        currentGroup = null;
        if (settingSearchArea != null) {
            settingSearchArea.setVisibility(View.VISIBLE);
        }
        setting_category_list.setVisibility(View.VISIBLE);
        for (View item : settingGroups) {
            item.setVisibility(View.GONE);
        }
        setting_title.setText(getString(R.string.setting));
        setting_scroll.scrollTo(0, 0);
    }

    private void hideSearchArea() {
        if (settingSearchArea != null) {
            settingSearchArea.setVisibility(View.GONE);
        }
        if (settingSearchInput != null) {
            hideKeyboard();
        }
    }

    @SuppressLint("SetTextI18n")
    public void initData() {
        tv_dev_name.setText(prefUtil.getString(PreConfig.USER_NAME));
        tv_recv_file_path.setText(prefUtil.getString(PreConfig.FILE_PATH, Config.FILE_SAVE_PATH));
        String s = prefUtil.getString(PreConfig.MESSAGE_KEY, Config.DEFAULT_MESSAGE_KEY);
        String decrypt = null;
        try {
            decrypt = AESUtils.decrypt(s, Config.KEY);
            tv_message_key.setText(decrypt);
        } catch (Exception e) {
            LLog.error("error:", e);
        }
        // 语言项显示当前生效的选择
        tv_language.setText(LanguageUtils.labelOf(this, prefUtil.getInt(PreConfig.LANGUAGE, LanguageUtils.MODE_SYSTEM)));
        // 更新渠道显示当前值，切换后由 showUpdateChannelDialog 刷新
        tv_update_channel.setText(getString(AppUpdater.channelNameRes(AppUpdater.channel(this))));
        // 设置当前主题显示文本
        int themeMode = prefUtil.getInt(PreConfig.THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        switch (themeMode) {
            case AppCompatDelegate.MODE_NIGHT_YES:
                tv_theme.setText(R.string.dark_theme);
                break;
            case AppCompatDelegate.MODE_NIGHT_NO:
                tv_theme.setText(R.string.light_theme);
                break;
            case 3: // 翠绿主题
                tv_theme.setText(R.string.emerald_theme);
                break;
            default:
                tv_theme.setText(R.string.follow_system);
                break;
        }
        tv_discovery_mode.setText(discoveryModeLabel(DiscoveryMode.read(this)));
        tv_cast_keep_alive.setText(castKeepAliveLabel(CastAuth.keepAliveMinutes(this)));
        tv_cast_trust.setText(castTrustLabel());
        refreshKeyboardState();
        setting_not_recv_dialog_switch.setChecked(prefUtil.getBoolean(PreConfig.NOT_RECV_DIALOG, true));
        setting_open_media_switch.setChecked(prefUtil.getBoolean(PreConfig.POEN_MEDIA_PLAYER, true));
        setting_media_select_model_switch.setChecked(prefUtil.getBoolean(PreConfig.MEDIA_SELECT_MODEL, false));
        setting_save_message_switch.setChecked(prefUtil.getBoolean(PreConfig.SAVE_MESSAGE, true));
        setting_save_to_gallery_switch.setChecked(prefUtil.getBoolean(PreConfig.SAVE_TO_GALLERY, true));
        setting_show_hidden_files_switch.setChecked(prefUtil.getBoolean(PreConfig.SHOW_HIDDEN_FILES, false));
        setting_auto_start_switch.setChecked(prefUtil.getBoolean(PreConfig.AUTO_START, false));
        setting_receive_broadcast_messages_switch.setChecked(prefUtil.getBoolean(PreConfig.RECEIVE_BROADCAST_MESSAGES, false));
        setting_broadcast_message_switch.setChecked(prefUtil.getBoolean(PreConfig.BROADCAST_MESSASGE, false));
        setting_send_mute_switch.setChecked(prefUtil.getBoolean(PreConfig.SEND_MUTE, false));
        setting_receivce_mute_switch.setChecked(prefUtil.getBoolean(PreConfig.RECEIVE_MUTE, false));
        setting_enc_data_switch.setChecked(prefUtil.getBoolean(PreConfig.ENC_DATA, false));
        setting_web_service_switch.setChecked(prefUtil.getBoolean(PreConfig.WEB_SERCICE, true));
        setting_web_service_open_switch.setChecked(prefUtil.getBoolean(PreConfig.WEB_OPEN, false));
        setting_web_service_open_switch.setChecked(prefUtil.getBoolean(PreConfig.WEB_OPEN, false));
        setting_sync_notification_switch.setChecked(PermissionsUtils.hasNotificationPermission(this) && prefUtil.getBoolean(PreConfig.SYNC_NOTIFICATION, false));
        setting_message_notification_switch.setChecked(prefUtil.getBoolean(PreConfig.MESSAGE_NOTIFICAION, false));
        setting_save_files_path_switch.setChecked(prefUtil.getBoolean(PreConfig.S_LAST_FILE_PATH, false));
        setting_save_files_category_path_switch.setChecked(prefUtil.getBoolean(PreConfig.SAVE_FILES_CATEGORY, false));
        setting_media_sync_switch.setChecked(prefUtil.getBoolean(PreConfig.MEDIA_SYNC, false));
        setting_default_select_only_one_device_switch.setChecked(prefUtil.getBoolean(PreConfig.DEFAULT_SELECT_ONLY_ONE_DEVICE, true));
        setting_overwrite_existing_file_switch.setChecked(prefUtil.getBoolean(PreConfig.OVERWRITE_EXISTING_FILE, false));
        tv_tcp_port.setText(String.valueOf(prefUtil.getInt(PreConfig.TCP_PORT, Config.DEFAULT_FILE_SERVER_PORT)));
        tv_udp_port.setText(String.valueOf(prefUtil.getInt(PreConfig.UDP_PORT, Config.DEFAULT_UDP_PORT)));
        setting_activity_top_margin_seekbar.setProgress(prefUtil.getInt(PreConfig.ACTIVITY_TOP_MARGIN, 0));
        setting_activity_top_margin_num.setText(String.valueOf(setting_activity_top_margin_seekbar.getProgress()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统输入法设置回来时，通道可能已经变了
        refreshKeyboardState();
    }

    /** 远程键盘当前能做到什么程度，决定这行该提示用户做什么 */
    private void refreshKeyboardState() {
        String channel = RemoteKeyboard.status(this);
        if (RemoteKeyboard.CHANNEL_IME.equals(channel)) {
            tv_remote_keyboard.setText(R.string.kb_channel_ime);
        } else if (RemoteKeyboard.CHANNEL_NODE.equals(channel)) {
            tv_remote_keyboard.setText(R.string.kb_channel_node);
        } else {
            tv_remote_keyboard.setText(R.string.kb_channel_none);
        }
    }

    @SuppressLint("NonConstantResourceId")
    @Override
    public void onClick(View v) {
        switch (v.getId()) {
            case R.id.page_toolbar_back: {
                // 已经在某个分类里时先回分类首页；退出时走 onBackPressed 把 portUpdate 带回调用方
                onBackPressed();
                break;
            }
            case R.id.setting_cat_general: {
                openGroup(R.id.setting_group_general, R.string.setting_cat_general);
                break;
            }
            case R.id.setting_cat_network: {
                openGroup(R.id.setting_group_network, R.string.setting_cat_network);
                break;
            }
            case R.id.setting_cat_cast: {
                openGroup(R.id.setting_group_cast, R.string.setting_cat_cast);
                break;
            }
            case R.id.setting_cat_media: {
                openGroup(R.id.setting_group_media, R.string.setting_cat_media);
                break;
            }
            case R.id.setting_cat_file: {
                openGroup(R.id.setting_group_file, R.string.setting_cat_file);
                break;
            }
            case R.id.setting_cat_broadcast: {
                openGroup(R.id.setting_group_broadcast, R.string.setting_cat_broadcast);
                break;
            }
            case R.id.setting_cat_share: {
                openGroup(R.id.setting_group_share, R.string.setting_cat_share);
                break;
            }
            case R.id.setting_theme: {
                showThemeSelectDialog();
                break;
            }
            case R.id.setting_language: {
                showLanguageSelectDialog();
                break;
            }
            case R.id.setting_update_channel: {
                showUpdateChannelDialog();
                break;
            }
            case R.id.setting_discovery_mode: {
                showDiscoveryModeDialog();
                break;
            }
            case R.id.setting_cast_keep_alive: {
                showCastKeepAliveDialog();
                break;
            }
            case R.id.setting_cast_trust: {
                showCastTrustDialog();
                break;
            }
            case R.id.setting_remote_keyboard: {
                if (RemoteKeyboard.isImeSelected(this)) {
                    RemoteKeyboard.showKeyboardPicker(this);
                } else {
                    // 没在系统里启用的输入法不会出现在选择器里，得先去输入法设置里勾上
                    try {
                        startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
                    } catch (Exception ignored) {
                        T.s(R.string.kb_channel_none);
                    }
                }
                break;
            }
            case R.id.setting_dev_name: {
                EditTextDialog editTextDialog = new EditTextDialog(this, false, getString(R.string.set_dev_name), prefUtil.getString(PreConfig.USER_NAME));
                editTextDialog.setOnClickListener((ok, str) -> {
                    String replace = str.replaceAll("\n", "");
                    prefUtil.saveString(PreConfig.USER_NAME, replace);
                    Config.USER_NAME = replace;
                    tv_dev_name.setText(replace);
                });
                editTextDialog.setMaxLen(15).show();
                break;
            }
            case R.id.setting_save_path: {
                EditTextDialog editTextDialog = new EditTextDialog(this, false, getString(R.string.set_recv_file_path), prefUtil.getString(PreConfig.FILE_PATH, Config.FILE_SAVE_PATH));
                editTextDialog.setOnClickListener((ok, str) -> {
                    prefUtil.saveString(PreConfig.FILE_PATH, str);
                    tv_recv_file_path.setText(str);
                });
                editTextDialog.setMaxLen(255).show();
                break;
            }
            case R.id.btn_choose_save_path: {
                pickSavePath();
                break;
            }
            case R.id.setting_message_key: {
                String s = prefUtil.getString(PreConfig.MESSAGE_KEY, Config.DEFAULT_MESSAGE_KEY);
                String decrypt = null;
                try {
                    decrypt = AESUtils.decrypt(s, Config.KEY);
                    tv_message_key.setText(decrypt);
                } catch (Exception e) {
                    e.printStackTrace();
                }
                EditTextDialog editTextDialog = new EditTextDialog(this, false, getString(R.string.message_key), decrypt);
                editTextDialog.setOnClickListener((ok, str) -> {
                    try {
                        String encrypt = AESUtils.encrypt(str, Config.KEY);
                        prefUtil.saveString(PreConfig.MESSAGE_KEY, encrypt);
                        tv_message_key.setText(str);
                        Config.MESSAGE_KEY = str;
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
                editTextDialog.setMaxLen(255).show();
                break;
            }
            case R.id.setting_not_recv_dialog: {
                setting_not_recv_dialog_switch.setChecked(!setting_not_recv_dialog_switch.isChecked());
                break;
            }
            case R.id.setting_open_media_internal_player: {
                setting_open_media_switch.setChecked(!setting_open_media_switch.isChecked());
                break;
            }
            case R.id.setting_media_select_model: {
                setting_media_select_model_switch.setChecked(!setting_media_select_model_switch.isChecked());
                break;
            }
            case R.id.setting_save_message: {
                setting_save_message_switch.setChecked(!setting_save_message_switch.isChecked());
                break;
            }
            case R.id.setting_save_to_gallery_switch: {
                setting_save_to_gallery_switch.setChecked(!setting_save_to_gallery_switch.isChecked());
                break;
            }
            case R.id.setting_check_show_hidden_files: {
                setting_show_hidden_files_switch.setChecked(!setting_show_hidden_files_switch.isChecked());
                break;
            }
            case R.id.setting_tcp_port: {
                int tcpPort = prefUtil.getInt(PreConfig.TCP_PORT, Config.DEFAULT_FILE_SERVER_PORT);
                EditTextDialog editTextDialog = new EditTextDialog(
                        this,
                        false, getString(R.string.tcp_port),
                        tcpPort + "",
                        getString(R.string.number_between_1000_and_65535)
                );
                editTextDialog.setAccepted(EditTextDialog.ACCEPTED_NUM);
                editTextDialog.setOnClickCheck(str -> {
                    int port = Integer.parseInt(str);
                    if (port < 1000 || port > 65535) {
                        T.s((R.string.number_between_1000_and_65535));
                        return false;
                    }
                    return true;
                });
                editTextDialog.setOnClickListener((ok, str) -> {
                    int port = Integer.parseInt(str);
                    prefUtil.saveInt(PreConfig.TCP_PORT, port);
                    tv_tcp_port.setText(str);
                    if (tcpPort != port) {
                        portUpdate = true;
                    }

                });
                editTextDialog.setMaxLen(5).show();
                break;
            }
            case R.id.setting_udp_port: {
                int udpPort = prefUtil.getInt(PreConfig.UDP_PORT, Config.DEFAULT_UDP_PORT);
                EditTextDialog editTextDialog = new EditTextDialog(
                        this,
                        false, getString(R.string.udp_port),
                        udpPort + "",
                        getString(R.string.number_between_1000_and_65535)
                );
                editTextDialog.setAccepted(EditTextDialog.ACCEPTED_NUM);
                editTextDialog.setOnClickCheck(str -> {
                    int port = Integer.parseInt(str);
                    if (port < 1000 || port > 65535) {
                        T.s((R.string.number_between_1000_and_65535));
                        return false;
                    }
                    return true;
                });
                editTextDialog.setOnClickListener((ok, str) -> {
                    int port = Integer.parseInt(str);
                    prefUtil.saveInt(PreConfig.UDP_PORT, port);
                    tv_udp_port.setText(str);
                    if (udpPort != port) {
                        portUpdate = true;
                    }
                });
                editTextDialog.setMaxLen(5).show();
                break;
            }
            case R.id.setting_auto_start: {
                setting_auto_start_switch.setChecked(!setting_auto_start_switch.isChecked());
                break;
            }
            case R.id.setting_receive_broadcast_messages: {
                setting_receive_broadcast_messages_switch.setChecked(!setting_receive_broadcast_messages_switch.isChecked());
                break;
            }
            case R.id.setting_broadcast_message: {
                setting_broadcast_message_switch.setChecked(!setting_broadcast_message_switch.isChecked());
                break;
            }
            case R.id.setting_send_mute: {
                setting_send_mute_switch.setChecked(!setting_send_mute_switch.isChecked());
                break;
            }
            case R.id.setting_receivce_mute: {
                setting_receivce_mute_switch.setChecked(!setting_receivce_mute_switch.isChecked());
                break;
            }
            case R.id.setting_enc_data: {
                setting_enc_data_switch.setChecked(!setting_enc_data_switch.isChecked());
                break;
            }
            case R.id.setting_web_service: {
                setting_web_service_switch.setChecked(!setting_web_service_switch.isChecked());
                break;
            }
            case R.id.setting_sync_notification: {
                setting_sync_notification_switch.setChecked(!setting_sync_notification_switch.isChecked());
                break;
            }

            case R.id.setting_web_service_open: {
                setting_web_service_open_switch.setChecked(!setting_web_service_open_switch.isChecked());
                break;
            }
            case R.id.setting_message_notification: {
                setting_message_notification_switch.setChecked(!setting_message_notification_switch.isChecked());
                break;
            }
            case R.id.setting_save_files_path: {
                setting_save_files_path_switch.setChecked(!setting_save_files_path_switch.isChecked());
                break;
            }
            case R.id.setting_save_files_category_path: {
                setting_save_files_category_path_switch.setChecked(!setting_save_files_category_path_switch.isChecked());
                break;
            }
            case R.id.setting_media_sync: {
                setting_media_sync_switch.setChecked(!setting_media_sync_switch.isChecked());
                break;
            }
            case R.id.setting_default_select_only_one_device: {
                setting_default_select_only_one_device_switch.setChecked(!setting_default_select_only_one_device_switch.isChecked());
                break;
            }
            case R.id.setting_overwrite_existing_file: {
                setting_overwrite_existing_file_switch.setChecked(!setting_overwrite_existing_file_switch.isChecked());
                break;
            }
            case R.id.setting_web_client_manager: {
                startActivity(new Intent(this, WebClientManagerActivity.class));
                break;
            }
            case R.id.setting_media_client_manager: {
                startActivity(new Intent(this, FileSyncManagerActivity.class));
                break;
            }

        }
    }


    @SuppressLint("NonConstantResourceId")
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        switch (buttonView.getId()) {
            case R.id.setting_not_recv_dialog_switch: {
                prefUtil.saveBoolean(PreConfig.NOT_RECV_DIALOG, isChecked);
                break;
            }
            case R.id.setting_open_media_switch: {
                prefUtil.saveBoolean(PreConfig.POEN_MEDIA_PLAYER, isChecked);
                break;
            }
            case R.id.setting_media_select_model_switch: {
                prefUtil.saveBoolean(PreConfig.MEDIA_SELECT_MODEL, isChecked);
                break;
            }
            case R.id.setting_save_message_switch: {
                prefUtil.saveBoolean(PreConfig.SAVE_MESSAGE, isChecked);
                break;
            }
            case R.id.setting_save_to_gallery_switch: {
                prefUtil.saveBoolean(PreConfig.SAVE_TO_GALLERY, isChecked);
                break;
            }
            case R.id.setting_show_hidden_files_switch: {
                prefUtil.saveBoolean(PreConfig.SHOW_HIDDEN_FILES, isChecked);
                break;
            }
            case R.id.setting_auto_start_switch: {
                prefUtil.saveBoolean(PreConfig.AUTO_START, isChecked);
                // 安卓10以上需要申请悬浮窗权限才能开机自启
                if (isChecked) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        if (!Settings.canDrawOverlays(this)) {
                            T.s((R.string.need_overlay_permission));
                            //若未授权则请求权限
                            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                            intent.setData(Uri.parse("package:" + getPackageName()));
                            startActivityForResult(intent, 0);
                        }
                    }
                }
                break;
            }
            case R.id.setting_receive_broadcast_messages_switch: {
                prefUtil.saveBoolean(PreConfig.RECEIVE_BROADCAST_MESSAGES, isChecked);
                break;
            }
            case R.id.setting_broadcast_message_switch: {
                prefUtil.saveBoolean(PreConfig.BROADCAST_MESSASGE, isChecked);
                break;
            }
            case R.id.setting_send_mute_switch: {
                prefUtil.saveBoolean(PreConfig.SEND_MUTE, isChecked);
                break;
            }
            case R.id.setting_receivce_mute_switch: {
                if (setting_receivce_mute_switch.isChecked()) {
                    NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !notificationManager.isNotificationPolicyAccessGranted()) {
                        T.s((R.string.need_do_not_disturb_permission));
                        startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                    }
                }
                prefUtil.saveBoolean(PreConfig.RECEIVE_MUTE, isChecked);
                break;
            }
            case R.id.setting_enc_data_switch: {
                prefUtil.saveBoolean(PreConfig.ENC_DATA, isChecked);
                break;
            }
            case R.id.setting_web_service_switch: {
                prefUtil.saveBoolean(PreConfig.WEB_SERCICE, isChecked);
                Config.WEB_SERVICE = isChecked;
                break;
            }
            case R.id.setting_sync_notification_switch: {
                if (setting_sync_notification_switch.isChecked()) {
                    if (!PermissionsUtils.hasNotificationPermission(this)) {
                        T.s((R.string.need_notification_permission));
                        PermissionsUtils.requestNotificationPermission(this);
                    }
                }
                prefUtil.saveBoolean(PreConfig.SYNC_NOTIFICATION, isChecked);
                Config.SYNC_NOTIFICATION = isChecked;
                break;
            }
            case R.id.setting_web_service_open_switch: {
                prefUtil.saveBoolean(PreConfig.WEB_OPEN, isChecked);
                Config.WEB_OPEN = isChecked;
                break;
            }
            case R.id.setting_message_notification_switch: {
                prefUtil.saveBoolean(PreConfig.MESSAGE_NOTIFICAION, isChecked);
                Config.MESSAGE_NOTIFICAION = isChecked;
                break;
            }

            case R.id.setting_save_files_path_switch: {
                prefUtil.saveBoolean(PreConfig.S_LAST_FILE_PATH, isChecked);
                Config.LAST_FILE_PATH = isChecked;
                break;
            }
            case R.id.setting_save_files_category_path_switch: {
                prefUtil.saveBoolean(PreConfig.SAVE_FILES_CATEGORY, isChecked);
                Config.SAVE_FILES_CATEGORY = !isChecked;
                break;
            }
            case R.id.setting_default_select_only_one_device_switch: {
                prefUtil.saveBoolean(PreConfig.DEFAULT_SELECT_ONLY_ONE_DEVICE, isChecked);
                Config.DEFAULT_SELECT_ONLY_ONE_DEVICE = !isChecked;
                break;
            }
            case R.id.setting_overwrite_existing_file_switch: {
                prefUtil.saveBoolean(PreConfig.OVERWRITE_EXISTING_FILE, isChecked);
                Config.OVERWRITE_EXISTING_FILE = isChecked;
                break;
            }
            case R.id.setting_media_sync_switch: {
                prefUtil.saveBoolean(PreConfig.MEDIA_SYNC, isChecked);
                Config.MEDIA_SYNC = !isChecked;
                if (isChecked) {
                    LANService.getInstance().getImageObserver().registerObserver();
                } else {
                    LANService.getInstance().getImageObserver().unregisterObserver();
                }
                break;
            }

        }
    }

    /** 拉起系统目录选择器，选中后直接更新储存路径（手动输入入口仍保留） */
    private void pickSavePath() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            T.ss(R.string.pick_save_path_failed);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            String current = prefUtil.getString(PreConfig.FILE_PATH, Config.FILE_SAVE_PATH);
            Uri initialUri = initialUriOf(current);
            if (initialUri != null) {
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
            }
        }
        try {
            startActivityForResult(intent, REQUEST_PICK_SAVE_PATH);
        } catch (ActivityNotFoundException e) {
            T.ss(R.string.pick_save_path_failed);
        }
    }

    private Uri initialUriOf(String path) {
        try {
            String root = PermissionsUtils.ROOT_PATH;
            String abs = path.startsWith(root) ? path : root + (path.startsWith("/") ? path : "/" + path);
            return PermissionsUtils.path2Uri(abs);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_SAVE_PATH || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        String path = uriToSavePath(data.getData());
        if (path != null) {
            prefUtil.saveString(PreConfig.FILE_PATH, path);
            tv_recv_file_path.setText(path);
        } else {
            T.ss(R.string.pick_save_path_failed);
        }
    }

    /** 把系统目录选择器的 URI 转成 FILE_PATH 所需路径：内部存储用相对根路径，外置卡用绝对路径 */
    private String uriToSavePath(Uri uri) {
        try {
            String docId = DocumentsContract.getDocumentId(uri);
            if (docId == null) return null;
            int colon = docId.indexOf(':');
            String root = colon >= 0 ? docId.substring(0, colon) : "primary";
            String relative = colon >= 0 ? docId.substring(colon + 1) : docId;
            if (relative.contains("%")) {
                relative = URLDecoder.decode(relative.replace("+", "%2B"), "UTF-8");
            }
            String rootPath = null;
            if ("primary".equalsIgnoreCase(root) || "home".equalsIgnoreCase(root)) {
                rootPath = Environment.getExternalStorageDirectory().getAbsolutePath();
            } else {
                for (StorageInfo info : StorageUtils.getStorageList(this)) {
                    if (root.equalsIgnoreCase(info.getUuid())) {
                        rootPath = info.getPath();
                        break;
                    }
                }
            }
            if (rootPath == null) return null;
            String path = new File(rootPath, relative).getAbsolutePath();
            String externalRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
            if (path.startsWith(externalRoot + File.separator)) {
                path = path.substring(externalRoot.length());
            }
            if (!path.endsWith(File.separator)) path += File.separator;
            return path;
        } catch (Exception e) {
            LLog.error("uriToSavePath", e);
            return null;
        }
    }

    @Override
//调用onBackPressed()方法，点击返回键返回数据给上一个Activity
    public void onBackPressed() {
        // 搜索态下返回键先收起搜索，不退出页面
        if (searching) {
            clearSearch();
            return;
        }
        // 已经进入某个分类时，先退回一级分类列表，此时还不能结束 Activity
        if (currentGroup != null) {
            showCategoryList();
            return;
        }
        Intent intent = new Intent();
        intent.putExtra("portUpdate", portUpdate);
        setResult(1, intent);
        finish();
    }

    @SuppressLint("SetTextI18n")
    @Override
    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        if (seekBar.getId() == R.id.setting_activity_top_margin_seekbar) {
            setting_activity_top_margin_num.setText(String.valueOf(progress));
            setTopMargin(progress);
        }
    }

    @Override
    public void onStartTrackingTouch(SeekBar seekBar) {

    }

    @Override
    public void onStopTrackingTouch(SeekBar seekBar) {
        if (seekBar.getId() == R.id.setting_activity_top_margin_seekbar) {
            prefUtil.saveInt(PreConfig.ACTIVITY_TOP_MARGIN, seekBar.getProgress());
        }
    }

    /** 模式值 -> 展示文案（顺序与对话框选项保持一致） */
    private String discoveryModeLabel(int mode) {
        switch (DiscoveryMode.normalize(mode)) {
            case DiscoveryMode.UDP:
                return getString(R.string.discovery_mode_udp);
            case DiscoveryMode.MDNS:
                return getString(R.string.discovery_mode_mdns);
            default:
                return getString(R.string.discovery_mode_hybrid);
        }
    }

    /** 显示设备搜索模式选择对话框，切换后立即让服务生效 */
    private void showDiscoveryModeDialog() {
        final String[] labels = {
                getString(R.string.discovery_mode_udp),
                getString(R.string.discovery_mode_mdns),
                getString(R.string.discovery_mode_hybrid)
        };
        int current = DiscoveryMode.read(this);
        int selected = current == DiscoveryMode.UDP ? 0
                : (current == DiscoveryMode.MDNS ? 1 : 2);

        InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.setting_discovery_mode);
        dialog.setSingleChoiceItems(labels, selected);
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int which) {
                int newMode = which == 0 ? DiscoveryMode.UDP
                        : (which == 1 ? DiscoveryMode.MDNS : DiscoveryMode.HYBRID);
                prefUtil.saveInt(PreConfig.DISCOVERY_MODE, newMode);
                tv_discovery_mode.setText(labels[which]);
                LANService service = LANService.getInstance();
                if (service != null) {
                    service.applyDiscoveryMode();
                }
            }

            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }

    /** 投屏授权保活时长：决定一次投屏结束后，系统录屏授权还留着多久等重连 */
    private void showCastKeepAliveDialog() {
        final int[] options = CastAuth.KEEP_ALIVE_OPTIONS;
        String[] labels = new String[options.length];
        int selected = 0;
        int current = CastAuth.keepAliveMinutes(this);
        for (int i = 0; i < options.length; i++) {
            labels[i] = castKeepAliveLabel(options[i]);
            if (options[i] == current) {
                selected = i;
            }
        }
        InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.setting_cast_keep_alive);
        dialog.setSingleChoiceItems(labels, selected);
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int which) {
                CastAuth.setKeepAliveMinutes(SettingActivity.this, options[which]);
                tv_cast_keep_alive.setText(castKeepAliveLabel(options[which]));
            }

            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }

    private String castKeepAliveLabel(int minutes) {
        return minutes <= 0 ? getString(R.string.cast_keep_alive_off)
                : getString(R.string.cast_keep_alive_minutes, minutes);
    }

    /** 免确认白名单：同意投屏时勾过「以后自动允许」的设备，点一台撤销，最后一条清空全部 */
    private void showCastTrustDialog() {
        final List<CastAuth.Entry> entries = CastAuth.list(this);
        if (entries.isEmpty()) {
            T.s(R.string.cast_trust_empty);
            tv_cast_trust.setText(castTrustLabel());
            return;
        }

        final InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.setting_cast_trust);
        dialog.setItems(castTrustItems(entries));
        // 撤一台就关窗的话，想清掉整列得反复进出。PC 设置页那块面板是撤销后就地刷新，这边跟上。
        dialog.setDismissOnClick(false);
        dialog.setOnItemClickListener(new InfoDialog.OnItemClickListener() {
            @Override
            public void onItemClick(int position) {
                // 按下标取的是「点那一刻」的名单：显示顺序与 CastAuth.list 同为到期时间倒序，
                // 最后一行是「清空全部授权」，所以下标越界就当成那一行
                List<CastAuth.Entry> live = CastAuth.list(SettingActivity.this);
                if (position < live.size()) {
                    CastAuth.revoke(SettingActivity.this, live.get(position).uuid);
                    live = CastAuth.list(SettingActivity.this);
                } else {
                    CastAuth.clear(SettingActivity.this);
                    live = Collections.emptyList();
                }
                tv_cast_trust.setText(castTrustLabel());
                if (live.isEmpty()) {
                    dialog.dismiss();
                } else {
                    dialog.refreshItems(castTrustItems(live));
                }
            }
        });
        dialog.show();
    }

    /** 白名单行文案：设备名 · N 天后过期 · 设备码前 8 位，与 PC 设置页那行同构 */
    private String[] castTrustItems(List<CastAuth.Entry> entries) {
        String[] items = new String[entries.size() + 1];
        for (int i = 0; i < entries.size(); i++) {
            CastAuth.Entry entry = entries.get(i);
            String name = entry.name == null || entry.name.isEmpty()
                    ? getString(R.string.screen_cast_control_request_unknown_device) : entry.name;
            int days = (int) Math.max(1, (entry.expireAt - System.currentTimeMillis()) / 86_400_000L);
            items[i] = name + " · " + getString(R.string.cast_trust_expire, days) + " · " + shortUuid(entry.uuid);
        }
        items[items.length - 1] = getString(R.string.cast_trust_clear_all);
        return items;
    }

    /** 同名设备靠这段前缀区分，截法与 PC `views::state::short_uuid` 一致（取前 8 位） */
    private static String shortUuid(String uuid) {
        return uuid.length() <= 8 ? uuid : uuid.substring(0, 8);
    }

    private String castTrustLabel() {
        int count = CastAuth.list(this).size();
        return count == 0 ? getString(R.string.cast_trust_none)
                : getString(R.string.cast_trust_count, count);
    }

    /**
     * 显示主题选择对话框
     */
    private void showThemeSelectDialog() {
        String[] themes = {getString(R.string.light_theme), getString(R.string.dark_theme), getString(R.string.emerald_theme), getString(R.string.follow_system)};
        int selectedTheme = prefUtil.getInt(PreConfig.THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        int selectedIndex;
        switch (selectedTheme) {
            case AppCompatDelegate.MODE_NIGHT_YES:
                selectedIndex = 1;
                break;
            case AppCompatDelegate.MODE_NIGHT_NO:
                selectedIndex = 0;
                break;
            case 3: // 翠绿主题
                selectedIndex = 2;
                break;
            default:
                selectedIndex = 3;
                break;
        }
        InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.theme_setting);
        dialog.setSingleChoiceItems(themes, selectedIndex);
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int which) {
                int themeMode;
                switch (which) {
                    case 0:
                        themeMode = AppCompatDelegate.MODE_NIGHT_NO;
                        break;
                    case 1:
                        themeMode = AppCompatDelegate.MODE_NIGHT_YES;
                        break;
                    case 2:
                        themeMode = 3;
                        break;
                    default:
                        themeMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
                        break;
                }
                prefUtil.saveInt(PreConfig.THEME_MODE, themeMode);
                AppCompatDelegate.setDefaultNightMode(
                        themeMode == 3 ? AppCompatDelegate.MODE_NIGHT_NO : themeMode
                );
                // 推送主题变更到所有网页客户端（后台线程，避免 NetworkOnMainThreadException）
                final String[] themeNames = {"light", "dark", "emerald", "follow_system"};
                final String theme = themeNames[which < themeNames.length ? which : 3];
                ThreadUtils.runThread(() -> LHttpServer.sendThemeChange(theme));
                tv_theme.setText(themes[which]);
                recreate(); // 重建 Activity 以立即应用主题
            }
            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }

    /**
    * 语言选择：选项名一律用各自的原文（简体中文 / English），
    * 否则切错语言之后用户可能连当前选中的是哪一项都看不出来。
    */
    private void showLanguageSelectDialog() {
        String[] labels = LanguageUtils.optionLabels(this);
        int selected = prefUtil.getInt(PreConfig.LANGUAGE, LanguageUtils.MODE_SYSTEM);
        InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.setting_language);
        dialog.setSingleChoiceItems(labels, selected);
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int which) {
                if (which == prefUtil.getInt(PreConfig.LANGUAGE, LanguageUtils.MODE_SYSTEM)) {
                    return;
                }
                tv_language.setText(LanguageUtils.labelOf(SettingActivity.this, which));
                if (LanguageUtils.setMode(SettingActivity.this, which)) {
                    // 安卓 13+ 交给系统，界面由系统重建，这里不用再自己 recreate
                    return;
                }
                // 13 以下没有系统接管，得手动补刷一次全局配置，服务里的文案才跟着换
                LanguageUtils.refreshApplicationResources(App.getInstance());
                recreate();
            }

            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }

    private void showUpdateChannelDialog() {
        String[] names = {getString(R.string.update_channel_official), getString(R.string.update_channel_github)};
        int selected = AppUpdater.channel(this);
        InfoDialog dialog = new InfoDialog(this);
        dialog.setTitle(R.string.update_channel_title);
        dialog.setSingleChoiceItems(names, selected);
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int which) {
                if (which == AppUpdater.channel(SettingActivity.this)) {
                    return;
                }
                AppUpdater.setChannel(SettingActivity.this, which);
                // "忽略此版本"记的是另一条流里的 versionCode，换了渠道再拿它压制提示就是凭空少一次更新
                prefUtil.saveInt(PreConfig.NO_UPDATE_VERSION, -1);
                tv_update_channel.setText(names[which]);
                T.s(R.string.update_channel_switched, names[which]);
                // 切完立刻按新渠道查一次，让人当场看到结果，而不是等下次开机
                AppUpdater.check(SettingActivity.this, true, true);
            }

            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }
}
