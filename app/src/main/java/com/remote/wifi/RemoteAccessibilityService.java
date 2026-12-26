package com.remote.wifi;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.graphics.Rect;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Executes remote gestures and exposes a bounded snapshot of the active accessibility tree. */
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
        if (instance == this) {
            instance = null;
            activeTouchStroke = null;
        }
        super.onDestroy();
    }
    public static boolean isConnected() { return instance != null; }
    /** Reads the active window tree on the main thread and returns a bounded plain-text snapshot. */
    public static String dumpWindowTree() {
        RemoteAccessibilityService service = instance;
        if (service == null) return "无障碍服务尚未连接";
        final StringBuilder result = new StringBuilder();
        CountDownLatch done = new CountDownLatch(1);
        service.mainHandler.post(() -> {
            AccessibilityNodeInfo root = null;
            try {
                root = service.getRootInActiveWindow();
                if (root == null) {
                    result.append("当前没有可读取的活动窗口。请确认屏幕已解锁并且目标应用处于前台。");
                } else {
                    result.append("窗口控件树（最多 250 个节点）\n");
                    int[] count = {0};
                    appendNode(root, result, 0, count);
                }
            } catch (Throwable error) {
                result.append("读取控件树失败：").append(error.getClass().getSimpleName());
            } finally {
                if (root != null) {
                    try { root.recycle(); } catch (Throwable ignored) { }
                }
                done.countDown();
            }
        });
        try {
            if (!done.await(2500L, TimeUnit.MILLISECONDS)) return "读取屏幕控件超时";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "读取屏幕控件被中断";
        }
        return result.toString();
    }

    private static void appendNode(AccessibilityNodeInfo node, StringBuilder out,
                                   int depth, int[] count) {
        if (node == null || count[0] >= 250 || depth > 24) return;
        count[0]++;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        for (int i = 0; i < depth; i++) out.append("  ");
        out.append('#').append(count[0]).append(' ')
                .append(clean(node.getClassName())).append("  ")
                .append("text=").append(clean(node.getText())).append("  ")
                .append("desc=").append(clean(node.getContentDescription())).append("  ")
                .append("id=").append(clean(node.getViewIdResourceName())).append("  ")
                .append("bounds=[").append(bounds.left).append(',').append(bounds.top)
                .append(" - ").append(bounds.right).append(',').append(bounds.bottom).append("]")
                .append(" clickable=").append(node.isClickable())
                .append(" scrollable=").append(node.isScrollable())
                .append(" enabled=").append(node.isEnabled()).append('\n');
        int children = Math.min(node.getChildCount(), 80);
        for (int i = 0; i < children && count[0] < 250; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) appendNode(child, out, depth + 1, count);
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try { child.recycle(); } catch (Throwable ignored) { }
                }
            }
        }
    }

    private static String clean(CharSequence value) {
        if (value == null) return "";
        String text = value.toString().replace('\n', ' ').replace('\r', ' ')
                .replace('|', ' ');
        return text.length() > 180 ? text.substring(0, 180) : text;
    }


    private static GestureDescription.StrokeDescription activeTouchStroke;
    private static float activeTouchX;
    private static float activeTouchY;

    public static synchronized String touchDown(int x, int y) {
        if (android.os.Build.VERSION.SDK_INT < 26) return "实时触摸需要 Android 8.0 或更高版本";
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        if (!validTouchPoint(x, y)) return "触控坐标超出允许范围";
        float[] point = toDisplayPoint(service, x, y);
        if (point == null) return "无法读取屏幕尺寸";
        Path path = new Path();
        path.moveTo(point[0], point[1]);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0L, 8L, true);
        String result = dispatchTouchStroke(service, stroke);
        if ("执行成功".equals(result)) {
            activeTouchStroke = stroke;
            activeTouchX = point[0];
            activeTouchY = point[1];
        } else {
            activeTouchStroke = null;
        }
        return result;
    }

    public static synchronized String touchMove(int x, int y) {
        if (android.os.Build.VERSION.SDK_INT < 26) return "实时触摸需要 Android 8.0 或更高版本";
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        if (activeTouchStroke == null) return "当前没有开始的远程触摸";
        if (!validTouchPoint(x, y)) return "触控坐标超出允许范围";
        float[] point = toDisplayPoint(service, x, y);
        if (point == null) return "无法读取屏幕尺寸";
        Path path = new Path();
        path.moveTo(activeTouchX, activeTouchY);
        path.lineTo(point[0], point[1]);
        GestureDescription.StrokeDescription next;
        try {
            next = activeTouchStroke.continueStroke(path, 0L, 32L, true);
        } catch (IllegalStateException error) {
            activeTouchStroke = null;
            return "连续触摸状态已失效，请重新按下";
        }
        String result = dispatchTouchStroke(service, next);
        if ("执行成功".equals(result)) {
            activeTouchStroke = next;
            activeTouchX = point[0];
            activeTouchY = point[1];
        }
        return result;
    }

    public static synchronized String touchUp(int x, int y) {
        return finishTouch(x, y);
    }

    public static synchronized String touchCancel(int x, int y) {
        return finishTouch(x, y);
    }

    private static String finishTouch(int x, int y) {
        RemoteAccessibilityService service = instance;
        if (service == null) {
            activeTouchStroke = null;
            return null;
        }
        if (activeTouchStroke == null) return "当前没有开始的远程触摸";
        float[] point = validTouchPoint(x, y) ? toDisplayPoint(service, x, y) : null;
        if (point == null) {
            point = new float[] { activeTouchX, activeTouchY };
        }
        Path path = new Path();
        path.moveTo(activeTouchX, activeTouchY);
        path.lineTo(point[0], point[1]);
        GestureDescription.StrokeDescription finalStroke;
        try {
            finalStroke = activeTouchStroke.continueStroke(path, 0L, 16L, false);
        } catch (IllegalStateException error) {
            activeTouchStroke = null;
            return "连续触摸状态已失效";
        }
        String result = dispatchTouchStroke(service, finalStroke);
        activeTouchStroke = null;
        return result;
    }

    private static boolean validTouchPoint(int x, int y) {
        return x >= 0 && x <= 10000 && y >= 0 && y <= 10000;
    }

    private static float[] toDisplayPoint(RemoteAccessibilityService service, int x, int y) {
        try {
            WindowManager wm = (WindowManager) service.getSystemService(WINDOW_SERVICE);
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(metrics);
            return new float[] {
                    x * Math.max(1, metrics.widthPixels - 1) / 10000.0f,
                    y * Math.max(1, metrics.heightPixels - 1) / 10000.0f
            };
        } catch (Throwable error) {
            return null;
        }
    }

    private static String dispatchTouchStroke(RemoteAccessibilityService service,
            GestureDescription.StrokeDescription stroke) {
        // Do not wait for the gesture to finish before acknowledging a streamed
        // touch event. Waiting for onCompleted() serializes every MOVE behind the
        // physical gesture duration and can make the remote pointer seconds late.
        // The next continued stroke is submitted as soon as Android accepts this one.
        CountDownLatch dispatched = new CountDownLatch(1);
        AtomicBoolean accepted = new AtomicBoolean(false);
        service.mainHandler.post(() -> {
            try {
                GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(stroke)
                        .build();
                accepted.set(service.dispatchGesture(gesture, new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription completedGesture) { }
                    @Override public void onCancelled(GestureDescription cancelledGesture) { }
                }, service.mainHandler));
            } catch (Throwable error) {
                accepted.set(false);
            } finally {
                dispatched.countDown();
            }
        });
        try {
            if (!dispatched.await(300L, TimeUnit.MILLISECONDS)) return "无障碍触摸派发超时";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "无障碍触摸派发被中断";
        }
        return accepted.get() ? "执行成功" : "无障碍连续触摸执行失败";
    }

    public static String tap(int x, int y) {
        return dispatch(x, y, x, y, 60L);
    }
    public static String swipe(int x1, int y1, int x2, int y2, int duration) {
        if (duration < 50 || duration > 2000) return "滑动时长必须在 50–2000 毫秒之间";
        return dispatch(x1, y1, x2, y2, duration);
    }
    /** Adjusts the remote device's media volume using its system audio service. */
    public static String adjustMusicVolume(String direction) {
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        if (!"UP".equals(direction) && !"DOWN".equals(direction)) {
            return "音量命令参数无效";
        }
        try {
            android.media.AudioManager audio = (android.media.AudioManager)
                    service.getSystemService(AUDIO_SERVICE);
            if (audio == null) return "无法访问设备音量服务";
            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    "UP".equals(direction)
                            ? android.media.AudioManager.ADJUST_RAISE
                            : android.media.AudioManager.ADJUST_LOWER,
                    android.media.AudioManager.FLAG_SHOW_UI);
            return "执行成功";
        } catch (Exception error) {
            return "调整设备媒体音量失败";
        }
    }

    public static String key(int keyCode) {
        RemoteAccessibilityService service = instance;
        if (service == null) return null;
        final int action;
        if (keyCode == KeyEvent.KEYCODE_BACK) action = GLOBAL_ACTION_BACK;
        else if (keyCode == KeyEvent.KEYCODE_HOME) action = GLOBAL_ACTION_HOME;
        else if (keyCode == KeyEvent.KEYCODE_APP_SWITCH) action = GLOBAL_ACTION_RECENTS;
        else if (keyCode == -100) action = GLOBAL_ACTION_NOTIFICATIONS;
        else if (keyCode == -101) action = GLOBAL_ACTION_QUICK_SETTINGS;
        else if (keyCode == -102) {
            if (android.os.Build.VERSION.SDK_INT < 28) {
                return "当前 Android 版本不支持无障碍锁屏操作";
            }
            action = GLOBAL_ACTION_LOCK_SCREEN;
        }
        else if (keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            AtomicBoolean clicked = new AtomicBoolean(false);
            CountDownLatch clickDone = new CountDownLatch(1);
            service.mainHandler.post(() -> {
                AccessibilityNodeInfo root = null;
                AccessibilityNodeInfo focused = null;
                try {
                    root = service.getRootInActiveWindow();
                    if (root != null) {
                        focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                        if (focused == null) {
                            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
                        }
                        if (focused != null && focused.isEnabled() && focused.isClickable()) {
                            clicked.set(focused.performAction(AccessibilityNodeInfo.ACTION_CLICK));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (focused != null) try { focused.recycle(); } catch (Throwable ignored) { }
                    if (root != null) try { root.recycle(); } catch (Throwable ignored) { }
                    clickDone.countDown();
                }
            });
            try {
                if (!clickDone.await(1500L, TimeUnit.MILLISECONDS)) return "无障碍确认操作超时";
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return "无障碍确认操作被中断";
            }
            return clicked.get() ? "执行成功" : "当前没有可点击的焦点控件";
        } else {
            return "该按键暂不支持无障碍操作";
        }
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
