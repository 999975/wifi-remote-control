package com.remote.wifi;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Executes explicit remote gestures only; this service does not inspect window content. */
public final class RemoteAccessibilityService extends AccessibilityService {
    private static volatile RemoteAccessibilityService instance;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }
    public static boolean isConnected() { return instance != null; }

    public static String tap(int x, int y) {
        return dispatch(x, y, x, y, 60L);
    }
    public static String swipe(int x1, int y1, int x2, int y2, int duration) {
        if (duration < 50 || duration > 2000) return "滑动时长必须在 50–2000 毫秒之间";
        return dispatch(x1, y1, x2, y2, duration);
    }
    public static String key(int keyCode) {
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        final int action;
        if (keyCode == KeyEvent.KEYCODE_BACK) action = GLOBAL_ACTION_BACK;
        else if (keyCode == KeyEvent.KEYCODE_HOME) action = GLOBAL_ACTION_HOME;
        else if (keyCode == KeyEvent.KEYCODE_APP_SWITCH) action = GLOBAL_ACTION_RECENTS;
        else return null;
        AtomicBoolean accepted = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(1);
        service.mainHandler.post(() -> {
            try { accepted.set(service.performGlobalAction(action)); }
            finally { done.countDown(); }
        });
        try {
            if (!done.await(1500L, TimeUnit.MILLISECONDS)) return "无障碍按键执行超时";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "无障碍按键被中断";
        }
        return accepted.get() ? "执行成功" : "无障碍按键执行失败";
    }
    private static String dispatch(int x1, int y1, int x2, int y2, long duration) {
        if (x1 < 0 || x1 > 10000 || y1 < 0 || y1 > 10000
                || x2 < 0 || x2 > 10000 || y2 < 0 || y2 > 10000) {
            return "触控坐标超出允许范围";
        }
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean accepted = new AtomicBoolean(false);
        AtomicBoolean completed = new AtomicBoolean(false);
        service.mainHandler.post(() -> {
            try {
                WindowManager wm = (WindowManager) service.getSystemService(WINDOW_SERVICE);
                android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(metrics);
                float sx = Math.max(1, metrics.widthPixels - 1) / 10000.0f;
                float sy = Math.max(1, metrics.heightPixels - 1) / 10000.0f;
                Path path = new Path();
                path.moveTo(x1 * sx, y1 * sy);
                path.lineTo(x2 * sx, y2 * sy);
                GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0L, duration))
                        .build();
                accepted.set(service.dispatchGesture(gesture, new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription g) {
                        completed.set(true);
                        done.countDown();
                    }
                    @Override public void onCancelled(GestureDescription g) {
                        done.countDown();
                    }
                }, service.mainHandler));
                if (!accepted.get()) done.countDown();
            } catch (Exception error) { done.countDown(); }
        });
        try {
            if (!done.await(Math.max(1800L, duration + 1200L), TimeUnit.MILLISECONDS)) {
                return "无障碍手势执行超时";
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "无障碍手势被中断";
        }
        return accepted.get() && completed.get() ? "执行成功" : "无障碍手势执行失败";
    }
}
