package com.remote.wifi;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Switch;
import android.widget.Spinner;
import android.widget.ArrayAdapter;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU = 2002;
    private static final int REQUEST_PROJECTION = 2001;
    private TextView shizukuStatus;
    private TextView inputServiceStatus;
    private TextView projectionStatus;
    private TextView lanStatus;
    private TextView devicesView;
    private EditText ipInput;
    private Spinner bitrateSpinner;
    private Spinner fpsSpinner;
    private static final int[] FPS_VALUES = {15, 24, 30, 60};
    private static final int[] BITRATE_VALUES = {1000000, 2000000, 3000000, 4000000, 6000000, 8000000, 12000000};
    private LanDiscoveryService lanService;
    private IRemoteInputService remoteInputService;
    private Shizuku.UserServiceArgs userServiceArgs;

    private final Shizuku.OnRequestPermissionResultListener permissionListener =
        (requestCode, grantResult) -> runOnUiThread(() -> {
            refreshShizukuStatus();
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindInputService();
        });

    private final ServiceConnection userServiceConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            remoteInputService = IRemoteInputService.Stub.asInterface(service);
            if (lanService != null) lanService.setRemoteInputService(remoteInputService);
            try {
                inputServiceStatus.setText(remoteInputService.ping());
            } catch (Exception error) {
                inputServiceStatus.setText("Shizuku 输入服务连接异常：" + error.getMessage());
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            remoteInputService = null;
            if (lanService != null) lanService.setRemoteInputService(null);
            if (inputServiceStatus != null) inputServiceStatus.setText("Shizuku 输入服务已断开");
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        buildUi();
        refreshShizukuStatus();
        lanService = new LanDiscoveryService(this, new LanDiscoveryService.Listener() {
            @Override public void onDevicesChanged(String summary) {
                runOnUiThread(() -> {
                    if (devicesView != null) devicesView.setText(summary);
                });
            }
            @Override public void onStatus(String status) {
                runOnUiThread(() -> {
                    if (lanStatus != null) lanStatus.setText(status);
                });
            }
        });
        lanService.setAllowUnpairedControl(getPreferences(MODE_PRIVATE)
                .getBoolean("allow_unpaired_control", false));
        lanService.start();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        if (userServiceArgs != null) {
            try { Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true); }
            catch (Throwable ignored) { }
        }
        if (lanService != null) lanService.close();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(20));
        root.setGravity(Gravity.TOP);

        TextView title = new TextView(this);
        title.setText("局域网远程控制");
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        root.addView(title, params());

        TextView subtitle = new TextView(this);
        subtitle.setText("Android 7.0+ · 同一 Wi-Fi 双向连接");
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, params());

        shizukuStatus = new TextView(this);
        shizukuStatus.setTextSize(16);
        shizukuStatus.setPadding(0, dp(22), 0, dp(8));
        root.addView(shizukuStatus, params());

        Button check = new Button(this);
        check.setText("检查 Shizuku 授权");
        check.setOnClickListener(v -> refreshShizukuStatus());
        root.addView(check, params());

        Button authorize = new Button(this);
        authorize.setText("请求 Shizuku 授权");
        authorize.setOnClickListener(v -> requestShizukuPermission());
        root.addView(authorize, params());

        inputServiceStatus = new TextView(this);
        inputServiceStatus.setText("远程输入：尚未连接");
        inputServiceStatus.setPadding(0, dp(10), 0, dp(4));
        root.addView(inputServiceStatus, params());

        Button bindInput = new Button(this);
        bindInput.setText("连接 Shizuku 输入服务");
        bindInput.setOnClickListener(v -> bindInputService());
        root.addView(bindInput, params());

        Button testBack = new Button(this);
        testBack.setText("测试发送返回键");
        testBack.setOnClickListener(v -> sendTestKey(4));
        root.addView(testBack, params());

        Button testHome = new Button(this);
        testHome.setText("测试发送主页键");
        testHome.setOnClickListener(v -> sendTestKey(3));
        root.addView(testHome, params());

        projectionStatus = new TextView(this);
        projectionStatus.setText("屏幕采集：尚未授权");
        projectionStatus.setTextSize(16);
        projectionStatus.setPadding(0, dp(16), 0, dp(8));
        root.addView(projectionStatus, params());

        TextView bitrateTitle = new TextView(this);
        bitrateTitle.setText("屏幕传输码率");
        bitrateTitle.setTextSize(15);
        bitrateTitle.setPadding(0, dp(10), 0, dp(2));
        root.addView(bitrateTitle, params());

        bitrateSpinner = new Spinner(this);
        String[] bitrateLabels = {"1 Mbps（省流量）", "2 Mbps（默认）", "3 Mbps", "4 Mbps（更清晰）", "6 Mbps（高画质）", "8 Mbps", "12 Mbps（最高）"};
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
        bitrateSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent,
                    android.view.View view, int position, long id) {
                getPreferences(MODE_PRIVATE).edit()
                        .putInt("screen_bitrate_bps", BITRATE_VALUES[position]).apply();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        root.addView(bitrateSpinner, params());

        TextView fpsTitle = new TextView(this);
        fpsTitle.setText("屏幕传输帧率");
        fpsTitle.setTextSize(15);
        fpsTitle.setPadding(0, dp(10), 0, dp(2));
        root.addView(fpsTitle, params());

        fpsSpinner = new Spinner(this);
        String[] fpsLabels = {"15 FPS（省流量）", "24 FPS（流畅）", "30 FPS（默认）", "60 FPS（高帧率）"};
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
        fpsSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent,
                    android.view.View view, int position, long id) {
                getPreferences(MODE_PRIVATE).edit()
                        .putInt("screen_fps", FPS_VALUES[position]).apply();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        root.addView(fpsSpinner, params());

        Button projection = new Button(this);
        projection.setText("授权屏幕采集");
        projection.setOnClickListener(v -> requestProjection());
        root.addView(projection, params());

        Button stopProjection = new Button(this);
        stopProjection.setText("停止屏幕采集");
        stopProjection.setOnClickListener(v -> {
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.setAction(ScreenCaptureService.ACTION_STOP);
            startService(service);
            projectionStatus.setText("屏幕采集：已请求停止");
        });
        root.addView(stopProjection, params());

        lanStatus = new TextView(this);
        lanStatus.setTextSize(16);
        lanStatus.setPadding(0, dp(22), 0, dp(8));
        root.addView(lanStatus, params());

        devicesView = new TextView(this);
        devicesView.setTextSize(15);
        devicesView.setText("正在搜索设备…");
        devicesView.setPadding(dp(10), dp(10), dp(10), dp(10));
        root.addView(devicesView, params());

        Switch unpairedControl = new Switch(this);
        unpairedControl.setText("允许未配对设备直接控制（同一 Wi-Fi）");
        unpairedControl.setTextSize(15);
        unpairedControl.setPadding(0, dp(14), 0, dp(8));
        unpairedControl.setChecked(getPreferences(MODE_PRIVATE)
                .getBoolean("allow_unpaired_control", false));
        unpairedControl.setOnCheckedChangeListener((button, checked) -> {
            getPreferences(MODE_PRIVATE).edit()
                    .putBoolean("allow_unpaired_control", checked).apply();
            if (lanService != null) lanService.setAllowUnpairedControl(checked);
            lanStatus.setText(checked
                    ? "未配对控制已开启：同一 Wi-Fi 子网内的设备可发送点击、滑动和导航按键"
                    : "未配对控制已关闭：只允许设备发现和连接测试");
        });
        root.addView(unpairedControl, params());

        TextView manualTitle = new TextView(this);
        manualTitle.setText("手动连接设备 IP");
        manualTitle.setTextSize(15);
        manualTitle.setPadding(0, dp(12), 0, dp(4));
        root.addView(manualTitle, params());

        ipInput = new EditText(this);
        ipInput.setSingleLine(true);
        ipInput.setHint("例如：192.168.1.100");
        ipInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(ipInput, params());

        Button connect = new Button(this);
        connect.setText("测试连接（端口 38472）");
        connect.setOnClickListener(v -> testManualConnection());
        root.addView(connect, params());

        TextView remoteTitle = new TextView(this);
        remoteTitle.setText("远程控制（输入对方 IP，端口 38472）");
        remoteTitle.setTextSize(16);
        remoteTitle.setPadding(0, dp(18), 0, dp(6));
        root.addView(remoteTitle, params());

        Button remoteBack = new Button(this);
        remoteBack.setText("远程返回键");
        remoteBack.setOnClickListener(v -> sendRemoteCommand("WRC1|KEY|4"));
        root.addView(remoteBack, params());

        Button remoteHome = new Button(this);
        remoteHome.setText("远程主页键");
        remoteHome.setOnClickListener(v -> sendRemoteCommand("WRC1|KEY|3"));
        root.addView(remoteHome, params());

        Button remoteEnter = new Button(this);
        remoteEnter.setText("远程确认键");
        remoteEnter.setOnClickListener(v -> sendRemoteCommand("WRC1|KEY|66"));
        root.addView(remoteEnter, params());

        Button remoteCenterTap = new Button(this);
        remoteCenterTap.setText("远程点击屏幕中央");
        remoteCenterTap.setOnClickListener(v -> sendRemoteCommand("WRC1|TAP|5000|5000"));
        root.addView(remoteCenterTap, params());

        Button remoteSwipe = new Button(this);
        remoteSwipe.setText("远程向上滑动");
        remoteSwipe.setOnClickListener(v -> sendRemoteCommand("WRC1|SWIPE|5000|7500|5000|2500|350"));
        root.addView(remoteSwipe, params());

        Button viewScreen = new Button(this);
        viewScreen.setText("查看对方实时屏幕");
        viewScreen.setOnClickListener(v -> {
            String host = ipInput.getText().toString().trim();
            if (host.isEmpty()) {
                lanStatus.setText("请先输入正在采集屏幕的设备 IP");
                return;
            }
            Intent viewer = new Intent(this, ScreenViewerActivity.class);
            viewer.putExtra(ScreenViewerActivity.EXTRA_HOST, host);
            startActivity(viewer);
        });
        root.addView(viewScreen, params());

        TextView note = new TextView(this);
        note.setText("当前支持：同一 Wi-Fi 下远程输入与 H.264 屏幕流（视频端口 38473）。被控端需先授权屏幕采集，并开启未配对访问开关。");
        note.setTextSize(12);
        note.setPadding(0, dp(14), 0, 0);
        root.addView(note, params());
        setContentView(root);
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
            shizukuStatus.setText("Shizuku：状态检查失败");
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
            shizukuStatus.setText("无法请求 Shizuku 授权：" + error.getMessage());
        }
    }

    private void bindInputService() {
        try {
            if (!Shizuku.pingBinder()) {
                inputServiceStatus.setText("请先启动 Shizuku 服务");
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                inputServiceStatus.setText("请先授予本应用 Shizuku 权限");
                Shizuku.requestPermission(REQUEST_SHIZUKU);
                return;
            }
            if (remoteInputService != null) {
                if (lanService != null) lanService.setRemoteInputService(remoteInputService);
                inputServiceStatus.setText("Shizuku 输入服务已连接");
                return;
            }
            userServiceArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), RemoteInputUserService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("remote-input")
                    .tag("wifi-remote-input")
                    .version(1);
            inputServiceStatus.setText("正在连接 Shizuku 输入服务…");
            Shizuku.bindUserService(userServiceArgs, userServiceConnection);
        } catch (Throwable error) {
            inputServiceStatus.setText("输入服务启动失败：" + error.getMessage());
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
            inputServiceStatus.setText("发送按键失败：" + error.getMessage());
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
        String host = ipInput.getText().toString().trim();
        if (host.length() == 0) {
            lanStatus.setText("请先输入被控设备的局域网 IP");
            return;
        }
        if (lanService == null) {
            lanStatus.setText("局域网服务尚未启动");
            return;
        }
        lanStatus.setText("正在发送远程指令…");
        lanService.sendRemoteCommand(host, 38472, command,
                result -> runOnUiThread(() -> lanStatus.setText(result)));
    }

    private void testManualConnection() {
        String host = ipInput.getText().toString().trim();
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
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        startForegroundService(service);
                    } else {
                        startService(service);
                    }
                    projectionStatus.setText("屏幕采集：正在启动前台采集服务");
                } catch (Exception error) {
                    projectionStatus.setText("屏幕采集启动失败：" + error.getMessage());
                }
            } else {
                projectionStatus.setText("屏幕采集：未授权");
            }
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams params() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
    }
}
