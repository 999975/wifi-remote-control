package com.remote.wifi;

import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public final class RemoteInputUserService extends IRemoteInputService.Stub {

    public RemoteInputUserService() {
    }

    @Override
    public String ping() {
        return "Shizuku 输入服务已连接";
    }

    @Override
    public String tap(int x, int y) throws RemoteException {
        if (!validCoordinate(x) || !validCoordinate(y)) {
            return "坐标超出允许范围";
        }
        return execute("tap", Integer.toString(x), Integer.toString(y));
    }

    @Override
    public String swipe(int x1, int y1, int x2, int y2, int durationMs)
            throws RemoteException {
        if (!validCoordinate(x1) || !validCoordinate(y1)
                || !validCoordinate(x2) || !validCoordinate(y2)) {
            return "坐标超出允许范围";
        }
        if (durationMs < 50 || durationMs > 2000) {
            return "滑动时长必须在 50–2000 毫秒之间";
        }
        return execute("swipe", Integer.toString(x1), Integer.toString(y1),
                Integer.toString(x2), Integer.toString(y2),
                Integer.toString(durationMs));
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
                return "不允许的按键";
        }
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    private boolean validCoordinate(int value) {
        return value >= 0 && value <= 10000;
    }

    private String execute(String... args) {
        try {
            String[] command = new String[args.length + 1];
            command[0] = "input";
            System.arraycopy(args, 0, command, 1, args.length);
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader =
                         new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (output.length() < 400) output.append(line);
                }
            }
            int exit = process.waitFor();
            return exit == 0 ? "执行成功" :
                    "执行失败：" + (output.length() == 0 ? "exit " + exit : output.toString());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "执行被中断";
        } catch (Exception error) {
            return "执行失败：" + error.getMessage();
        }
    }
}