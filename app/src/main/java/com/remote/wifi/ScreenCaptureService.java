package com.remote.wifi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;
import android.net.wifi.WifiManager;
import android.net.DhcpInfo;
import java.net.InetAddress;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

public class ScreenCaptureService extends Service {
    // Shared with LAN discovery in the app's default process.
    public static volatile boolean isSharingScreen = false;
    public static final String ACTION_START = "com.remote.wifi.action.START_CAPTURE";
    public static final String ACTION_STOP = "com.remote.wifi.action.STOP_CAPTURE";
    public static final String EXTRA_RESULT_CODE = "projection_result_code";
    public static final String EXTRA_RESULT_DATA = "projection_result_data";
    public static final String EXTRA_BIT_RATE_BPS = "screen_bit_rate_bps";
    public static final String EXTRA_FRAME_RATE = "screen_frame_rate";
    public static final String EXTRA_MAX_LONG_EDGE = "screen_max_long_edge";

    public static final int STREAM_PORT = 38473;
    public static final int VIDEO_UDP_PORT = 38474;
    private static final String TAG = "WRC.ScreenCapture";
    private static final String CHANNEL_ID = "screen_capture";
    private static final int NOTIFICATION_ID = 38473;
    private static final int STREAM_MAGIC = 0x57524331; // WRC1
    private static final int UDP_MAGIC = 0x57525531; // WRU1
    private static final int UDP_HELLO = 1;
    private static final int UDP_ACK = 2;
    private static final int UDP_NEED_KEY_FRAME = 3;
    private static final int UDP_HEADER_BYTES = 24;
    private static final int UDP_DATAGRAM_BYTES = 1200;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private ServerSocket serverSocket;
    private DatagramSocket videoUdpSocket;
    private volatile InetSocketAddress udpClientAddress;
    private volatile long lastUdpKeyFrameRequestMs;
    private int nextUdpFrameId;
    private volatile Socket clientSocket;
    private volatile DataOutputStream clientOutput;
    private final Object clientLock = new Object();
    private volatile byte[] csd0;
    private volatile byte[] csd1;
    private volatile boolean running;
    private volatile boolean stopping;
    private int videoWidth;
    private int videoHeight;
    private long encodedFrames;
    private int bitRateBps = 2_000_000;
    private int frameRate = 30;
    private int maxLongEdge = 1280;
    // Keep encoder draining independent from network writes. A slow peer is disconnected
    // instead of allowing an unbounded backlog of stale screen frames to accumulate.
    // Keep the legacy Android sender queue shorter so slow hardware/network
    // cannot build up several stale frames before the existing IDR recovery path.
    // Keep at most one encoded frame waiting for the network sender. A deeper
    // queue increases apparent latency when Wi-Fi throughput briefly falls behind.
    private final ArrayBlockingQueue<EncodedPacket> sendQueue = new ArrayBlockingQueue<>(1);
    private volatile boolean awaitingKeyFrame;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback;
    private volatile boolean networkPaused;
    private final Object networkLock = new Object();
    private final Handler networkHandler = new Handler(Looper.getMainLooper());
    private final Runnable networkResumeRunnable = this::resumeNetworkTransport;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopCapture();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;

        // A repeated START must not create a second encoder or bind the same TCP port again.
        if (running || projection != null) {
            Log.i(TAG, "Screen sharing is already active; keeping the existing session");
            return START_REDELIVER_INTENT;
        }

        bitRateBps = intent.getIntExtra(EXTRA_BIT_RATE_BPS, 2_000_000);
        // Keep the encoder setting within a practical range even if an unexpected intent is sent.
        bitRateBps = Math.max(500_000, Math.min(12_000_000, bitRateBps));
        frameRate = intent.getIntExtra(EXTRA_FRAME_RATE, 30);
        if (frameRate != 15 && frameRate != 24 && frameRate != 30 && frameRate != 60) {
            frameRate = 30;
        }
        maxLongEdge = intent.getIntExtra(EXTRA_MAX_LONG_EDGE, 1280);
        if (maxLongEdge != 1280 && maxLongEdge != 1920) maxLongEdge = 1280;
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = getResultData(intent);
        if (resultData == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification());
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            final MediaProjection startedProjection =
                    manager.getMediaProjection(resultCode, resultData);
            if (startedProjection == null) {
                throw new IllegalStateException("系统未返回屏幕共享授权");
            }
            projection = startedProjection;
            startedProjection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    // Ignore a delayed callback from an older capture session.
                    if (projection != startedProjection) return;
                    projection = null;
                    stopCapture();
                    stopSelf();
                }
            }, null);
            startCapture();
            registerWifiNetworkCallback();
            Log.i(TAG, "H.264 capture started at " + videoWidth + "x" + videoHeight
                    + ", bitrate=" + (bitRateBps / 1_000_000.0) + " Mbps, fps=" + frameRate
                    + ", TCP port " + STREAM_PORT);
        } catch (Exception error) {
            Log.e(TAG, "Unable to start screen capture", error);
            stopCapture();
            stopForeground(true);
            stopSelf(startId);
        }
        // Ask Android to redeliver the original user-approved start request if
        // this foreground service is reclaimed. The MediaProjection token remains
        // subject to Android's own lifetime and authorization rules.
        return START_REDELIVER_INTENT;
    }

    @SuppressWarnings("deprecation")
    private Intent getResultData(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        }
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    private Notification buildNotification() {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("持续保持屏幕共享；应用切到后台后仍继续运行");
            manager.createNotificationChannel(channel);
            return new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("局域网远程控制")
                    .setContentText("屏幕共享持续运行中，等待设备连接，端口：" + STREAM_PORT)
                    .setOngoing(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("局域网远程控制")
                .setContentText("正在处理屏幕画面，等待控制设备连接，端口：" + STREAM_PORT)
                .setOngoing(true)
                .build();
    }

    private void startCapture() throws Exception {
        stopping = false;
        csd0 = null;
        csd1 = null;
        encodedFrames = 0;
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        int sourceWidth = Math.max(2, metrics.widthPixels);
        int sourceHeight = Math.max(2, metrics.heightPixels);
        float scale = Math.min(1.0f, (float) maxLongEdge / Math.max(sourceWidth, sourceHeight));
        videoWidth = even((int) (sourceWidth * scale));
        videoHeight = even((int) (sourceHeight * scale));
        int density = Math.max(1, metrics.densityDpi);

        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfoCompat.COLOR_FORMAT_SURFACE);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRateBps);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        // Ask the encoder to prioritize real-time interaction over power saving.
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        createEncoderWithFallback(format);

        virtualDisplay = projection.createVirtualDisplay(
                "WRC-H264-Capture", videoWidth, videoHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                encoderSurface, null, null);
        if (virtualDisplay == null) throw new IllegalStateException("创建虚拟屏幕失败");

        running = true;
        sendQueue.clear();
        startServer();
        isSharingScreen = true;
        startUdpReceiver();
        Thread senderThread = new Thread(() -> {
            // Prioritize real-time screen packets over ordinary background tasks.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            sendQueuedPackets();
        }, "wrc-video-sender");
        senderThread.start();
        Thread drainThread = new Thread(() -> {
            // Drain MediaCodec promptly to avoid holding encoded frames upstream.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            drainEncoder();
        }, "wrc-h264-drain");
        drainThread.start();
    }

    /**
     * Prefer a vendor hardware AVC encoder, then fall back to a software AVC encoder.
     * This uses APIs available on Android 7.0; newer hardware-acceleration flags are
     * intentionally avoided so the Android 7 target follows the same selection path.
     */
    private void createEncoderWithFallback(MediaFormat format) throws Exception {
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        Exception lastError = null;
        for (int pass = 0; pass < 2; pass++) {
            for (MediaCodecInfo codecInfo : codecs) {
                if (!codecInfo.isEncoder() || !supportsAvc(codecInfo)) continue;
                boolean software = isKnownSoftwareEncoder(codecInfo.getName());
                if ((pass == 0 && software) || (pass == 1 && !software)) continue;

                MediaCodec candidate = null;
                Surface candidateSurface = null;
                try {
                    candidate = MediaCodec.createByCodecName(codecInfo.getName());
                    candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    candidateSurface = candidate.createInputSurface();
                    candidate.start();
                    encoder = candidate;
                    encoderSurface = candidateSurface;
                    Log.i(TAG, "Selected H.264 " + (software ? "software" : "hardware-priority")
                            + " encoder: " + codecInfo.getName()
                            + "; requested format=" + format);
                    return;
                } catch (Exception error) {
                    lastError = error;
                    Log.w(TAG, "H.264 " + (software ? "software" : "hardware-priority")
                            + " encoder unavailable: " + codecInfo.getName(), error);
                    if (candidateSurface != null) {
                        try { candidateSurface.release(); } catch (Exception ignored) { }
                    }
                    if (candidate != null) {
                        try { candidate.stop(); } catch (Exception ignored) { }
                        try { candidate.release(); } catch (Exception ignored) { }
                    }
                }
            }
        }
        if (lastError != null) {
            throw new IllegalStateException("没有可用的 H.264 硬件或软件编码器", lastError);
        }
        throw new IllegalStateException("设备没有提供 H.264 编码器");
    }

    private boolean supportsAvc(MediaCodecInfo codecInfo) {
        try {
            for (String type : codecInfo.getSupportedTypes()) {
                if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) return true;
            }
        } catch (Exception error) {
            Log.w(TAG, "Unable to inspect codec capabilities: " + codecInfo.getName(), error);
        }
        return false;
    }

    private boolean isKnownSoftwareEncoder(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        return lower.startsWith("omx.google.")
                || lower.startsWith("c2.android.")
                || lower.startsWith("omx.ffmpeg.")
                || lower.contains("avcodec")
                || lower.contains("software");
    }

    private int even(int value) {
        return Math.max(2, value & ~1);
    }

    private void startServer() throws IOException {
        final ServerSocket listeningSocket = new ServerSocket();
        listeningSocket.setReuseAddress(true);
        listeningSocket.bind(new InetSocketAddress(STREAM_PORT));
        serverSocket = listeningSocket;
        Thread serverThread = new Thread(() -> {
            while (running && serverSocket == listeningSocket && !listeningSocket.isClosed()) {
                try {
                    Socket accepted = listeningSocket.accept();
                    if (!isUnpairedAccessEnabled() || !isSameWifiSubnet(accepted.getInetAddress())) {
                        accepted.close();
                        continue;
                    }
                    accepted.setTcpNoDelay(true);
                    accepted.setSendBufferSize(32 * 1024);
                    Socket previous;
                    synchronized (clientLock) {
                        udpClientAddress = null;
                        previous = clientSocket;
                        clientOutput = null;
                        clientSocket = accepted;
                    }
                    if (previous != null) {
                        try { previous.close(); } catch (IOException ignored) { }
                    }
                    DataOutputStream stream = new DataOutputStream(
                            accepted.getOutputStream());
                    long configDeadline = System.currentTimeMillis() + 10000L;
                    while (running && (csd0 == null || csd1 == null)
                            && System.currentTimeMillis() < configDeadline) {
                        try { Thread.sleep(50L); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    byte[] config0 = csd0;
                    byte[] config1 = csd1;
                    if (!running || config0 == null || config1 == null) {
                        accepted.close();
                        if (running) Log.w(TAG, "H.264 codec config not ready");
                        continue;
                    }
                    stream.writeInt(STREAM_MAGIC);
                    stream.writeInt(videoWidth);
                    stream.writeInt(videoHeight);
                    stream.writeInt(config0.length);
                    stream.write(config0);
                    stream.writeInt(config1.length);
                    stream.write(config1);
                    stream.flush();
                    // Publish the socket/output pair atomically only if this client is still current.
                    synchronized (clientLock) {
                        if (clientSocket != accepted || accepted.isClosed()) {
                            accepted.close();
                            continue;
                        }
                        sendQueue.clear();
                        awaitingKeyFrame = true;
                        clientOutput = stream;
                        requestSyncFrame();
                    }
                    Log.i(TAG, "Video client connected: " + accepted.getInetAddress()
                            + "; TCP signaling " + STREAM_PORT + ", UDP video " + VIDEO_UDP_PORT);
                } catch (IOException error) {
                    if (running && serverSocket == listeningSocket) {
                        Log.w(TAG, "Video accept failed", error);
                    }
                    break;
                }
            }
        }, "wrc-video-server");
        serverThread.start();
    }


    // TCP remains the session/signaling channel. Video access units travel over UDP.
    private void startUdpReceiver() throws IOException {
        final DatagramSocket listeningSocket = new DatagramSocket(VIDEO_UDP_PORT);
        listeningSocket.setReceiveBufferSize(512 * 1024);
        listeningSocket.setSendBufferSize(512 * 1024);
        videoUdpSocket = listeningSocket;
        Thread receiver = new Thread(() -> {
            byte[] data = new byte[64];
            while (running && videoUdpSocket == listeningSocket && !listeningSocket.isClosed()) {
                try {
                    DatagramPacket packet = new DatagramPacket(data, data.length);
                    listeningSocket.receive(packet);
                    if (packet.getLength() < 8) continue;
                    ByteBuffer message = ByteBuffer.wrap(
                            packet.getData(), packet.getOffset(), packet.getLength());
                    int magic = message.getInt();
                    int type = message.getInt();
                    if (magic != UDP_MAGIC) continue;
                    Socket current = clientSocket;
                    if (current == null || current.isClosed()
                            || !current.getInetAddress().equals(packet.getAddress())
                            || !isSameWifiSubnet(packet.getAddress())
                            || !isUnpairedAccessEnabled()) continue;
                    InetSocketAddress endpoint = new InetSocketAddress(
                            packet.getAddress(), packet.getPort());
                    if (type == UDP_HELLO) {
                        udpClientAddress = endpoint;
                        ByteBuffer ack = ByteBuffer.allocate(8);
                        ack.putInt(UDP_MAGIC);
                        ack.putInt(UDP_ACK);
                        listeningSocket.send(new DatagramPacket(
                                ack.array(), ack.array().length, endpoint));
                        // A viewer may have returned from the background while its
                        // TCP/UDP session stayed alive. Start a fresh GOP immediately.
                        long now = System.currentTimeMillis();
                        if (now - lastUdpKeyFrameRequestMs >= 500L) {
                            lastUdpKeyFrameRequestMs = now;
                            sendQueue.clear();
                            awaitingKeyFrame = true;
                            requestSyncFrame();
                        }
                        Log.i(TAG, "UDP video endpoint registered; fresh key frame requested: " + endpoint);
                    } else if (type == UDP_NEED_KEY_FRAME
                            && endpoint.equals(udpClientAddress)) {
                        long now = System.currentTimeMillis();
                        if (now - lastUdpKeyFrameRequestMs >= 500L) {
                            lastUdpKeyFrameRequestMs = now;
                            sendQueue.clear();
                            awaitingKeyFrame = true;
                            requestSyncFrame();
                            Log.i(TAG, "Viewer requested H.264 key frame after UDP loss");
                        }
                    }
                } catch (IOException error) {
                    if (running && videoUdpSocket == listeningSocket) {
                        Log.w(TAG, "UDP registration receive failed", error);
                    }
                    break;
                } catch (Exception error) {
                    if (running && videoUdpSocket == listeningSocket) {
                        Log.w(TAG, "UDP registration rejected", error);
                    }
                }
            }
        }, "wrc-video-udp-handshake");
        receiver.start();
    }

    private void drainEncoder() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running && encoder != null) {
            try {
                int index = encoder.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outputFormat = encoder.getOutputFormat();
                    csd0 = copyBuffer(outputFormat, "csd-0");
                    csd1 = copyBuffer(outputFormat, "csd-1");
                    Log.i(TAG, "Encoder output format ready: " + videoWidth + "x" + videoHeight
                            + ", csd0=" + (csd0 == null ? 0 : csd0.length)
                            + ", csd1=" + (csd1 == null ? 0 : csd1.length));
                    continue;
                }
                if (index < 0) continue;

                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer != null && info.size > 0) {
                    byte[] packet = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    buffer.get(packet);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        sendPacket(packet, info.presentationTimeUs, info.flags);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                        encodedFrames++;
                        if (encodedFrames == 1 || encodedFrames % 300 == 0) {
                            Log.i(TAG, "Encoded key frames: " + encodedFrames);
                        }
                    }
                }
                encoder.releaseOutputBuffer(index, false);
            } catch (Exception error) {
                if (running) Log.w(TAG, "Encoder drain failed", error);
            }
        }
    }

    private byte[] copyBuffer(MediaFormat format, String key) {
        try {
            ByteBuffer source = format.getByteBuffer(key);
            if (source == null) return null;
            ByteBuffer copy = source.duplicate();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            return bytes;
        } catch (Exception ignored) {
            return null;
        }
    }

    // Called by the MediaCodec drain thread: never performs socket I/O here.
    private void sendPacket(byte[] packet, long ptsUs, int flags) {
        Socket socket;
        DataOutputStream output;
        synchronized (clientLock) {
            socket = clientSocket;
            output = clientOutput;
        }
        if (socket == null || socket.isClosed() || output == null) return;
        if (!isUnpairedAccessEnabled()) {
            disconnectVideoClient(socket, "unpaired access disabled");
            return;
        }
        boolean keyFrame = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (awaitingKeyFrame && !keyFrame) return;
        if (keyFrame) awaitingKeyFrame = false;
        if (!sendQueue.offer(new EncodedPacket(socket, packet, ptsUs, flags))) {
            // Keep the TCP session alive. Discard stale queued frames and resume at
            // the next key frame so the decoder can recover without reconnecting.
            sendQueue.clear();
            awaitingKeyFrame = true;
            requestSyncFrame();
            Log.w(TAG, "Video send queue full; dropped stale frames, waiting for key frame");
        }
    }

    private void requestSyncFrame() {
        MediaCodec current = encoder;
        if (current == null || !running) return;
        try {
            Bundle parameters = new Bundle();
            parameters.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            current.setParameters(parameters);
        } catch (Exception error) {
            Log.w(TAG, "Unable to request H.264 key frame", error);
        }
    }

    private void sendQueuedPackets() {
        // The sender is the sole owner of this reusable UDP datagram storage.
        // Reuse it across frames to avoid allocating a 1,200-byte array per frame.
        byte[] udpBuffer = new byte[UDP_DATAGRAM_BYTES];
        ByteBuffer udpDatagram = ByteBuffer.wrap(udpBuffer);
        DatagramPacket udpOutgoing = new DatagramPacket(udpBuffer, udpBuffer.length);
        while (running) {
            Socket sendingSocket = null;
            try {
                EncodedPacket packet = sendQueue.poll(250L, TimeUnit.MILLISECONDS);
                if (packet == null) continue;
                DataOutputStream output;
                InetSocketAddress udpEndpoint;
                synchronized (clientLock) {
                    sendingSocket = clientSocket;
                    output = clientOutput;
                    udpEndpoint = udpClientAddress;
                }
                // A packet captured for an earlier viewer must never leak into a new session.
                if (sendingSocket == null || sendingSocket != packet.session
                        || sendingSocket.isClosed()) continue;
                if (!isUnpairedAccessEnabled()) {
                    disconnectVideoClient(sendingSocket, "unpaired access disabled");
                    continue;
                }
                if (udpEndpoint != null) {
                    sendUdpFrame(packet, udpEndpoint, udpBuffer, udpDatagram, udpOutgoing);
                } else if (output != null) {
                    // Compatibility fallback for older viewers without UDP support.
                    output.writeInt(packet.data.length);
                    output.writeLong(packet.presentationTimeUs);
                    output.writeInt(packet.flags);
                    output.write(packet.data);
                    output.flush();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (IOException error) {
                Log.i(TAG, "Video client disconnected during send", error);
                if (sendingSocket != null) disconnectVideoClient(sendingSocket, "socket write failed");
            } catch (Exception error) {
                if (running) Log.w(TAG, "Video sender failed", error);
            }
        }
        sendQueue.clear();
    }


    private void sendUdpFrame(EncodedPacket packet, InetSocketAddress endpoint,
                              byte[] bytes, ByteBuffer datagram, DatagramPacket outgoing)
            throws IOException {
        DatagramSocket udp = videoUdpSocket;
        if (udp == null || udp.isClosed()) return;
        final int payloadBytes = UDP_DATAGRAM_BYTES - UDP_HEADER_BYTES;
        int total = (packet.data.length + payloadBytes - 1) / payloadBytes;
        if (total <= 0 || total > 4096) {
            Log.w(TAG, "Skipping oversized UDP video frame: " + packet.data.length);
            return;
        }

        // This method runs only on the sender thread, so its datagram storage can
        // be reused safely for every fragment and every frame.
        outgoing.setSocketAddress(endpoint);
        int frameId = ++nextUdpFrameId;
        for (int index = 0; index < total; index++) {
            int offset = index * payloadBytes;
            int count = Math.min(payloadBytes, packet.data.length - offset);
            datagram.clear();
            datagram.putInt(UDP_MAGIC);
            datagram.putInt(frameId);
            datagram.putLong(packet.presentationTimeUs);
            datagram.putInt(packet.flags);
            datagram.putShort((short) total);
            datagram.putShort((short) index);
            datagram.put(packet.data, offset, count);
            outgoing.setData(bytes, 0, UDP_HEADER_BYTES + count);
            udp.send(outgoing);
        }
    }

    private void disconnectVideoClient(Socket socket, String reason) {
        if (socket == null) return;
        boolean wasCurrent;
        synchronized (clientLock) {
            wasCurrent = clientSocket == socket;
            if (wasCurrent) {
                clientSocket = null;
                clientOutput = null;
                udpClientAddress = null;
                sendQueue.clear();
            }
        }
        try { socket.close(); } catch (IOException ignored) { }
        Log.i(TAG, "Video client closed: " + reason + (wasCurrent ? "" : " (stale session)"));
    }

    private static final class EncodedPacket {
        final Socket session;
        final byte[] data;
        final long presentationTimeUs;
        final int flags;

        EncodedPacket(Socket session, byte[] data, long presentationTimeUs, int flags) {
            this.session = session;
            this.data = data;
            this.presentationTimeUs = presentationTimeUs;
            this.flags = flags;
        }
    }

    private boolean isUnpairedAccessEnabled() {
        return getSharedPreferences("MainActivity", MODE_PRIVATE)
                .getBoolean("allow_unpaired_control", false);
    }

    private boolean isSameWifiSubnet(InetAddress remote) {
        try {
            if (!(remote instanceof java.net.Inet4Address)) return false;
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            DhcpInfo dhcp = wifi == null ? null : wifi.getDhcpInfo();
            if (dhcp == null || dhcp.ipAddress == 0 || dhcp.netmask == 0) return false;
            byte[] local = new byte[] {
                    (byte) (dhcp.ipAddress & 0xff),
                    (byte) ((dhcp.ipAddress >> 8) & 0xff),
                    (byte) ((dhcp.ipAddress >> 16) & 0xff),
                    (byte) ((dhcp.ipAddress >> 24) & 0xff)
            };
            byte[] mask = new byte[] {
                    (byte) (dhcp.netmask & 0xff),
                    (byte) ((dhcp.netmask >> 8) & 0xff),
                    (byte) ((dhcp.netmask >> 16) & 0xff),
                    (byte) ((dhcp.netmask >> 24) & 0xff)
            };
            byte[] peer = remote.getAddress();
            for (int i = 0; i < 4; i++) {
                if ((local[i] & mask[i]) != (peer[i] & mask[i])) return false;
            }
            return true;
        } catch (Exception error) {
            Log.w(TAG, "Unable to validate video peer subnet", error);
            return false;
        }
    }

    private void registerWifiNetworkCallback() {
        if (wifiNetworkCallback != null) return;
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null) return;
        wifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onLost(Network network) {
                // This callback is registered for Wi-Fi networks only. Pause first,
                // then retry when the new Wi-Fi network has finished obtaining an IP.
                pauseNetworkTransport();
                networkHandler.removeCallbacks(networkResumeRunnable);
                networkHandler.postDelayed(networkResumeRunnable, 1200L);
            }

            @Override public void onAvailable(Network network) {
                if (networkPaused) {
                    networkHandler.removeCallbacks(networkResumeRunnable);
                    networkHandler.postDelayed(networkResumeRunnable, 800L);
                }
            }
        };
        try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            connectivityManager.registerNetworkCallback(request, wifiNetworkCallback);
            if (wifiIpAddress() == 0) {
                pauseNetworkTransport();
                networkHandler.postDelayed(networkResumeRunnable, 1200L);
            }
        } catch (Exception error) {
            Log.w(TAG, "Unable to monitor Wi-Fi connectivity", error);
            wifiNetworkCallback = null;
        }
    }

    private void pauseNetworkTransport() {
        synchronized (networkLock) {
            if (!running || networkPaused) return;
            networkPaused = true;
            isSharingScreen = false;
            sendQueue.clear();
            awaitingKeyFrame = true;
            Socket activeClient = clientSocket;
            if (activeClient != null) disconnectVideoClient(activeClient, "Wi-Fi disconnected");
            ServerSocket oldServer = serverSocket;
            serverSocket = null;
            if (oldServer != null) {
                try { oldServer.close(); } catch (IOException ignored) { }
            }
            DatagramSocket oldUdp = videoUdpSocket;
            videoUdpSocket = null;
            if (oldUdp != null) oldUdp.close();
            Log.i(TAG, "Wi-Fi disconnected; keeping screen capture alive and pausing network transport");
        }
    }

    private void resumeNetworkTransport() {
        synchronized (networkLock) {
            if (!running || !networkPaused) return;
            if (wifiIpAddress() == 0) {
                networkHandler.postDelayed(networkResumeRunnable, 1500L);
                return;
            }
            try {
                startServer();
                startUdpReceiver();
                networkPaused = false;
                isSharingScreen = true;
                sendQueue.clear();
                awaitingKeyFrame = true;
                requestSyncFrame();
                Log.i(TAG, "Wi-Fi restored; screen sharing network transport is available again");
            } catch (Exception error) {
                ServerSocket failedServer = serverSocket;
                serverSocket = null;
                if (failedServer != null) {
                    try { failedServer.close(); } catch (IOException ignored) { }
                }
                DatagramSocket failedUdp = videoUdpSocket;
                videoUdpSocket = null;
                if (failedUdp != null) failedUdp.close();
                Log.w(TAG, "Unable to restore screen-sharing network transport; retrying", error);
                networkHandler.postDelayed(networkResumeRunnable, 1500L);
            }
        }
    }

    private int wifiIpAddress() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null || !wifi.isWifiEnabled()) return 0;
            return wifi.getConnectionInfo().getIpAddress();
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void unregisterWifiNetworkCallback() {
        networkHandler.removeCallbacks(networkResumeRunnable);
        if (connectivityManager != null && wifiNetworkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(wifiNetworkCallback); }
            catch (Exception ignored) { }
        }
        wifiNetworkCallback = null;
        connectivityManager = null;
    }

    private void stopCapture() {
        if (stopping) return;
        unregisterWifiNetworkCallback();
        synchronized (networkLock) { networkPaused = false; }
        stopping = true;
        running = false;
        isSharingScreen = false;
        sendQueue.clear();
        awaitingKeyFrame = false;
        Socket client;
        synchronized (clientLock) {
            client = clientSocket;
            clientSocket = null;
            clientOutput = null;
            udpClientAddress = null;
            sendQueue.clear();
        }
        if (client != null) {
            try { client.close(); } catch (IOException ignored) { }
        }
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
            serverSocket = null;
        }
        if (videoUdpSocket != null) {
            videoUdpSocket.close();
            videoUdpSocket = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) { }
            try { encoder.release(); } catch (Exception ignored) { }
            encoder = null;
        }
        if (encoderSurface != null) {
            try { encoderSurface.release(); } catch (Exception ignored) { }
            encoderSurface = null;
        }
        MediaProjection oldProjection = projection;
        projection = null;
        if (oldProjection != null) {
            try { oldProjection.stop(); } catch (Exception ignored) { }
        }
        stopForeground(true);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Do not stop sharing when the user removes the app task from Recents.
        // The foreground service remains active until the user explicitly stops it
        // or Android revokes the MediaProjection session.
        Log.i(TAG, "App task removed; keeping foreground screen sharing active");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopCapture();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static final class MediaCodecInfoCompat {
        static final int COLOR_FORMAT_SURFACE = 0x7F000789;
    }
}
