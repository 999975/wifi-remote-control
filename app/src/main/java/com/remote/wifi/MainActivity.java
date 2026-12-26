package com.remote.wifi;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU = 2002;
    private static final int REQUEST_PROJECTION = 2001;
    private static final int[] FPS_VALUES = {15, 24, 30, 60};
    private static final int[] RESOLUTION_LONG_EDGE_VALUES = {1280, 1920};
    private static final int[] BITRATE_VALUES = {1000000, 2000000, 3000000, 4000000, 6000000, 8000000, 12000000};

    private TextView shizukuStatus;
    private TextView inputServiceStatus;
    private TextView projectionStatus;
    private TextView lanStatus;
    private LinearLayout devicesView;
    private EditText ipInput;
    private Spinner bitrateSpinner;
    private Spinner fpsSpinner;
    private Spinner resolutionSpinner;
    private FrameLayout pageHost;
    private LinearLayout bottomNav;
    private int selectedTab = 0;

    private static LanDiscoveryService sharedLanService;
    private LanDiscoveryService lanService;
    private IRemoteInputService remoteInputService;
    private Shizuku.UserServiceArgs userServiceArgs;
    private boolean inputServiceBinding;

    private final Shizuku.OnRequestPermissionResultListener permissionListener =
        (requestCode, grantResult) -> runOnUiThread(() -> {
            refreshShizukuStatus();
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindInputService();
        });

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () ->
            runOnUiThread(() -> {
                refreshShizukuStatus();
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    bindInputService();
                } else if (inputServiceStatus != null) {
                    inputServiceStatus.setText("Shizuku 已启动，等待本应用授权");
                }
            });

    private final Shizuku.OnBinderDeadListener binderDeadListener = () ->
            runOnUiThread(() -> {
                inputServiceBinding = false;
                remoteInputService = null;
                if (lanService != null) lanService.setRemoteInputService(null);
                if (inputServiceStatus != null) {
                    inputServiceStatus.setText("Shizuku 服务已断开，等待重新连接");
                }
            });

    private final ServiceConnection userServiceConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            inputServiceBinding = false;
            remoteInputService = IRemoteInputService.Stub.asInterface(service);
            if (lanService != null) lanService.setRemoteInputService(remoteInputService);
            try {
                if (inputServiceStatus != null) inputServiceStatus.setText(remoteInputService.ping());
            } catch (Exception error) {
                inputServiceStatus.setText("Shizuku 输入服务连接异常，请检查授权和服务状态");
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            inputServiceBinding = false;
            remoteInputService = null;
            if (lanService != null) lanService.setRemoteInputService(null);
            if (inputServiceStatus != null) inputServiceStatus.setText("Shizuku 输入服务已断开，正在尝试重连…");
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (!isFinishing() && Shizuku.pingBinder()
                        && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    bindInputService();
                }
            }, 1500L);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        Shizuku.addBinderReceivedListener(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        shizukuStatus = new TextView(this);
        inputServiceStatus = new TextView(this);
        buildUi();
        refreshShizukuStatus();
        LanDiscoveryService.Listener uiListener = new LanDiscoveryService.Listener() {
            @Override public void onDevicesChanged(String summary) {
                runOnUiThread(() -> {
                    updateDiscoveredDevices(summary);
                });
            }
            @Override public void onStatus(String status) {
                runOnUiThread(() -> {
                    if (lanStatus != null) lanStatus.setText(status);
                });
            }
        };
        if (sharedLanService == null) {
            sharedLanService = new LanDiscoveryService(getApplicationContext(), uiListener);
        } else {
            sharedLanService.setListener(uiListener);
        }
        lanService = sharedLanService;
        lanService.setAllowUnpairedControl(getPreferences(MODE_PRIVATE)
                .getBoolean("allow_unpaired_control", false));
        lanService.start();
        // A fresh app launch must bind the Shizuku input service automatically;
        // otherwise the LAN control server remains online but rejects every input.
        if (Shizuku.pingBinder()) {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindInputService();
            } else {
                inputServiceStatus.setText("Shizuku 已启动，请授予本应用权限后自动连接输入服务");
            }
        } else {
            inputServiceStatus.setText("请先启动 Shizuku 服务，启动后返回本应用连接输入服务");
        }
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        // Screen sharing and LAN control are app-process services. Do not stop them
        // or unbind Shizuku just because this Activity is sent to the background.
        super.onDestroy();
    }

    private void buildUi() {
        getWindow().setStatusBarColor(Color.rgb(246, 247, 250));
        getWindow().setNavigationBarColor(Color.WHITE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(246, 247, 250));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(12), dp(20), dp(12));
        header.setBackgroundColor(Color.WHITE);
        TextView title = new TextView(this);
        title.setText("局域网远程控制");
        title.setTextColor(Color.rgb(35, 39, 47));
        title.setTextSize(21);
        title.setTypeface(null, 1);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(44), 1));
        TextView menu = new TextView(this);
        menu.setText("⋮");
        menu.setTextSize(28);
        menu.setTextColor(Color.rgb(80, 88, 102));
        menu.setGravity(Gravity.CENTER);
        header.addView(menu, new LinearLayout.LayoutParams(dp(40), dp(44)));
        root.addView(header);

        pageHost = new FrameLayout(this);
        root.addView(pageHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(Color.WHITE);
        bottomNav.setElevation(dp(8));
        root.addView(bottomNav, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(62)));

        setContentView(root);
        buildBottomNavigation();
        showTab(0);
    }

    private void buildBottomNavigation() {
        bottomNav.removeAllViews();
        String[] labels = {"连接", "共享屏幕", "设置"};
        String[] symbols = {"⌁", "▣", "⚙"};
        for (int i = 0; i < labels.length; i++) {
            final int tab = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            TextView icon = new TextView(this);
            icon.setText(symbols[i]);
            icon.setTextSize(21);
            icon.setGravity(Gravity.CENTER);
            TextView text = new TextView(this);
            text.setText(labels[i]);
            text.setTextSize(11);
            text.setGravity(Gravity.CENTER);
            item.addView(icon);
            item.addView(text);
            item.setOnClickListener(v -> showTab(tab));
            bottomNav.addView(item, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1));
        }
        updateNavigationColors();
    }

    private void updateNavigationColors() {
        for (int i = 0; i < bottomNav.getChildCount(); i++) {
            LinearLayout item = (LinearLayout) bottomNav.getChildAt(i);
            int color = i == selectedTab ? Color.rgb(55, 105, 210) : Color.rgb(125, 131, 143);
            for (int j = 0; j < item.getChildCount(); j++) {
                ((TextView) item.getChildAt(j)).setTextColor(color);
            }
        }
    }

    private void showTab(int tab) {
        selectedTab = tab;
        updateNavigationColors();
        pageHost.removeAllViews();
        View page;
        if (tab == 0) page = buildConnectionPage();
        else if (tab == 1) page = buildSharePage();
        else page = buildSettingsPage();
        pageHost.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (tab == 2) refreshShizukuStatus();
    }

    private ScrollView createPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(18), dp(16), dp(22));
        scroll.addView(content);
        scroll.setTag(content);
        return scroll;
    }

    private LinearLayout pageContent(ScrollView page) {
        return (LinearLayout) page.getTag();
    }

    private View buildConnectionPage() {
        ScrollView page = createPage();
        LinearLayout content = pageContent(page);

        addHeading(content, "连接到设备", "输入对方设备的局域网地址");
        LinearLayout connectCard = card();
        connectCard.setGravity(Gravity.CENTER_VERTICAL);
        connectCard.setPadding(dp(14), dp(8), dp(8), dp(8));
        ipInput = new EditText(this);
        ipInput.setSingleLine(true);
        ipInput.setFocusable(true);
        ipInput.setFocusableInTouchMode(true);
        ipInput.setCursorVisible(true);
        ipInput.setTextSize(17);
        ipInput.setTextColor(Color.rgb(38, 43, 52));
        ipInput.setHint("请输入设备 IP，例如：192.168.1.100");
        // Use the standard text keyboard so dots and IPv4/IPv6 punctuation can be entered.
        ipInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ipInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        ipInput.setBackgroundColor(Color.TRANSPARENT);
        if (android.os.Build.VERSION.SDK_INT >= 21) ipInput.setShowSoftInputOnFocus(true);
        connectCard.addView(ipInput, new LinearLayout.LayoutParams(0, dp(52), 1));
        TextView connect = new TextView(this);
        connect.setText("→");
        connect.setTextSize(30);
        connect.setTextColor(Color.WHITE);
        connect.setGravity(Gravity.CENTER);
        connect.setBackground(round(Color.rgb(55, 105, 210), dp(12)));
        connectCard.addView(connect, new LinearLayout.LayoutParams(dp(52), dp(48)));
        connect.setOnClickListener(v -> openRemoteScreen());
        content.addView(connectCard, matchWrap());

        Button test = makeButton("测试局域网连接");
        test.setOnClickListener(v -> testManualConnection());
        content.addView(test, matchWrap());

        addHeading(content, "快速操作", "连接成功后可发送导航和触控操作");
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.addView(makeSmallAction("返回", () -> sendRemoteCommand("WRC1|KEY|4")),
                new LinearLayout.LayoutParams(0, dp(68), 1));
        controls.addView(makeSmallAction("主页", () -> sendRemoteCommand("WRC1|KEY|3")),
                new LinearLayout.LayoutParams(0, dp(68), 1));
        controls.addView(makeSmallAction("确认", () -> sendRemoteCommand("WRC1|KEY|66")),
                new LinearLayout.LayoutParams(0, dp(68), 1));
        content.addView(controls, matchWrap());

        LinearLayout moreControls = new LinearLayout(this);
        moreControls.setOrientation(LinearLayout.HORIZONTAL);
        moreControls.addView(makeSmallAction("点击屏幕中央",
                () -> sendRemoteCommand("WRC1|TAP|5000|5000")),
                new LinearLayout.LayoutParams(0, dp(68), 1));
        moreControls.addView(makeSmallAction("向上滑动",
                () -> sendRemoteCommand("WRC1|SWIPE|5000|7500|5000|2500|350")),
                new LinearLayout.LayoutParams(0, dp(68), 1));
        content.addView(moreControls, matchWrap());

        addHeading(content, "附近设备", "自动发现同一无线网络中的设备");
        LinearLayout deviceCard = card();
        devicesView = new LinearLayout(this);
        devicesView.setOrientation(LinearLayout.VERTICAL);
        TextView searching = new TextView(this);
        searching.setText("正在搜索设备…");
        searching.setTextSize(14);
        searching.setTextColor(Color.rgb(65, 72, 84));
        searching.setPadding(dp(4), dp(8), dp(4), dp(8));
        devicesView.addView(searching, matchWrap());
        deviceCard.addView(devicesView, matchWrap());
        content.addView(deviceCard, matchWrap());

        lanStatus = new TextView(this);
        lanStatus.setText("局域网服务正在启动…");
        lanStatus.setTextSize(13);
        lanStatus.setTextColor(Color.rgb(95, 103, 117));
        lanStatus.setPadding(dp(4), dp(10), dp(4), dp(8));
        content.addView(lanStatus, matchWrap());

        Button view = makeButton("查看对方实时屏幕");
        view.setOnClickListener(v -> openRemoteScreen());
        content.addView(view, matchWrap());
        return page;
    }

    private View buildSharePage() {
        ScrollView page = createPage();
        LinearLayout content = pageContent(page);
        addHeading(content, "共享本机屏幕", "允许同一无线网络中的设备查看并控制本机");

        LinearLayout statusCard = card();
        TextView stateTitle = new TextView(this);
        stateTitle.setText("屏幕采集状态");
        stateTitle.setTextSize(16);
        stateTitle.setTypeface(null, 1);
        stateTitle.setTextColor(Color.rgb(40, 45, 55));
        statusCard.addView(stateTitle, matchWrap());
        projectionStatus = new TextView(this);
        projectionStatus.setText("尚未授权屏幕采集");
        projectionStatus.setTextSize(14);
        projectionStatus.setTextColor(Color.rgb(95, 103, 117));
        projectionStatus.setPadding(0, dp(10), 0, dp(4));
        statusCard.addView(projectionStatus, matchWrap());
        content.addView(statusCard, matchWrap());

        Button start = makeButton("开始共享屏幕");
        start.setOnClickListener(v -> requestProjection());
        content.addView(start, matchWrap());
        Button stop = makeButton("停止共享屏幕");
        stop.setOnClickListener(v -> {
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.setAction(ScreenCaptureService.ACTION_STOP);
            startService(service);
            projectionStatus.setText("已请求停止屏幕采集");
        });
        content.addView(stop, matchWrap());

        addHeading(content, "输入控制权限", "使用 Shizuku 执行受限的点击、滑动和导航操作");
        LinearLayout inputCard = card();
        inputServiceStatus = new TextView(this);
        inputServiceStatus.setText("Shizuku 输入服务：尚未连接");
        inputServiceStatus.setTextSize(14);
        inputServiceStatus.setTextColor(Color.rgb(65, 72, 84));
        inputCard.addView(inputServiceStatus, matchWrap());
        Button bind = makeButton("连接 Shizuku 输入服务");
        bind.setOnClickListener(v -> bindInputService());
        inputCard.addView(bind, matchWrap());
        content.addView(inputCard, matchWrap());
        return page;
    }

    private View buildSettingsPage() {
        ScrollView page = createPage();
        LinearLayout content = pageContent(page);
        addHeading(content, "设置", "连接、安全与屏幕画面传输");

        LinearLayout shizukuCard = card();
        TextView shizukuTitle = new TextView(this);
        shizukuTitle.setText("Shizuku 服务");
        shizukuTitle.setTextSize(16);
        shizukuTitle.setTypeface(null, 1);
        shizukuTitle.setTextColor(Color.rgb(40, 45, 55));
        shizukuCard.addView(shizukuTitle, matchWrap());
        shizukuStatus = new TextView(this);
        shizukuStatus.setTextSize(14);
        shizukuStatus.setTextColor(Color.rgb(95, 103, 117));
        shizukuStatus.setPadding(0, dp(8), 0, dp(8));
        shizukuCard.addView(shizukuStatus, matchWrap());
        inputServiceStatus = new TextView(this);
        inputServiceStatus.setText("Shizuku 输入服务：尚未连接");
        inputServiceStatus.setTextSize(13);
        inputServiceStatus.setTextColor(Color.rgb(95, 103, 117));
        inputServiceStatus.setPadding(0, dp(4), 0, dp(8));
        shizukuCard.addView(inputServiceStatus, matchWrap());
        Button check = makeButton("检查 Shizuku 授权");
        check.setOnClickListener(v -> refreshShizukuStatus());
        shizukuCard.addView(check, matchWrap());
        Button authorize = makeButton("请求 Shizuku 授权");
        authorize.setOnClickListener(v -> requestShizukuPermission());
        shizukuCard.addView(authorize, matchWrap());
        Button bind = makeButton("连接输入服务");
        bind.setOnClickListener(v -> bindInputService());
        shizukuCard.addView(bind, matchWrap());
        Button testBack = makeButton("测试返回键");
        testBack.setOnClickListener(v -> sendTestKey(4));
        shizukuCard.addView(testBack, matchWrap());
        content.addView(shizukuCard, matchWrap());

        addHeading(content, "无障碍控制", "优先使用 Android 无障碍手势，Shizuku 作为备用方式");
        LinearLayout accessibilityCard = card();
        TextView accessibilityStatus = new TextView(this);
        accessibilityStatus.setTextSize(13);
        accessibilityStatus.setTextColor(Color.rgb(75, 82, 94));
        accessibilityStatus.setText(isAccessibilityEnabled()
                ? "无障碍服务：系统已开启；实际连接状态以服务运行为准"
                : "无障碍服务：尚未开启，请进入系统设置手动授权");
        accessibilityCard.addView(accessibilityStatus, matchWrap());
        Switch preferAccessibility = new Switch(this);
        preferAccessibility.setText("优先使用无障碍控制（推荐）");
        preferAccessibility.setTextSize(14);
        preferAccessibility.setTextColor(Color.rgb(45, 51, 62));
        preferAccessibility.setChecked(getSharedPreferences("remote_control_settings", MODE_PRIVATE)
                .getBoolean("prefer_accessibility", true));
        preferAccessibility.setOnCheckedChangeListener((button, checked) ->
                getSharedPreferences("remote_control_settings", MODE_PRIVATE).edit()
                        .putBoolean("prefer_accessibility", checked).apply());
        accessibilityCard.addView(preferAccessibility, matchWrap());
        Button enableAccessibility = makeButton("打开无障碍服务设置");
        enableAccessibility.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
            catch (Exception error) {
                accessibilityStatus.setText("无法打开系统无障碍设置，请在系统设置中手动查找。");
            }
        });
        accessibilityCard.addView(enableAccessibility, matchWrap());
        TextView accessibilityHint = new TextView(this);
        accessibilityHint.setText("点击和滑动优先由无障碍服务执行；还可读取当前窗口的文字、控件类型、资源 ID 和位置。无障碍不可用时，触控操作自动回退到已授权的 Shizuku。");
        accessibilityHint.setTextSize(12);
        accessibilityHint.setTextColor(Color.rgb(125, 132, 145));
        accessibilityHint.setPadding(0, dp(7), 0, 0);
        accessibilityCard.addView(accessibilityHint, matchWrap());
        content.addView(accessibilityCard, matchWrap());

        addHeading(content, "屏幕传输", "根据网络状况调整画质和流畅度");
        LinearLayout videoCard = card();
        addLabel(videoCard, "传输码率");
        bitrateSpinner = new Spinner(this);
        String[] bitrateLabels = {"1 兆比特/秒（省流量）", "2 兆比特/秒（默认）", "3 兆比特/秒", "4 兆比特/秒（更清晰）",
                "6 兆比特/秒（高画质）", "8 兆比特/秒", "12 兆比特/秒（最高）"};
        ArrayAdapter<String> bitrateAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, bitrateLabels);
        bitrateAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        bitrateSpinner.setAdapter(bitrateAdapter);
        int savedBitrate = getPreferences(MODE_PRIVATE).getInt("screen_bitrate_bps", 2000000);
        int selectedBitrate = 1;
        for (int i = 0; i < BITRATE_VALUES.length; i++) {
            if (BITRATE_VALUES[i] == savedBitrate) selectedBitrate = i;
        }
        bitrateSpinner.setSelection(selectedBitrate);
        bitrateSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                getPreferences(MODE_PRIVATE).edit()
                        .putInt("screen_bitrate_bps", BITRATE_VALUES[position]).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        videoCard.addView(bitrateSpinner, matchWrap());

        addLabel(videoCard, "传输分辨率");
        resolutionSpinner = new Spinner(this);
        String[] resolutionLabels = {"720P（较省流量，推荐）", "1080P（更清晰，需要更高带宽）"};
        ArrayAdapter<String> resolutionAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, resolutionLabels);
        resolutionAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        resolutionSpinner.setAdapter(resolutionAdapter);
        int savedResolution = getPreferences(MODE_PRIVATE).getInt("screen_resolution_long_edge", 1280);
        resolutionSpinner.setSelection(savedResolution >= 1920 ? 1 : 0);
        resolutionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                getPreferences(MODE_PRIVATE).edit()
                        .putInt("screen_resolution_long_edge", RESOLUTION_LONG_EDGE_VALUES[position]).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        videoCard.addView(resolutionSpinner, matchWrap());

        addLabel(videoCard, "传输帧率");
        fpsSpinner = new Spinner(this);
        String[] fpsLabels = {"每秒 15 帧（省流量）", "每秒 24 帧（流畅）", "每秒 30 帧（默认）", "每秒 60 帧（高帧率）"};
        ArrayAdapter<String> fpsAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, fpsLabels);
        fpsAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        fpsSpinner.setAdapter(fpsAdapter);
        int savedFps = getPreferences(MODE_PRIVATE).getInt("screen_fps", 30);
        int selectedFps = 2;
        for (int i = 0; i < FPS_VALUES.length; i++) {
            if (FPS_VALUES[i] == savedFps) selectedFps = i;
        }
        fpsSpinner.setSelection(selectedFps);
        fpsSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                getPreferences(MODE_PRIVATE).edit()
                        .putInt("screen_fps", FPS_VALUES[position]).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        videoCard.addView(fpsSpinner, matchWrap());
        content.addView(videoCard, matchWrap());

        addHeading(content, "局域网访问", "未配对直连只适合可信任的无线网络");
        LinearLayout accessCard = card();
        Switch unpairedControl = new Switch(this);
        unpairedControl.setText("允许未配对设备直接控制");
        unpairedControl.setTextSize(15);
        unpairedControl.setTextColor(Color.rgb(45, 51, 62));
        unpairedControl.setChecked(getPreferences(MODE_PRIVATE)
                .getBoolean("allow_unpaired_control", false));
        unpairedControl.setOnCheckedChangeListener((button, checked) -> {
            getPreferences(MODE_PRIVATE).edit()
                    .putBoolean("allow_unpaired_control", checked).apply();
            if (lanService != null) lanService.setAllowUnpairedControl(checked);
            if (lanStatus != null) lanStatus.setText(checked
                    ? "未配对控制已开启：同一无线网络内的设备可发送点击、滑动和导航操作"
                    : "未配对控制已关闭：只允许设备发现和连接测试");
        });
        accessCard.addView(unpairedControl, matchWrap());
        TextView warning = new TextView(this);
        warning.setText("开启后，同一无线网络内的设备无需配对即可发送控制指令。请勿在公共无线网络下启用。");
        warning.setTextSize(12);
        warning.setTextColor(Color.rgb(130, 88, 45));
        warning.setPadding(0, dp(8), 0, 0);
        accessCard.addView(warning, matchWrap());
        content.addView(accessCard, matchWrap());

        return page;
    }

    private void updateDiscoveredDevices(String summary) {
        if (devicesView == null) return;
        devicesView.removeAllViews();
        if (summary == null || summary.trim().isEmpty() || ("尚未发现其他设备".equals(summary.trim()) || "尚未发现正在共享屏幕的设备".equals(summary.trim()))) {
            TextView empty = new TextView(this);
            empty.setText("暂未发现正在共享屏幕的设备，请让对方打开“共享屏幕”并连接同一 Wi-Fi。");
            empty.setTextSize(13);
            empty.setTextColor(Color.rgb(95, 103, 117));
            empty.setPadding(dp(4), dp(10), dp(4), dp(10));
            devicesView.addView(empty, matchWrap());
            return;
        }
        String[] rows = summary.split("\\n");
        for (String row : rows) {
            int split = row.lastIndexOf("  ");
            if (split <= 0 || split + 2 >= row.length()) continue;
            String name = row.substring(0, split).trim();
            String endpoint = row.substring(split + 2).trim();
            int colon = endpoint.lastIndexOf(':');
            String host = colon > 0 ? endpoint.substring(0, colon) : endpoint;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(dp(12), dp(11), dp(12), dp(11));
            item.setBackground(round(Color.rgb(246, 248, 252), dp(10)));
            TextView deviceName = new TextView(this);
            deviceName.setText(name);
            deviceName.setTextSize(15);
            deviceName.setTypeface(null, 1);
            deviceName.setTextColor(Color.rgb(38, 43, 52));
            item.addView(deviceName, matchWrap());
            TextView deviceAddress = new TextView(this);
            deviceAddress.setText(host + "    点击连接实时屏幕");
            deviceAddress.setTextSize(12);
            deviceAddress.setTextColor(Color.rgb(95, 103, 117));
            item.addView(deviceAddress, matchWrap());
            item.setOnClickListener(v -> openRemoteScreen(host));
            LinearLayout.LayoutParams lp = matchWrap();
            lp.bottomMargin = dp(7);
            devicesView.addView(item, lp);
        }
        if (devicesView.getChildCount() == 0) {
            TextView empty = new TextView(this);
            empty.setText("发现设备信息异常，请刷新后重试。");
            empty.setTextSize(13);
            empty.setTextColor(Color.rgb(95, 103, 117));
            devicesView.addView(empty, matchWrap());
        }
    }

    private void openRemoteScreen(String selectedHost) {
        String host = selectedHost == null ? "" : selectedHost.trim();
        if (host.isEmpty()) return;
        if (ipInput != null) ipInput.setText(host);
        Intent viewer = new Intent(this, ScreenViewerActivity.class);
        viewer.putExtra(ScreenViewerActivity.EXTRA_HOST, host);
        startActivity(viewer);
    }

    private void openRemoteScreen() {
        String host = ipInput == null ? "" : ipInput.getText().toString().trim();
        if (host.isEmpty()) {
            if (lanStatus != null) lanStatus.setText("请先输入正在共享屏幕的设备 IP");
            return;
        }
        Intent viewer = new Intent(this, ScreenViewerActivity.class);
        viewer.putExtra(ScreenViewerActivity.EXTRA_HOST, host);
        startActivity(viewer);
    }

    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) return false;
        String component = new ComponentName(this, RemoteAccessibilityService.class)
                .flattenToString();
        for (String item : enabled.split(":")) {
            if (component.equalsIgnoreCase(item)) return true;
        }
        return false;
    }

    private void refreshShizukuStatus() {
        if (shizukuStatus == null) return;
        try {
            if (!Shizuku.pingBinder()) {
                shizukuStatus.setText("Shizuku：服务未启动或未连接");
                return;
            }
            shizukuStatus.setText(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    ? "Shizuku：已连接，应用已获授权"
                    : "Shizuku：已连接，应用尚未获授权");
        } catch (Throwable error) {
            shizukuStatus.setText("Shizuku：状态检查失败，请检查服务状态");
        }
    }

    private void requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                shizukuStatus.setText("请先在 Shizuku 中启动服务。");
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshShizukuStatus();
                bindInputService();
            } else {
                Shizuku.requestPermission(REQUEST_SHIZUKU);
            }
        } catch (Throwable error) {
            shizukuStatus.setText("无法请求 Shizuku 授权，请检查 Shizuku 服务后重试。");
        }
    }

    private void bindInputService() {
        try {
            if (!Shizuku.pingBinder()) {
                inputServiceStatus.setText("请先启动 Shizuku 服务");
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                inputServiceStatus.setText("本应用尚未获得 Shizuku 授权，请在设置中手动授权一次");
                return;
            }
            if (remoteInputService != null) {
                if (lanService != null) lanService.setRemoteInputService(remoteInputService);
                inputServiceStatus.setText("Shizuku 输入服务已连接");
                return;
            }
            if (inputServiceBinding) {
                inputServiceStatus.setText("正在连接 Shizuku 输入服务…");
                return;
            }
            inputServiceBinding = true;
            userServiceArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), RemoteInputUserService.class.getName()))
                    // Keep the privileged input helper alive across temporary client
                    // disconnections; it still requires the user's one-time Shizuku grant.
                    .daemon(true)
                    .processNameSuffix("remote-input")
                    .tag("wifi-remote-input")
                    .version(2);
            inputServiceStatus.setText("正在连接 Shizuku 输入服务…");
            Shizuku.bindUserService(userServiceArgs, userServiceConnection);
        } catch (Throwable error) {
            inputServiceBinding = false;
            inputServiceStatus.setText("输入服务启动失败：" + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage()));
        }
    }

    private void sendTestKey(int keyCode) {
        if (remoteInputService == null) {
            inputServiceStatus.setText("请先连接 Shizuku 输入服务");
            return;
        }
        try {
            inputServiceStatus.setText(remoteInputService.key(keyCode));
        } catch (Exception error) {
            inputServiceStatus.setText("发送按键失败，请检查连接状态。");
        }
    }

    private void requestProjection() {
        MediaProjectionManager manager =
            (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager != null) {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION);
        }
    }

    private void sendRemoteCommand(String command) {
        String host = ipInput == null ? "" : ipInput.getText().toString().trim();
        if (host.length() == 0) {
            if (lanStatus != null) lanStatus.setText("请先输入被控设备的局域网 IP");
            return;
        }
        if (lanService == null) {
            if (lanStatus != null) lanStatus.setText("局域网服务尚未启动");
            return;
        }
        lanStatus.setText("正在发送远程指令…");
        lanService.sendRemoteCommand(host, 38472, command,
                result -> runOnUiThread(() -> lanStatus.setText(result)));
    }

    private void testManualConnection() {
        String host = ipInput == null ? "" : ipInput.getText().toString().trim();
        if (host.length() == 0) {
            lanStatus.setText("请先输入对方设备的局域网 IP");
            return;
        }
        lanStatus.setText("正在连接 " + host + "…");
        lanService.testConnection(host, 38472,
                result -> runOnUiThread(() -> lanStatus.setText(result)));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PROJECTION && projectionStatus != null) {
            if (resultCode == RESULT_OK && data != null) {
                Intent service = new Intent(this, ScreenCaptureService.class);
                service.setAction(ScreenCaptureService.ACTION_START);
                service.putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode);
                service.putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data);
                int bitrate = getPreferences(MODE_PRIVATE)
                        .getInt("screen_bitrate_bps", 2000000);
                service.putExtra(ScreenCaptureService.EXTRA_BIT_RATE_BPS, bitrate);
                int fps = getPreferences(MODE_PRIVATE).getInt("screen_fps", 30);
                service.putExtra(ScreenCaptureService.EXTRA_FRAME_RATE, fps);
                int resolution = getPreferences(MODE_PRIVATE)
                        .getInt("screen_resolution_long_edge", 1280);
                service.putExtra(ScreenCaptureService.EXTRA_MAX_LONG_EDGE, resolution);
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(service);
                    else startService(service);
                    projectionStatus.setText("屏幕采集：正在启动前台采集服务");
                } catch (Exception error) {
                    projectionStatus.setText("屏幕共享启动失败，请重新授权屏幕录制并重试。");
                }
            } else {
                projectionStatus.setText("屏幕采集：未授权");
            }
        }
    }

    private void addHeading(LinearLayout parent, String title, String subtitle) {
        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextSize(19);
        heading.setTypeface(null, 1);
        heading.setTextColor(Color.rgb(35, 40, 50));
        heading.setPadding(dp(2), dp(12), dp(2), dp(4));
        parent.addView(heading, matchWrap());
        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextSize(12);
        sub.setTextColor(Color.rgb(125, 132, 145));
        sub.setPadding(dp(2), 0, dp(2), dp(12));
        parent.addView(sub, matchWrap());
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(round(Color.WHITE, dp(14)));
        card.setElevation(dp(1));
        return card;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private Button makeButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setTextColor(Color.rgb(55, 105, 210));
        button.setBackground(round(Color.WHITE, dp(12)));
        button.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(8);
        button.setLayoutParams(lp);
        return button;
    }

    private View makeSmallAction(String text, Runnable action) {
        TextView button = new TextView(this);
        button.setText(text);
        button.setTextSize(14);
        button.setTextColor(Color.rgb(55, 105, 210));
        button.setGravity(Gravity.CENTER);
        button.setBackground(round(Color.WHITE, dp(12)));
        button.setElevation(dp(1));
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(58), 1);
        lp.setMargins(dp(3), dp(2), dp(3), dp(6));
        button.setLayoutParams(lp);
        return button;
    }

    private void addLabel(LinearLayout parent, String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(14);
        label.setTextColor(Color.rgb(75, 82, 94));
        label.setPadding(0, dp(6), 0, dp(2));
        parent.addView(label, matchWrap());
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}