package com.remote.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LanDiscoveryService {
    public interface Listener {
        void onDevicesChanged(String summary);
        void onStatus(String status);
    }

    private static final int DISCOVERY_PORT = 38471;
    private static final int CONTROL_PORT = 38472;
    private static final long DEVICE_TIMEOUT_MS = 9000L;

    private final Context context;
    private volatile Listener listener;
    private final String deviceId = UUID.randomUUID().toString();
    private final String deviceName = (Build.MANUFACTURER + " " + Build.MODEL).trim()
            .replace("|", " ").replace("\n", " ");
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile boolean running;
    private volatile boolean allowUnpairedControl;
    private volatile IRemoteInputService remoteInputService;
    private volatile boolean shizukuTouchEnabled;
    private DatagramSocket discoverySocket;
    private ServerSocket serverSocket;

    public LanDiscoveryService(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void setAllowUnpairedControl(boolean allowed) { allowUnpairedControl = allowed; }

    public void setListener(Listener listener) { this.listener = listener; }

    private void notifyStatus(String status) {
        Listener current = listener;
        if (current != null) current.onStatus(status);
    }

    private void notifyDevicesChanged(String summary) {
        Listener current = listener;
        if (current != null) current.onDevicesChanged(summary);
    }

    public void setRemoteInputService(IRemoteInputService service) { remoteInputService = service; }
    public void setShizukuTouchEnabled(boolean enabled) { shizukuTouchEnabled = enabled; }

    public synchronized void start() {
        if (running) return;
        running = true;
        workers.execute(this::runDiscoveryReceiver);
        workers.execute(this::runDiscoverySender);
        workers.execute(this::runControlServer);
        notifyStatus("局域网：正在搜索同一无线网络中的设备…");
    }

    public synchronized void stop() {
        running = false;
        if (discoverySocket != null) discoverySocket.close();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) { }
        }
        peers.clear();
        notifyDevicesChanged("尚未发现其他设备");
        listener.onStatus("局域网：已停止");
    }

    public void close() {
        stop();
        workers.shutdownNow();
    }

    private void runDiscoveryReceiver() {
        try {
            DatagramSocket socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(DISCOVERY_PORT));
            discoverySocket = socket;
            byte[] buffer = new byte[1024];
            while (running) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                String message = new String(packet.getData(), packet.getOffset(),
                        packet.getLength(), StandardCharsets.UTF_8);
                String[] fields = message.split("\\|", -1);
                if ((fields.length != 4 && fields.length != 6) || !"WRC1".equals(fields[0])
                        || deviceId.equals(fields[1])) continue;
                String id = fields[1];
                String name = fields[2].replace("\\n", " ");
                int port;
                try { port = Integer.parseInt(fields[3]); }
                catch (NumberFormatException ignored) { continue; }
                boolean sharing = false;
                if (fields.length == 6) {
                    sharing = "1".equals(fields[4]);
                    try {
                        int streamPort = Integer.parseInt(fields[5]);
                        if (streamPort != ScreenCaptureService.STREAM_PORT) sharing = false;
                    } catch (NumberFormatException ignored) { sharing = false; }
                }
                peers.put(id, new Peer(id, name, packet.getAddress(), port,
                        System.currentTimeMillis(), sharing));
                publishPeers();
            }
        } catch (Exception error) {
            if (running) listener.onStatus("设备搜索接收异常，请检查无线网络和网络权限。");
        }
    }

    private void runDiscoverySender() {
        while (running) {
            try {
                int ip = wifiIpAddress();
                if (ip == 0) {
                    listener.onStatus("局域网：请先连接 Wi-Fi");
                } else {
                    InetAddress broadcast = broadcastAddress(ip);
                    String payload = "WRC1|" + deviceId + "|" + deviceName + "|" + CONTROL_PORT
                            + "|" + (ScreenCaptureService.isSharingScreen ? "1" : "0")
                            + "|" + ScreenCaptureService.STREAM_PORT;
                    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                    DatagramSocket socket = new DatagramSocket();
                    socket.setBroadcast(true);
                    DatagramPacket packet = new DatagramPacket(bytes, bytes.length,
                            broadcast, DISCOVERY_PORT);
                    socket.send(packet);
                    socket.close();
                    prunePeers();
                }
                Thread.sleep(2000L);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception error) {
                if (running) listener.onStatus("设备搜索广播异常，请检查无线网络和网络权限。");
                try { Thread.sleep(3000L); }
                catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void runControlServer() {
        try {
            ServerSocket server = new ServerSocket(CONTROL_PORT);
            serverSocket = server;
            while (running) {
                Socket client = server.accept();
                workers.execute(() -> {
                    // Keep accepted remote-input work responsive on older Android devices.
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
                    handleClient(client);
                });
            }
        } catch (Exception error) {
            if (running) listener.onStatus("远程控制服务启动失败，请检查网络权限或端口是否被占用。");
        }
    }

    private void handleClient(Socket socket) {
        try (Socket client = socket;
             BufferedReader input = new BufferedReader(
                     new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter output = new PrintWriter(
                     new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true)) {
            // Disable Nagle on the control socket so small input commands and
            // their acknowledgements are not delayed waiting for packet coalescing.
            client.setTcpNoDelay(true);
            client.setSoTimeout(5000);
            String line = input.readLine();
            if (line == null) return;
            if (line.startsWith("WRC1|PING|")) {
                output.println("WRC1|PONG|" + deviceId + "|" + deviceName);
                return;
            }
            if (!allowUnpairedControl) {
                output.println("WRC1|ERROR|CONTROL_DISABLED");
                return;
            }
            if (!isSameWifiSubnet(client.getInetAddress())) {
                output.println("WRC1|ERROR|NOT_SAME_WIFI");
                return;
            }
            boolean accessibilityDumpRequested = "WRC1|DUMP_NODES".equals(line);
            boolean initialShizukuTouch = Build.VERSION.SDK_INT < 26 && shizukuTouchEnabled
                    && remoteInputService != null && line.startsWith("WRC1|TOUCH|");
            if (!RemoteAccessibilityService.isConnected() && !initialShizukuTouch) {
                if (accessibilityDumpRequested) {
                    output.println("WRC1|NODES_ERROR|ACCESSIBILITY_OFFLINE");
                } else {
                    output.println("WRC1|ERROR|ACCESSIBILITY_OFFLINE");
                }
                return;
            }
            int touchStartX = -1, touchStartY = -1, touchLastX = -1, touchLastY = -1;
            long touchStartedAt = 0L;
            IRemoteInputService touchShizukuService = null;
            int commands = 0;
            do {
                String[] parts = line.split("\\|");
                String result;
                try {
                    if (parts.length == 2 && "WRC1".equals(parts[0]) && "DUMP_NODES".equals(parts[1])) {
                        if (!RemoteAccessibilityService.isConnected()) {
                            output.println("WRC1|NODES_ERROR|ACCESSIBILITY_OFFLINE");
                        } else {
                            String tree = RemoteAccessibilityService.dumpWindowTree();
                            String encodedTree = android.util.Base64.encodeToString(
                                    tree.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
                            output.println("WRC1|NODES|" + encodedTree);
                        }
                        commands++;
                        if (commands >= 1000) break;
                        line = input.readLine();
                        continue;
                    }
                    if (parts.length == 5 && "WRC1".equals(parts[0])
                            && "TOUCH".equals(parts[1])) {
                        int x = parseInt(parts[3]), y = parseInt(parts[4]);
                        String action = parts[2];
                        if ("DOWN".equals(action)) {
                            touchShizukuService = Build.VERSION.SDK_INT < 26 && shizukuTouchEnabled
                                    ? remoteInputService : null;
                        }
                        if (touchShizukuService != null) {
                            if ("DOWN".equals(action)) result = touchShizukuService.touchDown(x, y);
                            else if ("MOVE".equals(action)) result = touchShizukuService.touchMove(x, y);
                            else if ("UP".equals(action)) result = touchShizukuService.touchUp(x, y);
                            else if ("CANCEL".equals(action)) result = touchShizukuService.touchCancel(x, y);
                            else result = "实时触摸动作参数无效";
                            if ("UP".equals(action) || "CANCEL".equals(action)) {
                                touchShizukuService = null;
                            }
                        } else if (Build.VERSION.SDK_INT < 26) {
                            // Android 7.0 fallback: collect the pointer path and dispatch one
                            // complete AccessibilityService gesture on UP, preserving legacy behavior.
                            if ("DOWN".equals(action)) {
                                touchStartX = touchLastX = x;
                                touchStartY = touchLastY = y;
                                touchStartedAt = android.os.SystemClock.elapsedRealtime();
                                result = "执行成功";
                            } else if ("MOVE".equals(action) && touchStartX >= 0) {
                                touchLastX = x; touchLastY = y;
                                result = "执行成功";
                            } else if (("UP".equals(action) || "CANCEL".equals(action))
                                    && touchStartX >= 0) {
                                if ("CANCEL".equals(action)) {
                                    result = "执行成功";
                                } else {
                                    long duration = Math.max(50L, Math.min(2000L,
                                            android.os.SystemClock.elapsedRealtime() - touchStartedAt));
                                    if (Math.hypot(x - touchStartX, y - touchStartY) < 80.0) {
                                        result = RemoteAccessibilityService.tap(x, y);
                                    } else {
                                        result = RemoteAccessibilityService.swipe(touchStartX, touchStartY,
                                                x, y, (int) duration);
                                    }
                                    if (result == null) result = "无障碍服务已断开，请重新开启无障碍服务";
                                }
                                touchStartX = touchStartY = -1;
                            } else {
                                result = "当前没有开始的触摸";
                            }
                        } else if ("DOWN".equals(action)) {
                            result = RemoteAccessibilityService.touchDown(x, y);
                        } else if ("MOVE".equals(action)) {
                            result = RemoteAccessibilityService.touchMove(x, y);
                        } else if ("UP".equals(action)) {
                            result = RemoteAccessibilityService.touchUp(x, y);
                        } else if ("CANCEL".equals(action)) {
                            result = RemoteAccessibilityService.touchCancel(x, y);
                        } else {
                            result = "实时触摸动作参数无效";
                        }
                        if (result == null) result = "无障碍服务已断开，请重新开启无障碍服务";
                    } else if (parts.length == 4 && "WRC1".equals(parts[0]) && "TAP".equals(parts[1])) {
                        int x = parseInt(parts[2]), y = parseInt(parts[3]);
                        result = RemoteAccessibilityService.tap(x, y);
                        if (result == null) result = "无障碍服务已断开，请重新开启无障碍服务";
                    } else if (parts.length == 7 && "WRC1".equals(parts[0]) && "SWIPE".equals(parts[1])) {
                        int x1 = parseInt(parts[2]), y1 = parseInt(parts[3]);
                        int x2 = parseInt(parts[4]), y2 = parseInt(parts[5]);
                        int duration = parseInt(parts[6]);
                        result = RemoteAccessibilityService.swipe(x1, y1, x2, y2, duration);
                        if (result == null) result = "无障碍服务已断开，请重新开启无障碍服务";
                    } else if (parts.length == 3 && "WRC1".equals(parts[0]) && "KEY".equals(parts[1])) {
                        int keyCode = parseInt(parts[2]);
                        result = RemoteAccessibilityService.key(keyCode);
                        if (result == null) result = "该按键暂不支持无障碍操作";
                    } else if (parts.length == 3 && "WRC1".equals(parts[0])
                            && "VOLUME".equals(parts[1])) {
                        result = RemoteAccessibilityService.adjustMusicVolume(parts[2]);
                        if (result == null) result = "无障碍服务已断开，请重新开启无障碍服务";
                    } else {
                        output.println("WRC1|ERROR|BAD_COMMAND");
                        break;
                    }
                } catch (Exception commandError) {
                    result = "执行失败";
                }
                if ("执行成功".equals(result)) {
                    output.println("WRC1|RESULT|OK");
                } else {
                    String detail = android.util.Base64.encodeToString(
                            result.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
                    output.println("WRC1|RESULT|REJECTED|" + detail);
                }
                commands++;
                if (commands >= 1000) break;
                line = input.readLine();
            } while (line != null && running);
        } catch (Exception ignored) { }
    }

    public void sendRemoteCommand(String host, int port, String command,
                                  java.util.function.Consumer<String> callback) {
        workers.execute(() -> {
            String result;
            try (Socket socket = new Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), 3000);
                socket.setSoTimeout(5000);
                PrintWriter output = new PrintWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                BufferedReader input = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                output.println(command);
                String response = input.readLine();
                result = response != null && response.startsWith("WRC1|RESULT|OK")
                        ? "远程操作执行成功"
                        : response != null ? "对方设备拒绝了控制操作：" + response : "对方设备没有响应";
            } catch (Exception error) {
                result = "远程控制失败，请检查两台设备的网络连接。";
            }
            callback.accept(result);
        });
    }

    public void testConnection(String host, int port, java.util.function.Consumer<String> callback) {
        workers.execute(() -> {
            String result;
            try (Socket socket = new Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), 3000);
                socket.setSoTimeout(3000);
                PrintWriter output = new PrintWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                BufferedReader input = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                output.println("WRC1|PING|" + deviceId);
                String response = input.readLine();
                result = response != null && response.startsWith("WRC1|PONG|")
                        ? "连接成功：" + host : "连接失败，请检查网络：对方设备响应异常";
            } catch (Exception error) {
                result = "连接失败，请确认对方设备已开启服务，并检查无线网络。";
            }
            callback.accept(result);
        });
    }


    private int parseInt(String value) {
        if (value == null || value.length() > 6) throw new IllegalArgumentException("bad number");
        return Integer.parseInt(value);
    }

    private boolean isSameWifiSubnet(InetAddress remote) {
        if (!(remote instanceof java.net.Inet4Address)) return false;
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifi == null || !wifi.isWifiEnabled()) return false;
        android.net.DhcpInfo dhcp = wifi.getDhcpInfo();
        if (dhcp == null || dhcp.ipAddress == 0 || dhcp.netmask == 0) return false;
        byte[] bytes = remote.getAddress();
        int remoteIp = (bytes[0] & 0xff) | ((bytes[1] & 0xff) << 8)
                | ((bytes[2] & 0xff) << 16) | ((bytes[3] & 0xff) << 24);
        return (remoteIp & dhcp.netmask) == (dhcp.ipAddress & dhcp.netmask);
    }

    private int wifiIpAddress() {
        WifiManager wifi = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wifi == null || !wifi.isWifiEnabled()) return 0;
        return wifi.getConnectionInfo().getIpAddress();
    }

    private InetAddress broadcastAddress(int ip) throws Exception {
        WifiManager wifi = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            android.net.DhcpInfo dhcp = wifi.getDhcpInfo();
            if (dhcp != null && dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                int broadcast = (dhcp.ipAddress & dhcp.netmask) | ~dhcp.netmask;
                byte[] bytes = new byte[] {
                        (byte) (broadcast & 0xff), (byte) ((broadcast >> 8) & 0xff),
                        (byte) ((broadcast >> 16) & 0xff), (byte) ((broadcast >> 24) & 0xff)
                };
                return InetAddress.getByAddress(bytes);
            }
        }
        return InetAddress.getByName("255.255.255.255");
    }

    private void prunePeers() {
        long now = System.currentTimeMillis();
        boolean changed = peers.values().removeIf(peer -> now - peer.lastSeen > DEVICE_TIMEOUT_MS);
        if (changed) publishPeers();
    }

    private void publishPeers() {
        StringBuilder text = new StringBuilder();
        for (Peer peer : peers.values()) {
            if (!peer.sharing) continue;
            if (text.length() > 0) text.append("\n");
            text.append(peer.name).append("  ").append(peer.address.getHostAddress())
                    .append(":").append(peer.port);
        }
        listener.onDevicesChanged(text.length() == 0
                ? "尚未发现正在共享屏幕的设备" : text.toString());
    }

    private static final class Peer {
        final String id;
        final String name;
        final InetAddress address;
        final int port;
        final long lastSeen;
        final boolean sharing;

        Peer(String id, String name, InetAddress address, int port, long lastSeen,
             boolean sharing) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.port = port;
            this.lastSeen = lastSeen;
            this.sharing = sharing;
        }
    }
}
