package com.remote.wifi;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU = 2002;
    private static final int REQUEST_PROJECTION = 2001;
    private TextView shizukuStatus;
    private TextView projectionStatus;
    private TextView lanStatus;
    private TextView devicesView;
    private EditText ipInput;
    private LanDiscoveryService lanService;

    private final Shizuku.OnRequestPermissionResultListener permissionListener =
        (requestCode, grantResult) -> runOnUiThread(this::refreshShizukuStatus);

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
        lanService.start();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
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

        projectionStatus = new TextView(this);
        projectionStatus.setText("屏幕采集：尚未授权");
        projectionStatus.setTextSize(16);
        projectionStatus.setPadding(0, dp(16), 0, dp(8));
        root.addView(projectionStatus, params());

        Button projection = new Button(this);
        projection.setText("授权屏幕采集");
        projection.setOnClickListener(v -> requestProjection());
        root.addView(projection, params());

        lanStatus = new TextView(this);
        lanStatus.setTextSize(16);
        lanStatus.setPadding(0, dp(22), 0, dp(8));
        root.addView(lanStatus, params());

        devicesView = new TextView(this);
        devicesView.setTextSize(15);
        devicesView.setText("正在搜索设备…");
        devicesView.setPadding(dp(10), dp(10), dp(10), dp(10));
        root.addView(devicesView, params());

        TextView manualTitle = new TextView(this);
        manualTitle.setText("手动连接设备 IP");
        manualTitle.setTextSize(15);
        manualTitle.setPadding(0, dp(12), 0, dp(4));
        root.addView(manualTitle, params());

        ipInput = new EditText(this);
        ipInput.setSingleLine(true);
        ipInput.setHint("例如：192.168.1.100");
        ipInput.setInputType( android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(ipInput, params());

        Button connect = new Button(this);
        connect.setText("测试连接（端口 38472）");
        connect.setOnClickListener(v -> testManualConnection());
        root.addView(connect, params());

        TextView note = new TextView(this);
        note.setText("当前阶段：自动发现与 TCP 连通性测试。下一步接入屏幕视频和远程触控。");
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
            } else {
                Shizuku.requestPermission(REQUEST_SHIZUKU);
            }
        } catch (Throwable error) {
            shizukuStatus.setText("无法请求 Shizuku 授权：" + error.getMessage());
        }
    }

    private void requestProjection() {
        MediaProjectionManager manager =
            (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager != null) {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION);
        }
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
            projectionStatus.setText(resultCode == RESULT_OK
                    ? "屏幕采集：本次授权成功"
                    : "屏幕采集：未授权");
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
