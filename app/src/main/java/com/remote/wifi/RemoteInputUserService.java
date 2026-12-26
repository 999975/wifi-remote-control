package com.remote.wifi;

import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.IOException;

public final class RemoteInputUserService extends IRemoteInputService.Stub {
    private volatile int[] cachedScreenSize;
    private volatile long cachedScreenSizeAt;
    // Keep one Shizuku-authorized shell alive so every tap/swipe does not pay
    // the cost of starting a new /system/bin/input process.
    private Process inputShell;
    private BufferedWriter shellInput;
    private BufferedReader shellOutput;
    private int shellCommandId;

    public RemoteInputUserService() {
    }

    @Override
    public String ping() {
        return "Shizuku 输入服务已连接";
    }

    @Override
    public String tap(int x, int y) throws RemoteException {
        if (!validCoordinate(x) || !validCoordinate(y)) {
            return "触控坐标超出允许范围";
        }
        int[] size = screenSize();
        return execute("tap", Integer.toString(scale(x, size[0])), Integer.toString(scale(y, size[1])));
    }

    @Override
    public String swipe(int x1, int y1, int x2, int y2, int durationMs)
            throws RemoteException {
        if (!validCoordinate(x1) || !validCoordinate(y1)
                || !validCoordinate(x2) || !validCoordinate(y2)) {
            return "触控坐标超出允许范围";
        }
        if (durationMs < 50 || durationMs > 2000) {
            return "滑动时长必须在 50–2000 毫秒之间";
        }
        int[] size = screenSize();
        return execute("swipe", Integer.toString(scale(x1, size[0])),
                Integer.toString(scale(y1, size[1])), Integer.toString(scale(x2, size[0])),
                Integer.toString(scale(y2, size[1])), Integer.toString(durationMs));
    }

    @Override
    public String key(int keyCode) throws RemoteException {
        // Only allow common navigation and text-editing keys.
        switch (keyCode) {
            case 3:   // HOME
            case 4:   // BACK
            case 19:  // DPAD_UP
            case 20:  // DPAD_DOWN
            case 21:  // DPAD_LEFT
            case 22:  // DPAD_RIGHT
            case 23:  // DPAD_CENTER
            case 66:  // ENTER
            case 67:  // DEL
            case 82:  // MENU
            case 187: // APP_SWITCH
                return execute("keyevent", Integer.toString(keyCode));
            default:
                return "该按键不在允许范围内";
        }
    }

    private int scale(int normalized, int dimension) {
        return (int) (((long) normalized * Math.max(1, dimension - 1)) / 10000L);
    }

    private int[] screenSize() {
        long now = android.os.SystemClock.elapsedRealtime();
        int[] cached = cachedScreenSize;
        if (cached != null && now - cachedScreenSizeAt < 5000L) return cached;
        synchronized (this) {
            cached = cachedScreenSize;
            now = android.os.SystemClock.elapsedRealtime();
            if (cached != null && now - cachedScreenSizeAt < 5000L) return cached;
            int width = 1080;
            int height = 1920;
            try {
            Process process = new ProcessBuilder("/system/bin/wm", "size").redirectErrorStream(true).start();
            StringBuilder text = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) text.append(line).append("\n");
            }
            process.waitFor();
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("(?:Physical|Override) size: ([0-9]+)x([0-9]+)")
                    .matcher(text.toString());
            while (matcher.find()) {
                width = Integer.parseInt(matcher.group(1));
                height = Integer.parseInt(matcher.group(2));
            }
            } catch (Exception ignored) { }
            cachedScreenSize = new int[] { Math.max(1, width), Math.max(1, height) };
            cachedScreenSizeAt = android.os.SystemClock.elapsedRealtime();
            return cachedScreenSize;
        }
    }

    private boolean validCoordinate(int value) {
        return value >= 0 && value <= 10000;
    }

    private synchronized String execute(String... args) {
        try {
            ensureInputShell();
            int commandId = ++shellCommandId;
            String marker = "__WRC_DONE_" + commandId + "__:";
            StringBuilder command = new StringBuilder("/system/bin/input");
            for (String arg : args) {
                // All arguments are fixed operation names or validated integers.
                if (!arg.matches("[a-z]+|[0-9]+")) {
                    throw new IOException("无效的输入参数");
                }
                command.append(' ').append(arg);
            }
            shellInput.write(command.toString());
            shellInput.write("; echo " + marker + "$?");
            shellInput.newLine();
            shellInput.flush();

            StringBuilder output = new StringBuilder();
            String line;
            while ((line = shellOutput.readLine()) != null) {
                if (line.startsWith(marker)) {
                    return "0".equals(line.substring(marker.length()).trim())
                            ? "执行成功"
                            : "操作执行失败（UID " + android.os.Process.myUid()
                                    + "，退出码 " + line.substring(marker.length()).trim() + "）";
                }
                if (output.length() < 400) output.append(line);
            }
            throw new IOException("输入服务 Shell 已断开"
                    + (output.length() == 0 ? "" : "：" + output));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            closeInputShell();
            return "操作已中断";
        } catch (Exception error) {
            closeInputShell();
            return "操作执行失败（UID " + android.os.Process.myUid() + "）：" + error.getMessage();
        }
    }

    private void ensureInputShell() throws IOException {
        if (inputShell != null && inputShell.isAlive()
                && shellInput != null && shellOutput != null) return;
        closeInputShell();
        inputShell = new ProcessBuilder("/system/bin/sh").redirectErrorStream(true).start();
        shellInput = new BufferedWriter(new OutputStreamWriter(
                inputShell.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8));
        shellOutput = new BufferedReader(new InputStreamReader(
                inputShell.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
        shellCommandId = 0;
    }

    private void closeInputShell() {
        try { if (shellInput != null) shellInput.close(); } catch (Exception ignored) { }
        try { if (shellOutput != null) shellOutput.close(); } catch (Exception ignored) { }
        if (inputShell != null) inputShell.destroy();
        inputShell = null;
        shellInput = null;
        shellOutput = null;
    }
}