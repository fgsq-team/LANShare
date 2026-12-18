package com.fgsqw.lanshare.activity;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.net.ConnectivityManager;
import android.net.IpConfiguration;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.*;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.appcompat.widget.Toolbar;
import androidx.core.view.GravityCompat;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;
import com.google.android.material.navigation.NavigationView;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.App;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseActivity;
import com.fgsqw.lanshare.base.BaseFragment;
import com.fgsqw.lanshare.config.Config;
import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.constants.LCmd;
import com.fgsqw.lanshare.dialog.ApkUpdateDialog;
import com.fgsqw.lanshare.dialog.DeviceSelectDialog;
import com.fgsqw.lanshare.dialog.FileSendDialog;
import com.fgsqw.lanshare.dialog.InfoDialog;
import com.fgsqw.lanshare.fragment.FragmentChat;
import com.fgsqw.lanshare.fragment.FragmentFiles;
import com.fgsqw.lanshare.fragment.data.AnyData;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.pojo.message.MessageApkContent;
import com.fgsqw.lanshare.pojo.message.MessageFileContent;
import com.fgsqw.lanshare.pojo.message.MessageUriContent;
import com.fgsqw.lanshare.pojo.network.NetInfo;
import com.fgsqw.lanshare.service.LANService;
import com.fgsqw.lanshare.service.MusicService;
import com.fgsqw.lanshare.stream.ScreenCastControlRequester;
import com.fgsqw.lanshare.stream.StreamManager;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.*;
import com.google.android.material.button.MaterialButton;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.fgsqw.lanshare.utils.PermissionsUtils.REQUEST_VISIT;
import static com.google.zxing.integration.android.IntentIntegrator.REQUEST_CODE;


public class DataCenterActivity extends BaseActivity implements View.OnClickListener,
        Toolbar.OnMenuItemClickListener,
        View.OnLongClickListener,
        CompoundButton.OnCheckedChangeListener {
    private static final String TAG = "DataCenterActivity";
    // 扫码按钮
    private LinearLayout layScanCode;
    private Toolbar mainToobar;
    private TextView mainIp;
    private TextView mainName;
    private Switch webSwitch;
    // 侧边功能抽屉
    private DrawerLayout mainDrawerLayout;
    private NavigationView mainNavDrawer;
    private TextView drawerHeaderName;
    private TextView drawerHeaderVersion;
    // 记录
    private ImageView imgRecord;
    private TextView tvRecord;
    private LinearLayout bottomRecord;
    // 文件
    private ImageView imgFiles;
    private TextView tvFiles;
    private LinearLayout bottomFiles;
    private boolean isMenuVisible = false;
    // 发送
    private LinearLayout bottomSend;
    // 底部导航
    private LinearLayout bottomLayout;
    private LinearLayout bottomBottomMenu;
    private LinearLayout bottomDeleteMessage;
    private MaterialButton bottomDeleteMessageImage;
    private TextView bottomDeleteCancel;
    private TextView bottomDeleteSelectAll;
    private TextView bottomDeleteCount;
    // 网页端投屏/相机访问提示条
    private LinearLayout streamAlertBar;
    private TextView streamAlertText;
    private final StreamManager.Listener streamListener = (camera, status) -> runOnUiThread(this::refreshStreamAlert);
    private final List<BaseFragment> fragmentList = new ArrayList<>();
    private static BaseFragment currentFragment;
    // 文件
    private FragmentFiles fragmentFiles;
    // 消息
    private FragmentChat fragmentChat;
    public List<MessageFileContent> fileSelects = new LinkedList<>();

    @SuppressLint("HandlerLeak")
    private final Handler handler = new Handler() {
        @Override
        public void handleMessage(Message msg) {
            sendHandleMessage(msg);
        }
    };

    private String ip;
    /** 顶栏地址补看用的 handler，不能借 {@link #handler}：它的 handleMessage 会把消息转给各 fragment */
    private final Handler ipHandler = new Handler(Looper.getMainLooper());
    private int ipRetries;
    /** 补看次数上限与间隔，见 {@link #retryIpDisplay()} */
    private static final int IP_RETRY_LIMIT = 3;
    private static final long IP_RETRY_DELAY = 1500L;
    private int whichFragmentIndex = -1;
    private boolean showSortFileMenu = false;
    private boolean showSearchFileTypes = false;
    private boolean showUpdateApps = false;
    private boolean showSortFileMenu_backup = false;
    private boolean showSearchFileTypes_backup = false;
    private boolean showUpdateApps_backup = false;

    /**
     * @author fgsq
     * @comments 应用内部全局消息处理
     * @date 2024/6/28 11:57
     */
    public void sendHandleMessage(Message message) {
        if (message.what == LCmd.SERVICE_UPDATE_APPS) {
            Object[] objs = (Object[]) message.obj;
            Device device = (Device) objs[0];
            JSONArray jsonArray = (JSONArray) objs[1];
            List<MessageApkContent> apkInfos = new ArrayList<>();
            List<MessageApkContent> apkFileList = AnyData.apkFileList;
            for (int i = 0; i < jsonArray.size(); i++) {
                JSONObject jsonObject = jsonArray.getJSONObject(i);
                String packageName = jsonObject.getString("packageName");
                for (MessageApkContent apkInfo : apkFileList) {
                    if (packageName.equals(apkInfo.getPackageName())) {
                        MessageApkContent clone = new MessageApkContent();
                        clone.setVersionCode(apkInfo.getVersionCode());
                        clone.setVersionName(apkInfo.getVersionName());
                        clone.setName(apkInfo.getName());
                        clone.setPackageName(apkInfo.getPackageName());
                        clone.setLength(apkInfo.getLength());
                        clone.setPath(apkInfo.getPath());
                        clone.setIcon(apkInfo.getIcon());
                        clone.setVersionName(jsonObject.getString("versionName"));
                        apkInfos.add(clone);
                        break;
                    }
                }
            }
            ApkUpdateDialog dialog = new ApkUpdateDialog(this, apkInfos);
            dialog.setOnUpdate(apkInfos1 -> LANService.getInstance().updateApp(device, (JSONArray) JSONArray.toJSON(apkInfos1)));
            dialog.show();
        } else if (message.what == LCmd.SERVICE_NETWORK_CHANGES) {    // 网络变化
            String ipAddress = (String) message.obj;
            if (Config.WEB_SERVICE && !StringUtils.isEmpty(ipAddress)) {
                updateIP(ipAddress + ":" + Config.FILE_SERVER_PORT);
            } else {
                updateIP(ipAddress);
            }
        } else {
            for (BaseFragment fragment : fragmentList) {
                fragment.handleMessage(message);
            }
        }
    }

    @Override
    protected void onDestroy() {
        ipHandler.removeCallbacksAndMessages(null);
        StreamManager.getScreen().removeListener(streamListener);
        StreamManager.getCamera().removeListener(streamListener);
        super.onDestroy();
    }

    /**
     * @author fgsq
     * @comments 网页端正在投屏或看相机时，主界面顶部显示常驻提示条
     * @date 2026/12/10 11:20
     */
    private void refreshStreamAlert() {
        if (streamAlertBar == null) {
            return;
        }
        boolean screen = StreamManager.getScreen().isCapturing();
        boolean camera = StreamManager.getCamera().isCapturing();
        boolean control = StreamManager.getScreen().isControlEnabled();
        int textRes;
        if (screen && camera) {
            textRes = control ? R.string.stream_alert_both_control : R.string.stream_alert_both;
        } else if (screen) {
            textRes = control ? R.string.stream_alert_screen_control : R.string.stream_alert_screen;
        } else if (camera) {
            textRes = R.string.stream_alert_camera;
        } else {
            streamAlertBar.setVisibility(View.GONE);
            return;
        }
        streamAlertText.setText(textRes);
        streamAlertBar.setVisibility(View.VISIBLE);
    }

    /**
     * @author fgsq
     * @comments 停止所有网页投屏与远程相机
     * @date 2026/12/10 11:20
     */
    private void stopAllStreams() {
        if (StreamManager.getScreen().isCapturing()) {
            StreamManager.getScreen().requestStop(this);
        }
        if (StreamManager.getCamera().isCapturing()) {
            StreamManager.getCamera().requestStop(this);
        }
    }

    @Override
    @SuppressLint("InlinedApi")
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);
        //设置底部导航颜色
        setBottomNavigationBarColor();
        initView();
        // 初始化碎片
        initFragment();
        // 启动LANShare主服务
        Intent lanService = new Intent();
        lanService.setClass(this, LANService.class);
        lanService.putExtra("messenger", new Messenger(handler));
        startService(lanService);
        // 外部数据共享监听
        processExtraData();
        // 预加载耗时数据
        preloadData();
        // 检测是否有通知权限，没有则申请
        boolean b = PermissionsUtils.checkPermissions(this,
                new String[]{Manifest.permission.POST_NOTIFICATIONS});
        if (!b) {
            PermissionsUtils.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    PermissionsUtils.REQUEST_POST_NOTIFICATIONS);
        }
        // 判断软件是否是开机启动，是开机启动直接进入后台运行
        Intent intent = getIntent();
        boolean autoStart = intent.getBooleanExtra(PreConfig.AUTO_START, false);
        if (autoStart) {
            moveTaskToBack(true);
        }
        mUtil.checkUpdate(false, false, this);
    }

    public void updateIP(String ip) {
        this.ip = ip;
        boolean hasAddress = !StringUtils.isEmpty(ip);
        // 没拿到地址时不再隐藏气泡，而是换成灰色占位文案：顶栏两行的整体高度保持不变，
        // 地址到达时不会出现「应用名往上顶一下」的跳动。占位态不能弹二维码，点击/长按在各自分支里拦掉。
        mainIp.setText(hasAddress ? ip : getString(R.string.ip_not_ready));
        mainIp.setBackgroundResource(hasAddress ? R.drawable.chip_background : R.drawable.chip_background_muted);
        mainIp.setTextColor(themeColor(hasAddress ? R.attr.colorPrimary : R.attr.itemTextColor));
        mainIp.setVisibility(View.VISIBLE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        getConfig();
        // 刷新IP显示，防止Activity重建后IP为空
        ipHandler.removeCallbacksAndMessages(null);
        ipRetries = 0;
        refreshIpDisplay();
    }

    /**
     * 刷新IP地址显示
     * <p>从LANService获取当前网络信息并更新IP显示，解决切换界面回来IP为空的问题</p>
     */
    private void refreshIpDisplay() {
        LANService service = LANService.getInstance();
        if (service == null) {
            // 服务还没建起来（开机自启时 Activity 可能先跑），和没枚举到地址一样走补看
            retryIpDisplay();
            return;
        }
        Set<Device> localDevices = service.getDeviceManager().localDevices;
        List<NetInfo> ipv6NetInfoList = service.getDeviceManager().ipv6NetInfoList;
        if (!localDevices.isEmpty()) {
            ipRetries = 0;
            String devIp = localDevices.iterator().next().getDevIP();
            if (Config.WEB_SERVICE) {
                updateIP("http://" + devIp + ":" + Config.FILE_SERVER_PORT);
            } else {
                updateIP(devIp);
            }
        } else if (ipv6NetInfoList != null && !ipv6NetInfoList.isEmpty()) {
            ipRetries = 0;
            String ipv6 = ipv6NetInfoList.get(0).getIp();
            if (Config.WEB_SERVICE) {
                updateIP("http://[" + ipv6 + "]:" + Config.FILE_SERVER_PORT);
            } else {
                updateIP(ipv6);
            }
        } else {
            retryIpDisplay();
        }
    }

    /**
     * 顶栏地址还没就绪时补看几次
     * <p>冷启动时 onStart 经常跑在服务 startAll 之前，而地址只靠首轮枚举的 SERVICE_NETWORK_CHANGES
     * 和这次 onStart 推给顶栏，两边都错过就一直停在占位文案、非得退出重进才亮。补看 3 次之后交给
     * 网络变化通知，不再空转。</p>
     */
    private void retryIpDisplay() {
        if (ipRetries >= IP_RETRY_LIMIT) {
            return;
        }
        ipRetries++;
        ipHandler.postDelayed(this::refreshIpDisplay, IP_RETRY_DELAY);
    }

    private void processExtraData() {
        Intent intent = getIntent();
        List<MessageFileContent> externalShareFiles = getExternalShareFiles(intent);
        if (!externalShareFiles.isEmpty()) {
            sendFiles(externalShareFiles);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        processExtraData();
    }

    public void showExitDialog() {
        InfoDialog dialog = new InfoDialog(this);
        dialog.setCancelable(false);
        dialog.setTitle(getString(R.string.port_changes_notice));
        dialog.setText(getString(R.string.port_changes_require_a_software_restart));
        dialog.setLeftButtonText(getString(R.string.not_exit));
        dialog.setRightButtonText(getString(R.string.exit));
        dialog.setOnClickListener(agree -> {
            if (agree) {
                stopService(new Intent(this, LANService.class));
                finish();
                finish();
            }
        });
        dialog.show();
    }

    /**
     * @author fgsq
     * @comments 初始化配置文件
     * @date 2024/6/28 11:57
     */
    public void getConfig() {
        Config.initConfig(prefUtil);
        webSwitch.setOnCheckedChangeListener(null);
        webSwitch.setChecked(Config.WEB_SERVICE);
        webSwitch.setOnCheckedChangeListener(this);
        // 设备名在设置里可以改，回到主页要同步到抽屉头
        refreshDrawerHeader();
       /* if (tcpPort != Config.FILE_SERVER_PORT || udpPort != Config.UDP_PORT) {
            showExitDialog();
        }*/
    }

    // 设置底部导航颜色
    public void setBottomNavigationBarColor() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setNavigationBarColor(getResources().getColor(R.color.bottomBackgroundColor));
        }
    }

    public void initView() {
        bottomRecord = bind(R.id.bottom_record);
        layScanCode = bind(R.id.main_scan_code);
        imgRecord = bind(R.id.img_record);
        tvRecord = bind(R.id.bottom_record_tv);
        mainName = bind(R.id.main_name);
        mainIp = bind(R.id.main_ip);
        webSwitch = bind(R.id.main_web_switch);

        bottomSend = bind(R.id.bottom_send);

        bottomFiles = bind(R.id.bottom_files);
        imgFiles = bind(R.id.img_files);
        tvFiles = bind(R.id.bottom_files_tv);

        bottomLayout = bind(R.id.bottom_container);
        bottomBottomMenu = bind(R.id.bottom_bottom_menu);
        bottomDeleteMessage = bind(R.id.bottom_delete_message);
        bottomDeleteMessageImage = bind(R.id.bottom_delete_message_image);
        // 矢量图标不能在 XML 的 app:icon 上声明, Android 4.4 会走框架资源解析导致 inflate 崩溃, 改由 AppCompat 加载
        bottomDeleteMessageImage.setIcon(AppCompatResources.getDrawable(this, R.drawable.baseline_delete_black_48));
        bottomDeleteCancel = bind(R.id.bottom_delete_cancel);
        bottomDeleteSelectAll = bind(R.id.bottom_delete_select_all);
        bottomDeleteCount = bind(R.id.bottom_delete_count);

        streamAlertBar = bind(R.id.stream_alert_bar);
        streamAlertText = bind(R.id.stream_alert_text);
        // 点横幅本身看"是哪台在用本机"；右侧那颗仍然只管停止，两个动作不抢同一个手势
        streamAlertBar.setOnClickListener(v -> {
            Intent detail = new Intent(this, ScreenControlActivity.class);
            detail.setAction(ScreenControlActivity.ACTION_DETAIL);
            startActivity(detail);
        });
        bind(R.id.stream_alert_stop).setOnClickListener(v -> stopAllStreams());
        StreamManager.getScreen().addListener(streamListener);
        StreamManager.getCamera().addListener(streamListener);

        bottomRecord.requestFocus();
        mainToobar = bind(R.id.main_toolbar);
        setSupportActionBar(mainToobar);
        initDrawer();

        mainToobar.setOnMenuItemClickListener(this);
        bottomRecord.setOnClickListener(this);
        bottomSend.setOnClickListener(this);
        bottomSend.setOnLongClickListener(this);
        bottomFiles.setOnClickListener(this);
        bottomFiles.setOnLongClickListener(this);
        layScanCode.setOnClickListener(this);
        layScanCode.setOnLongClickListener(this);
        mainIp.setOnClickListener(this);
        mainIp.setOnLongClickListener(this);
        webSwitch.setOnCheckedChangeListener(this);
        bottomDeleteMessageImage.setOnClickListener(this);
        bottomDeleteCancel.setOnClickListener(this);
        bottomDeleteSelectAll.setOnClickListener(this);
    }

    /**
     * 侧边栏：功能入口从右上角溢出菜单搬到这里，顶部只留返回按钮。
     * 菜单项 id 沿用 toolbar_menu，点击直接交给 onMenuItemClick 复用原分派。
     */
    private void initDrawer() {
        mainDrawerLayout = bind(R.id.main_drawer_layout);
        mainNavDrawer = bind(R.id.main_nav_drawer);
        if (mainDrawerLayout == null || mainNavDrawer == null) {
            return;
        }
        View header = mainNavDrawer.getHeaderView(0);
        drawerHeaderName = header.findViewById(R.id.drawer_header_name);
        drawerHeaderVersion = header.findViewById(R.id.drawer_header_version);
        applyDrawerHeaderInset(header);
        setDrawerIcons();
        markDestructiveItem();
        mainNavDrawer.setNavigationItemSelectedListener(menuItem -> {
            boolean handled = onMenuItemClick(menuItem);
            mainDrawerLayout.closeDrawer(GravityCompat.START);
            return handled;
        });
        // 矢量图标不能在 XML 上声明, Android 4.4 会走框架资源解析导致 inflate 崩溃, 这里用 AppCompat 加载
        Drawable menuIcon = AppCompatResources.getDrawable(this, R.drawable.ic_menu);
        if (menuIcon != null) {
            menuIcon.mutate();
            // setColorFilter(int) 是 API 26，minSdk 14 上会 NoSuchMethodError，走 DrawableCompat 全版本可用
            DrawableCompat.setTint(menuIcon, themeColor(R.attr.toolbarTextColor));
            mainToobar.setNavigationIcon(menuIcon);
        }
        mainToobar.setNavigationContentDescription(R.string.drawer_title);
        mainToobar.setNavigationOnClickListener(v -> mainDrawerLayout.openDrawer(GravityCompat.START));
        syncDrawerItems();
        refreshDrawerHeader();
    }

    /**
     * 抽屉头让出状态栏高度。DrawerLayout 会先把 insets 交给内容层，NavigationView 这边
     * 拿到的常常是 0，XML 里写死的 paddingTop 在刘海屏上直接被状态栏盖住，所以直接查系统尺寸。
     */
    private void applyDrawerHeaderInset(View header) {
        int statusBarHeight = 0;
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            statusBarHeight = getResources().getDimensionPixelSize(resId);
        }
        int side = dp2px(20);
        header.setPadding(side, statusBarHeight + dp2px(12), side, 0);
    }

    private int dp2px(float dp) {
        return (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 抽屉条目图标。菜单 XML 里不能写 android:icon（Android 4.4 解析矢量图会崩），
     * 这里用 AppCompat 加载后塞进去，颜色交给 app:itemIconTint 走主题。
     */
    private void setDrawerIcons() {
        Menu menu = mainNavDrawer.getMenu();
        setDrawerIcon(menu, R.id.menu_cast_to_device, R.drawable.ic_drawer_phone);
        setDrawerIcon(menu, R.id.menu_drawing, R.drawable.ic_drawer_draw);
        setDrawerIcon(menu, R.id.menu_sort_file_type, R.drawable.ic_drawer_sort);
        setDrawerIcon(menu, R.id.menu_search_file_types, R.drawable.ic_drawer_search);
        setDrawerIcon(menu, R.id.menu_update_apps, R.drawable.ic_drawer_download);
        setDrawerIcon(menu, R.id.menu_delete_message, R.drawable.baseline_delete_black_48);
        setDrawerIcon(menu, R.id.menu_setting, R.drawable.ic_setting);
        setDrawerIcon(menu, R.id.menu_about, R.drawable.ic_drawer_info);
        setDrawerIcon(menu, R.id.menu_exit, R.drawable.ic_drawer_exit);
    }

    private void setDrawerIcon(Menu menu, int itemId, int drawableId) {
        MenuItem item = menu.findItem(itemId);
        if (item != null) {
            item.setIcon(AppCompatResources.getDrawable(this, drawableId));
        }
    }

    /**
     * 取当前主题里的颜色属性。样式可能写成 @color/x 引用，也可能写成 #RRGGBB 字面量，两种都要兼容
     */
    private int themeColor(int attrRes) {
        TypedValue typedValue = new TypedValue();
        if (getTheme().resolveAttribute(attrRes, typedValue, true)) {
            return typedValue.resourceId != 0
                    ? getResources().getColor(typedValue.resourceId) : typedValue.data;
        }
        return 0xFF000000;
    }

    /**
     * 三个和文件页签绑定的入口，可见性以前靠溢出菜单重建才生效，现在直接同步到抽屉
     */
    private void syncDrawerItems() {
        if (mainNavDrawer == null) {
            return;
        }
        Menu menu = mainNavDrawer.getMenu();
        MenuItem sort = menu.findItem(R.id.menu_sort_file_type);
        MenuItem search = menu.findItem(R.id.menu_search_file_types);
        MenuItem update = menu.findItem(R.id.menu_update_apps);
        if (sort != null) {
            sort.setVisible(showSortFileMenu);
        }
        if (search != null) {
            search.setVisible(showSearchFileTypes);
        }
        if (update != null) {
            update.setVisible(showUpdateApps);
        }
    }

    /**
     * 抽屉顶部显示的是本机在局域网里的名字（设置里可改），和别的设备看到的保持一致。
     * 地址不在这里重复，顶栏那颗胶囊已经是它的入口。
     */
    private void refreshDrawerHeader() {
        if (drawerHeaderName == null) {
            return;
        }
        String name = Config.USER_NAME;
        if (name == null || name.trim().isEmpty()) {
            name = android.os.Build.MODEL;
        }
        drawerHeaderName.setText(name);
        String version = mUtil.getAppVersionName(this);
        drawerHeaderVersion.setText(StringUtils.isEmpty(version) ? getString(R.string.drawer_subtitle) : "v" + version);
    }

    /**
     * 退出会 stopService 打断传输，文案标红和其余入口区分开
     */
    private void markDestructiveItem() {
        MenuItem exit = mainNavDrawer.getMenu().findItem(R.id.menu_exit);
        if (exit == null) {
            return;
        }
        SpannableString title = new SpannableString(getString(R.string.exit));
        title.setSpan(new ForegroundColorSpan(themeColor(R.attr.errorTextColor)),
                0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        exit.setTitle(title);
    }

    public boolean isDrawerOpen() {
        return mainDrawerLayout != null && mainDrawerLayout.isDrawerOpen(GravityCompat.START);
    }

    public void closeDrawer() {
        if (isDrawerOpen()) {
            mainDrawerLayout.closeDrawer(GravityCompat.START);
        }
    }


    private void initFragment() {
        FragmentManager fragmentManager = getSupportFragmentManager();
        // 通过FragmentManager查找已存在的Fragment实例
        FragmentChat existingFragmentChat = (FragmentChat) fragmentManager.findFragmentByTag("FragmentChat");
        if (existingFragmentChat != null) {
            fragmentChat = existingFragmentChat;
        } else {
            fragmentChat = new FragmentChat();
        }
        // 检查fragmentList是否已包含fragmentChat，避免重复添加
        if (!fragmentList.contains(fragmentChat)) {
            fragmentList.add(fragmentChat);
        }
        FragmentFiles existingFragmentFiles = (FragmentFiles) fragmentManager.findFragmentByTag("FragmentFiles");
        int whichFragment = 0;
        if (existingFragmentFiles != null) {
            fragmentFiles = existingFragmentFiles;
            whichFragment = fragmentFiles.isHidden() ? 0 : 1;
        } else {
            fragmentFiles = new FragmentFiles();
        }
        // 检查fragmentList是否已包含fragmentFiles，避免重复添加
        if (!fragmentList.contains(fragmentFiles)) {
            fragmentList.add(fragmentFiles);
        }
        switchFragment(whichFragment);
    }


    private void switchFragment(int whichFragment) {
        if (whichFragmentIndex == whichFragment) {
            return;
        }
        whichFragmentIndex = whichFragment;
        if (whichFragment == 0) {
            tvRecord.setTextColor(getResources().getColor(R.color.text_select));
            tvFiles.setTextColor(getResources().getColor(R.color.textNotSelectColor));
            imgRecord.setColorFilter(getResources().getColor(R.color.text_select));
            imgFiles.setColorFilter(getResources().getColor(R.color.textNotSelectColor));
        } else {
            tvRecord.setTextColor(getResources().getColor(R.color.textNotSelectColor));
            tvFiles.setTextColor(getResources().getColor(R.color.text_select));
            imgRecord.setColorFilter(getResources().getColor(R.color.textNotSelectColor));
            imgFiles.setColorFilter(getResources().getColor(R.color.text_select));
        }
        Fragment fragment = fragmentList.get(whichFragment);
        setFragment(fragment);
    }


    public void setFragment(Fragment fragment) {
        int frameLayoutId = R.id.fl_container;

        if (fragment != null) {
            FragmentManager fragmentManager = getSupportFragmentManager();
            FragmentTransaction transaction = fragmentManager.beginTransaction();

            // 检查是否已经添加了该fragment
            if (fragment.isAdded()) {
                // 如果当前fragment不为空且不同于要显示的fragment，则隐藏当前fragment
                if (currentFragment != null && currentFragment != fragment) {
                    if (currentFragment.isAdded() && !currentFragment.isHidden()) {
                        transaction.hide(currentFragment);
                    }
                }
                // 显示目标fragment
                if (fragment.isHidden()) {
                    transaction.show(fragment);
                }
            } else {
                // 如果fragment未添加到FragmentManager中
                // 隐藏当前fragment（如果存在）
                if (currentFragment != null && currentFragment.isAdded()) {
                    transaction.hide(currentFragment);
                }
                // 添加新fragment，并指定tag便于查找
                String tag = null;
                if (fragment instanceof FragmentChat) {
                    tag = "FragmentChat";
                } else if (fragment instanceof FragmentFiles) {
                    tag = "FragmentFiles";
                }
                if (tag != null) {
                    transaction.add(frameLayoutId, fragment, tag);
                } else {
                    transaction.add(frameLayoutId, fragment);
                }
            }
            currentFragment = (BaseFragment) fragment;
            transaction.commitAllowingStateLoss();
        }
    }

    @Override
    public boolean onLongClick(View v) {
        switch (v.getId()) {
            case R.id.main_scan_code: {
                startActivity(new Intent(this, DeviceQrCodeActivity.class));
                break;
            }
            case R.id.main_ip:
            case R.id.qr_code: {
                if (StringUtils.isEmpty(ip)) {
                    T.s(R.string.ip_not_ready_hint);
                    break;
                }
                ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cb.setPrimaryClip(ClipData.newPlainText("text", ip));
                T.s((R.string.copied_to_clipboard));
                break;
            }
            case R.id.bottom_files: {
                fragmentFiles.clearSelect();
                fileSelects.clear();
                setSelectedCount(fileSelects.size());
                T.s(R.string.selected_data_has_been_cleared);
                break;
            }
            case R.id.bottom_send: {
                if (fileSelects.isEmpty()) {
                    T.s(R.string.please_select_file);
                    return false;
                }
                showSelectDeviceDialog(fileSelects);
                break;
            }
            default:
                break;
        }
        return true;
    }

    @Override
    public void onClick(View v) {
        switch (v.getId()) {
            case R.id.bottom_record: {
                switchFragment(0);
                showSortFileMenu_backup = showSearchFileTypes;
                showSearchFileTypes_backup = showSortFileMenu;
                showUpdateApps_backup = showUpdateApps;
                showSearchFileTypes = false;
                showSortFileMenu = false;
                showUpdateApps = false;
                syncDrawerItems();
                break;
            }
            case R.id.bottom_send: {
                if (fileSelects.isEmpty()) {
                    T.s(R.string.please_select_file);
                    return;
                }
                sendFiles(fileSelects);
                break;
            }
            case R.id.bottom_files: {
                switchFragment(1);
                showSearchFileTypes = showSortFileMenu_backup;
                showSortFileMenu = showSearchFileTypes_backup;
                showUpdateApps = showUpdateApps_backup;
                syncDrawerItems();
                break;
            }
            case R.id.main_scan_code: {
                //打开扫描界面
                IntentIntegrator intentIntegrator = new IntentIntegrator(this);
                intentIntegrator.setOrientationLocked(false);
                intentIntegrator.setDesiredBarcodeFormats(IntentIntegrator.ALL_CODE_TYPES);
                intentIntegrator.setCaptureActivity(ZxingActivity.class); // 设置自定义的activity是QRActivity
                intentIntegrator.setRequestCode(REQUEST_CODE);
                intentIntegrator.initiateScan();
                break;
            }
            case R.id.main_ip: {
                if (StringUtils.isEmpty(ip)) {
                    // 占位态没有可编码的内容，给一句解释比弹一张空二维码有用
                    T.s(R.string.ip_not_ready_hint);
                    break;
                }
                LayoutInflater inflater = getLayoutInflater();
                View view = inflater.inflate(R.layout.add_device_qrcode, null);
                ImageView qrCode = view.findViewById(R.id.qr_code);
                CheckBox qrIpv6 = view.findViewById(R.id.qr_ipv6);
                TextView tvIpAddress = view.findViewById(R.id.qr_tv_ip_address);
                String ipAddress = mainIp.getText().toString();
                tvIpAddress.setText(ipAddress);

                Bitmap qrcode = QrCodeUtils.qrcode(ipAddress, 800, 800);
                qrCode.setImageBitmap(qrcode);
                InfoDialog alertDialog = new InfoDialog(this);
                alertDialog.setCustomView(view);
                View closeBtn = view.findViewById(R.id.qr_close_button);
                // 共用版面里的关闭按钮只在弹窗这边亮出来，整页那个 Activity 保持隐藏
                closeBtn.setVisibility(View.VISIBLE);
                closeBtn.setOnClickListener(click -> alertDialog.dismiss());
                alertDialog.show();
                qrCode.setOnLongClickListener(this);
                qrIpv6.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (isChecked) {
                        List<NetInfo> ipv6NetInfoList = LANService.getInstance().getDeviceManager().ipv6NetInfoList;
                        if (ipv6NetInfoList.isEmpty()) {
                            T.s((R.string.failed_to_get_device_ipv6));
                            return;
                        }
                        ip = "http://[" + ipv6NetInfoList.get(0).getIp() + "]:" + Config.FILE_SERVER_PORT;
                        Bitmap qrcode1 = QrCodeUtils.qrcode(ip, 800, 800);
                        qrCode.setImageBitmap(qrcode1);
                        tvIpAddress.setText(ip);
                    } else {
                        ip = mainIp.getText().toString();
                        Bitmap qrcode1 = QrCodeUtils.qrcode(ip, 800, 800);
                        qrCode.setImageBitmap(qrcode1);
                    }
                    tvIpAddress.setText(ip);
                });
                break;
            }
            case R.id.bottom_delete_message_image:
                fragmentChat.deleteSelectedMessages();
                break;
            case R.id.bottom_delete_cancel:
                fragmentChat.exitCheckMode();
                break;
            case R.id.bottom_delete_select_all:
                fragmentChat.toggleSelectAll();
                break;
            default:
                break;
        }
    }

    /**
     * @author fgsq
     * @comments 设置多选删除模式
     * @date 2024/5/18 11:42
     */
    @SuppressLint("WrongConstant")
    public void setDeleteMode(boolean deleteMode) {
        fragmentChat.setChatEditVisibility(deleteMode);
        if (deleteMode) {
            bottomDeleteMessage.setVisibility(View.VISIBLE);
            bottomBottomMenu.setVisibility(View.GONE);
            fragmentChat.clearSelection();
            updateDeleteSelectionCount();
        } else {
            bottomDeleteMessage.setVisibility(View.GONE);
            bottomBottomMenu.setVisibility(View.VISIBLE);
        }
    }

    /**
     * 刷新多选删除栏的选中数量与全选按钮文案
     */
    @SuppressLint("SetTextI18n")
    public void updateDeleteSelectionCount() {
        if (bottomDeleteMessage == null || bottomDeleteMessage.getVisibility() != View.VISIBLE) {
            return;
        }
        int checked = fragmentChat.getCheckedCount();
        bottomDeleteCount.setText(getString(R.string.select_multi_count, checked));
        bottomDeleteSelectAll.setText(fragmentChat.isAllSelected() ? getString(R.string.unselect_all) : getString(R.string.select_all));
        bottomDeleteMessageImage.setEnabled(checked > 0);
    }

    /**
     * @author fgsq
     * @comments 发送单个文件
     * @date 2024/5/18 11:40
     */
    public void sendSingleFile(MessageFileContent fileInfo) {
        sendFiles(mUtil.singletonArrayList(fileInfo));
    }

    /**
     * @author fgsq
     * @comments 聊天列表长按重发文件
     * “新记录 vs 原位续传”必须等用户选完设备后才能确定, 故 fileId 的保留/清空放在设备回调里判断:
     * - 原记录已发送成功, 或所选设备与原发送设备不一致 → 清空 fileId, 发送端生成新随机 UUID → 新增一条消息;
     * - 原记录未成功且选择的是同一设备 → 保留 fileId → 命中原记录做断点续传(原位更新)。
     *
     * @param fileSource     已携带续传 fileId 的待发文件对象(重发新建, 非列表原记录)
     * @param originalToUser 原记录发送到的设备名
     * @param wasSuccess     原记录是否已发送成功
     */
    public void resendFromChat(MessageFileContent fileSource, String originalToUser, boolean wasSuccess) {
        if (Config.DEFAULT_SELECT_ONLY_ONE_DEVICE) {
            // 只有一个设备时默认选择这个设备发送文件
            Map<String, Device> onLineDevices = LANService.getInstance().getOnLineDevices();
            if (onLineDevices.size() == 1) {
                Device device = onLineDevices.values().iterator().next();
                T.s(R.string.default_send_to, device.getDevName());
                applyResendFileId(fileSource, device, originalToUser, wasSuccess);
                LANService.getInstance().fileSend(LANService.getInstance().getDeviceManager().getDevice(device), device, new LinkedList<>(Collections.singletonList(fileSource)));
                return;
            }
        }
        FileSendDialog dialog = new FileSendDialog(this, 1);
        // 重发一条已有记录只认一台目标：换设备要清 fileId、同设备要留着续传，两台就没法两头兼顾
        dialog.setShowAllDevices(false);
        dialog.setOnDeviceSelect(devices -> {
            Device device = devices.get(0);
            applyResendFileId(fileSource, device, originalToUser, wasSuccess);
            LANService.getInstance().fileSend(LANService.getInstance().getDeviceManager().getDevice(device), device, new LinkedList<>(Collections.singletonList(fileSource)));
        });
        dialog.show();
    }

    /**
     * 重发时根据“是否已成功 / 是否换了设备”决定是否清空 fileId。
     * 清空即让发送端生成新随机 UUID 从而新增一条消息; 保留则命中原记录原位续传。
     */
    private void applyResendFileId(MessageFileContent fileSource, Device device, String originalToUser, boolean wasSuccess) {
        boolean sameDevice = device != null && device.getDevName() != null && device.getDevName().equals(originalToUser);
        if (wasSuccess || !sameDevice) {
            fileSource.setFileId(null);
        }
    }

    public void showSelectDeviceDialog(List<MessageFileContent> fileSelects) {
        fileSelects = mUtil.deepCopyList(fileSelects);
        FileSendDialog dialog = new FileSendDialog(this, fileSelects.size());
        List<MessageFileContent> finalFileSelects = fileSelects;
        dialog.setOnDeviceSelect(devices -> {
            LANService.getInstance().fileSendGroup(devices, new LinkedList<>(finalFileSelects));
            fragmentFiles.clearSelect();
            finalFileSelects.clear();
            DataCenterActivity.this.fileSelects.clear();
            setSelectedCount(finalFileSelects.size());
        });
        dialog.show();
    }

    /**
     * @author fgsq
     * @comments 发送多个文件
     * @date 2024/5/18 11:40
     */
    public void sendFiles(List<MessageFileContent> fileSelects) {
        fileSelects = mUtil.deepCopyList(fileSelects);
        if (Config.DEFAULT_SELECT_ONLY_ONE_DEVICE) {
            // 只有一个设备时默认选择这个=设备发送文件
            Map<String, Device> onLineDevices = LANService.getInstance().getOnLineDevices();
            int size = onLineDevices.size();
            if (size == 1) {
                Device device = onLineDevices.values().iterator().next();
                T.s(R.string.default_send_to, device.getDevName());
                LANService.getInstance().fileSend(LANService.getInstance().getDeviceManager().getDevice(device), device, new LinkedList<>(fileSelects));
                fragmentFiles.clearSelect();
                fileSelects.clear();
                DataCenterActivity.this.fileSelects.clear();
                setSelectedCount(fileSelects.size());
                return;
            }
        }
        FileSendDialog dialog = new FileSendDialog(this, fileSelects.size());
        List<MessageFileContent> finalFileSelects = fileSelects;
        dialog.setOnDeviceSelect(devices -> {
            LANService.getInstance().fileSendGroup(devices, new LinkedList<>(finalFileSelects));
            fragmentFiles.clearSelect();
            finalFileSelects.clear();
            DataCenterActivity.this.fileSelects.clear();
            setSelectedCount(finalFileSelects.size());
        });
        dialog.show();
    }

    public void setSelectedCount(int count) {
        String str;
        if (count <= 0) {
            str = getString(R.string.file);
        } else if (count > 999) {
            str = getString(R.string.selected) + "(999+)";
        } else {
            str = getString(R.string.selected) + "(" + count + ")";
        }
        tvFiles.setText(str);
    }

    @SuppressLint("SetTextI18n")
    public boolean addASendFile(MessageFileContent fileInfo) {
        if (fileSelects.size() >= 1000) return false;
        fileSelects.add(fileInfo);
        setSelectedCount(fileSelects.size());
        return true;
    }

    public void removeSendFile(MessageFileContent fileInfo) {
        fileSelects.remove(fileInfo);
        setSelectedCount(fileSelects.size());
    }

    public void removeSendALL(List infos) {
        fileSelects.removeAll(infos);
        setSelectedCount(fileSelects.size());
    }

    public void removeSendALL() {
        fileSelects.clear();
    }

    @Override
    public void openOptionsMenu() {
        final View toolbar = getWindow().getDecorView().findViewById(R.id.main_toolbar);
        if (toolbar instanceof Toolbar) {
            ((Toolbar) toolbar).showOverflowMenu();
        } else {
            super.openOptionsMenu();
        }
    }

/*
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
     */
/*   if (event.getKeyCode() == KeyEvent.KEYCODE_MENU && event.getAction() == KeyEvent.ACTION_DOWN) {
            mainToobar.requestFocus();
            mainToobar.showOverflowMenu();
            // 禁止焦点转移
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        } else if (event.getKeyCode() == KeyEvent.KEYCODE_MENU && event.getAction() == KeyEvent.ACTION_UP) {
            // 禁止焦点转移
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            return true;
        }*//*

        return true;
    }
*/

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {

        return true;
    }

    /**
     * 获取外部分享的文件
     *
     * @return
     */
    public List<MessageFileContent> getExternalShareFiles(Intent intent) {
        List<MessageFileContent> uris = new ArrayList<>();
        if (intent == null || intent.getAction() == null) {
            return uris;
        }
        if (intent.getAction().equals(Intent.ACTION_VIEW)) {
            Uri uri = uri = intent.getData();
            if (uri == null) {
                return uris;
            }
            MessageUriContent uriFileInfo = new MessageUriContent(uri);
            uris.add(uriFileInfo);
        } else if (intent.getAction().equals(Intent.ACTION_SEND)) { // 单选文件发送
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null) {
                uri = intent.getData();
            }
            if (uri != null) {
                MessageUriContent uriFileInfo = new MessageUriContent(uri);
                uris.add(uriFileInfo);
            } else {
               /* String aPackage = intent.getPackage();
                System.out.println("aPackage = " + aPackage);
                Bundle bundle = intent.getExtras();
                if (bundle != null) {
                    // 获取 android.intent.extra.TEXT 数据
                    String text = bundle.getString(Intent.EXTRA_TEXT);
                    if (text != null) {
                        // 分离地址和链接
                        String[] parts = text.split(" ");
                        String locationName = "";
                        String mapLink = "";
                        if (parts.length == 1) {
                            locationName = "";
                            mapLink = parts[0];      // 高德地图链接
                        } else if (parts.length == 2) {
                            locationName = parts[0]; // 位置名称
                            mapLink = parts[1];      // 高德地图链接
                        }
                        MapInfo mapInfo = new MapInfo();
                        mapInfo.setName(locationName);
                        mapInfo.setPath(mapLink);
                        // 打印或使用解析后的数据
                        Log.d("MapData", "位置名称: " + locationName);
                        Log.d("MapData", "地图链接: " + mapLink);
                        uris.add(mapInfo);
                    }
                }*/
            }
        } else if (intent.getAction().equals(Intent.ACTION_SEND_MULTIPLE)) { // 多选文件发送
            List<Uri> files = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (files != null && !files.isEmpty()) {
                for (Uri file : files) {
                    MessageUriContent uriFileInfo = new MessageUriContent(file);
                    uris.add(uriFileInfo);
                }
            }
        }
        return uris;
    }


    @SuppressLint("WrongConstant")
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VISIT) {        // 保存目录访问权限
            if (data == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                Uri uri = data.getData();
                //这个是保存权限的
                getContentResolver()
                        .takePersistableUriPermission(
                                uri,
                                data.getFlags()
                                        & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        );//关键是这里，这个就是保存这个目录的访问权限
            }

        } else if (requestCode == SettingActivity.SETTING_REQUEST_CODE) {
            if (data == null) {
                return;
            }
            boolean portUpdate = data.getBooleanExtra("portUpdate", false);
            if (portUpdate) {
                showExitDialog();
            }
        } else if (requestCode == REQUEST_CODE) {
            IntentResult scanResult = IntentIntegrator.parseActivityResult(resultCode, data);
            String qrContent = scanResult.getContents();
            try {
                if (StringUtils.isEmpty(qrContent)) {
                    return;
                }
                if (!qrContent.contains("-")) {
                    throw new RuntimeException();
                }
                String[] split = qrContent.split("-");
                if (split.length != 4) {
                    throw new RuntimeException();
                }
                if (!split[0].equals(Config.KEY)) {
                    throw new RuntimeException();
                }
                try {
                    ThreadUtils.runThread(() -> {
                        boolean isIPV6 = split[1].equals("1");
//                        if (isIPV6) {
//                        }
                        String ip = split[2];
                        int port = Integer.parseInt(split[3]);
//                        PrefUtil prefUtil = App.getPrefUtil();
                        try {
//                            List<NetInfo> ipv6NetInfoList = NetWorkUtil.getOpenIpv6();
//                            if (ipv6NetInfoList.isEmpty()) {
//                                T.s((R.string.ipv6_address_not_found));
//                                return;
//                            }
                            Device device = null;
                            InetAddress inetAddress = null;
                            if (isIPV6) {
                                inetAddress = Inet6Address.getByName(ip);
                                device = LANService.getInstance().getDeviceManager().makeIPv6Device();
                            } else {
                                String[] split1 = ip.split(",");
                                Set<Device> localDevices = LANService.getInstance().getDeviceManager().localDevices;
                                flag:
                                for (Device localDevice : localDevices) {
                                    for (String s : split1) {
                                        if (NetWorkUtil.subNet(localDevice.getDevIP(), s, localDevice.getDevNetMask())) {
                                            inetAddress = InetAddress.getByName(s);
                                            device = localDevice;
                                            break flag;
                                        }
                                    }
                                }
                            }
                            if (inetAddress == null) {
                                T.s((R.string.ip_is_not_in_local_network));
                            }
                            Socket socket = LANService.getInstance().makeSocket(inetAddress, port);
                            DataEnc dataEnc = LANService.getInstance().getDeviceManager().makeDataEnc(device, null, 1024);
                            dataEnc.setCmd(LCmd.FS_ADD_DEVICE);
                            dataEnc.putBool(isIPV6);
                            InputStream inputStream = socket.getInputStream();
                            OutputStream outputStream = socket.getOutputStream();
                            outputStream.write(dataEnc.getData());
                            outputStream.flush();
                            TimeUnit.MILLISECONDS.sleep(10);
                            byte[] buffer = new byte[1024];
                            DataDec dataDec = new DataDec(buffer);
                            if (IOUtil.read(inputStream, buffer, 0, DataEnc.getHeaderSize()) != DataEnc.getHeaderSize())
                                return;
                            int thatLength = dataDec.getLength();
                            if (IOUtil.read(inputStream, buffer, DataEnc.getHeaderSize(), thatLength) != thatLength)
                                return;
                            // 设备端口
                            int devPort = dataDec.getInt();
                            // 设备ip
                            String devIp = dataDec.getString();
                            // 设备名
                            String devName = dataDec.getString();
                            // 设备类型
                            int devMode = dataDec.getInt();
                            // 设备唯一码
                            String uniqueUUid = dataDec.getString();
                            int dataVersion = dataDec.getInt();
                            boolean isIPv6 = dataDec.getBool();
                            Device addDevice = new Device();
                            addDevice.setDevPort(devPort);
                            addDevice.setDevIP(devIp);
                            addDevice.setIPv4(!isIPv6);
                            addDevice.setDevName(devName);
                            addDevice.setDevMode(devMode);
                            addDevice.setSetTime(System.currentTimeMillis());
                            addDevice.setDataVersion(dataVersion);
                            addDevice.setCanRemove(false);
                            addDevice.setUniqueUUid(uniqueUUid);
                            LANService.getInstance().addDevice(addDevice);
                            T.s(String.format(getString(R.string.add_device_successful), device.getDevName()));
                        } catch (IOException e) {
                            e.printStackTrace();
                        } catch (InterruptedException e) {
                            e.printStackTrace();
                        }

                    });
                } catch (Exception e) {
                    fragmentChat.setEditContent(qrContent);
                    LLog.error("addDevice", e);
                }
            } catch (RuntimeException e) {
                fragmentChat.setEditContent(qrContent);
                return;
            }
        }
    }

    // 隐藏底部导航
    public void hideBottom() {
        bottomLayout.setVisibility(View.GONE);
    }

    // 显示底部导航
    public void showBottom() {
        bottomLayout.setVisibility(View.VISIBLE);
    }


    /**
     * 退出前确认：这里会真的 stopService，正在传输的任务会被打断
     */
    private void confirmExit() {
        InfoDialog dialog = new InfoDialog(this, R.style.AlertDialogTheme);
        dialog.setTitle(getString(R.string.exit));
        dialog.setText(getString(R.string.exit_app_confirm));
        dialog.setOnClickListener(agree -> {
            if (!agree) {
                return;
            }
            stopService(new Intent(this, LANService.class));
            stopService(new Intent(this, MusicService.class));
            finish();
        });
        dialog.show();
    }


    @Override
    public boolean onKeyDown(int keyCode, KeyEvent keyEvent) {
        // 抽屉展开时返回键先收起，不要直接退到后台
        if (keyCode == KeyEvent.KEYCODE_BACK && isDrawerOpen()) {
            closeDrawer();
            return true;
        }
        if (currentFragment.onKeyDown(keyCode, keyEvent)) {
            return true;
        }
        if ((keyCode == KeyEvent.KEYCODE_BACK) && (keyEvent.getRepeatCount() == 0)) {
            if (!currentFragment.onBack()) {
                moveTaskToBack(true);
                return true;
            }
            if (bottomLayout.getVisibility() == View.GONE) {
                bottomLayout.setVisibility(View.VISIBLE);
                return true;
            }
        }
        return super.onKeyDown(keyCode, keyEvent);
    }

    /**
     * 选择一台在线设备作为被控方：由本机发起请求，对方同意后把它的屏幕投过来，
     * 本机触摸画面即可控制对方（走 V5 直连裸流，不经网页）。
     * 设备发现仍在 LANService，这里只负责挑目标并发起请求。
     */
    private void selectCastTarget() {
        if (ScreenCastViewerActivity.isActive()) {
            T.s(R.string.screen_cast_viewing_active);
            return;
        }
        if (ScreenCastControlRequester.isRequesting()) {
            T.s(R.string.screen_cast_control_request_waiting);
            return;
        }
        if (LANService.getInstance() == null) {
            T.s(R.string.lan_not_device);
            return;
        }
        DeviceSelectDialog dialog = new DeviceSelectDialog(this);
        dialog.setTitle(getString(R.string.screen_cast_select_title));
        dialog.setShowAllDevices(false);
        dialog.setOnDeviceSelect(device -> {
            if (device == null || device.getDevIP() == null) {
                T.s(R.string.screen_cast_no_target);
                return;
            }
            ScreenCastControlRequester.start(this, device);
        });
        dialog.show();
    }

    private void setSearchFileTypes() {
        Config.SEARCH_FLAG =
                JSONArray.parseObject(
                        prefUtil.getString(PreConfig.SEARCH_FILE_TYPES,
                                "[true, true, true, true]"), boolean[].class
                );
        final String[] cities = {
                getString(R.string.application),
                getString(R.string.media),
                getString(R.string.audio),
                getString(R.string.file)
        };
        InfoDialog dialog = new InfoDialog(DataCenterActivity.this);
        dialog.setTitle(R.string.search_file_category);
        dialog.setMultiChoiceItems(cities, Config.SEARCH_FLAG);
        dialog.setRightButtonText(getString(R.string.confirm));
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnMultiChoiceListener(new InfoDialog.OnMultiChoiceListener() {
            @Override
            public void onConfirm(boolean[] checkedItems) {
                String jsonString = JSON.toJSONString(Config.SEARCH_FLAG);
                prefUtil.saveString(PreConfig.SEARCH_FILE_TYPES, jsonString);
            }
            @Override
            public void onCancel() {
            }
        });
        dialog.show();
    }

    /**
     * 文件排序方式
     */
    private void setShowSortFileMenu() {
        final String[] cities = {
                getString(R.string.sort_name),
                getString(R.string.sort_size),
                getString(R.string.sort_time),
                getString(R.string.sort_name_desc),
                getString(R.string.sort_size_desc),
                getString(R.string.sort_time_desc),
        };
        int fileSortMethod = prefUtil.getInt(PreConfig.FILE_SORT_METHOD, 0);
        InfoDialog dialog = new InfoDialog(DataCenterActivity.this);
        dialog.setTitle(R.string.sort_mode_title);
        dialog.setSingleChoiceItems(cities, fileSortMethod);
        dialog.setRightButtonText(getString(R.string.confirm));
        dialog.setLeftButtonText(getString(R.string.cancel));
        dialog.setOnSingleChoiceListener(new InfoDialog.OnSingleChoiceListener() {
            @Override
            public void onConfirm(int selectedPosition) {
                prefUtil.saveInt(PreConfig.FILE_SORT_METHOD, selectedPosition);
                Message mMessage = Message.obtain();
                mMessage.what = LCmd.SERVICE_SYNC_SORT;
                sendHandleMessage(mMessage);
            }
            @Override
            public void onCancel() {
                prefUtil.saveInt(PreConfig.FILE_SORT_METHOD, fileSortMethod);
            }
        });
        dialog.show();
    }

    public void setSortFileTypeMenuVisible(boolean visible) {
        showSortFileMenu = visible;
        syncDrawerItems();
    }

    public void setShowUpdateApps(boolean visible) {
        showUpdateApps = visible;
        syncDrawerItems();
    }

    public void setSearchFileTypesVisible(boolean visible) {
        showSearchFileTypes = visible;
        syncDrawerItems();
    }

    public void updateAppsFromOtherDevice() {
        DeviceSelectDialog deviceSelectDialog = new DeviceSelectDialog(this);
        deviceSelectDialog.setOnDeviceSelect(device -> LANService.getInstance().updateAppsFromOtherDevice(device));
        deviceSelectDialog.show();
    }

    @Override
    public boolean onMenuItemClick(MenuItem menuItem) {
        switch (menuItem.getItemId()) {
            case R.id.menu_search_file_types:
                setSearchFileTypes();
                break;
            case R.id.menu_update_apps:
                updateAppsFromOtherDevice();
                break;
            case R.id.menu_sort_file_type:
                setShowSortFileMenu();
                break;
            case R.id.menu_setting:
                Intent intent = new Intent(this, SettingActivity.class);
                startActivityForResult(intent, SettingActivity.SETTING_REQUEST_CODE);
                break;
            case R.id.menu_about:
                startActivity(new Intent(this, AboutActivity.class));
                break;
            case R.id.menu_delete_message:
                if (fragmentChat != null) {
                    fragmentChat.messageDelete();
                }
                break;
            case R.id.menu_exit:
                confirmExit();
                break;
            case R.id.menu_drawing:
                startActivity(new Intent(this, DrawingActivity.class));
                break;
            case R.id.menu_cast_to_device:
                selectCastTarget();
                break;
//            case R.id.menu_acquire_advanced_version:
//                T.s("敬请期待。。。。");
//                break;打赏时候可以备注昵称,后期会将打赏名单放入网页

           /* case R.id.menu_camera_send:
                startActivity(new Intent(this, MainActivity.class));
                break;
            case R.id.menu_camera_recv:
                startActivity(new Intent(this, TestActivity.class));
                break;*/

        }
        return true;
    }


    /**
     * 预加载文件
     */
    public void preloadData() {
        ThreadUtils.runThread(() -> {
            DeviceDataScanner.scanInstalledApps(DataCenterActivity.this, true);
        });
        ThreadUtils.runThread(() -> {
            DeviceDataScanner.scanImages(DataCenterActivity.this, true);
            if (Config.MEDIA_SYNC) {
                LANService.getInstance().syncMedia();
            }
        });
        ThreadUtils.runThread(() -> {
            DeviceDataScanner.scanAudioFiles(DataCenterActivity.this, true);
        });
    }


    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        switch (buttonView.getId()) {
            case R.id.main_web_switch: {
                PrefUtil prefUtil = App.getPrefUtil();
                prefUtil.saveBoolean(PreConfig.WEB_SERCICE, isChecked);
                Config.WEB_SERVICE = isChecked;
                LANService instance = LANService.getInstance();
                Set<Device> localDevices = instance.getDeviceManager().localDevices;
                List<NetInfo> ipv6NetInfoList = instance.getDeviceManager().ipv6NetInfoList;
                if (isChecked) {
                    T.s((R.string.web_service_has_been_enabled));
                    if (!localDevices.isEmpty()) {
                        updateIP("http://" + localDevices.iterator().next().getDevIP() + ":" + Config.FILE_SERVER_PORT);
                    } else if (ipv6NetInfoList != null && !ipv6NetInfoList.isEmpty()) {
                        updateIP("http://[" + ipv6NetInfoList.get(0).getIp() + "]:" + Config.FILE_SERVER_PORT);
                    }
                } else {
                    T.s((R.string.web_service_has_been_disabled));
                    if (!localDevices.isEmpty()) {
                        updateIP(localDevices.iterator().next().getDevIP());
                    } else if (ipv6NetInfoList != null && !ipv6NetInfoList.isEmpty()) {
                        updateIP(ipv6NetInfoList.get(0).getIp());
                    }
                }
                break;
            }
            default:
                break;
        }
    }

    public void searchFile(String path, String str) {
        fragmentFiles.searchFile(path, str);
    }
}



























