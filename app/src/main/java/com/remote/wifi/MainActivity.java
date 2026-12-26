package com.remote.wifi;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU = 2002;
    private TextView shizukuStatus;
    private TextView projectionStatus;

    private final Shizuku.OnRequestPermissionResultListener permissionListener =
        (requestCode, grantResult) -> runOnUiThread(this::refreshShizukuStatus);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        buildUi();
        refreshShizukuStatus();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(20));
        root.setGravity(Gravity.TOP);

        TextView title = new TextView(this);
        title.setText("局域网远程控制");
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        root.addView(title, params());

        TextView subtitle = new TextView(this);
        subtitle.setText("Android 7.0+ · Wi-Fi 局域网直连");
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, params());

        shizukuStatus = new TextView(this);
        shizukuStatus.setTextSize(16);
        shizukuStatus.setPadding(0, dp(28), 0, dp(12));
        root.addView(shizukuStatus, params());

        Button check = new Button(this);
        check.setText("检查 Shizuku");
        check.setOnClickListener(v -> refreshShizukuStatus());
        root.addView(check, params());

        Button authorize = new Button(this);
        authorize.setText("请求 Shizuku 授权");
        authorize.setOnClickListener(v -> requestShizukuPermission());
        root.addView(authorize, params());

        projectionStatus = new TextView(this);
        projectionStatus.setText("屏幕采集：尚未授权");
        projectionStatus.setTextSize(16);
        projectionStatus.setPadding(0, dp(24), 0, dp(12));
        root.addView(projectionStatus, params());

        Button projection = new Button(this);
        projection.setText("授权屏幕采集");
        projection.setOnClickListener(v -> requestProjection());
        root.addView(projection, params());

        TextView note = new TextView(this);
        note.setText("基础验证版本：检查 Shizuku 连接与授权、屏幕采集授权。局域网发现、视频传输和远程触控将在后续阶段接入。");
        note.setTextSize(13);
        note.setPadding(0, dp(24), 0, 0);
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
            startActivityForResult(manager.createScreenCaptureIntent(), 2001);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 2001 && projectionStatus != null) {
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
