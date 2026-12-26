package com.remote.wifi;

import android.app.Activity;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.widget.Button;
import java.io.PrintWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;

public class ScreenViewerActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_HOST = "stream_host";
    private static final int STREAM_PORT = ScreenCaptureService.STREAM_PORT;
    private static final int STREAM_MAGIC = 0x57524331;
    private static final int UDP_MAGIC = 0x57525531;
    private static final int UDP_HELLO = 1;
    private static final int UDP_ACK = 2;
    private static final int UDP_NEED_KEY_FRAME = 3;
    private static final int UDP_HEADER_BYTES = 24;
    private static final int UDP_DATAGRAM_BYTES = 1200;
    private static final int UDP_PORT = ScreenCaptureService.VIDEO_UDP_PORT;

    private SurfaceView surfaceView;
    private android.widget.FrameLayout viewerRoot;
    private int lastFitRootWidth;
    private int lastFitRootHeight;
    private int lastFitVideoWidth;
    private int lastFitVideoHeight;
    private TextView status;
    private TextView controlStatus;
    // Give remote input commands display-class scheduling so they are not delayed
    // behind ordinary background work on older Android 7 devices.
    private final ExecutorService controlWorker = Executors.newSingleThreadExecutor(task ->
            new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
                task.run();
            }, "wrc-input-control"));
    private volatile Socket controlSocket;
    private PrintWriter controlOutput;
    private java.io.BufferedReader controlInput;
    private int controlCommandCount;
    private float touchDownX;
    private float touchDownY;
    private long touchDownAt;
    private volatile int videoWidth;
    private volatile int videoHeight;
    private volatile boolean running;
    private volatile int sessionGeneration;
    private volatile Socket socket;
    private volatile MediaCodec decoder;
    private Thread receiveThread;

    private void enterImmersiveMode() {
        // Android 7.0+沉浸式全屏：隐藏状态栏和底部导航栏，避免系统栏挤占远程画面。
        final int flags = android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        getWindow().getDecorView().setSystemUiVisibility(flags);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams params = getWindow().getAttributes();
            params.layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
            getWindow().setAttributes(params);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        enterImmersiveMode();

        // Use a stable vertical split: video owns only the area above the control bar.
        // This prevents the opaque bottom bar from covering the last part of the video.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(android.graphics.Color.BLACK);
        android.widget.FrameLayout videoArea = new android.widget.FrameLayout(this);
        viewerRoot = videoArea;
        videoArea.setBackgroundColor(android.graphics.Color.BLACK);
        root.addView(videoArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        surfaceView = new SurfaceView(this);
        surfaceView.setOnTouchListener((view, event) -> handleTouch(event));
        android.widget.FrameLayout.LayoutParams videoParams =
                new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.view.Gravity.CENTER);
        videoArea.addView(surfaceView, videoParams);
        videoArea.getViewTreeObserver().addOnGlobalLayoutListener(() -> fitSurfaceToVideo());

        LinearLayout topPanel = new LinearLayout(this);
        topPanel.setOrientation(LinearLayout.VERTICAL);
        topPanel.setPadding(14, 8, 14, 8);
        topPanel.setBackgroundColor(0x99000000);
        status = new TextView(this);
        status.setText("正在等待屏幕画面…");
        status.setTextColor(android.graphics.Color.WHITE);
        status.setTextSize(13);
        topPanel.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        android.widget.FrameLayout.LayoutParams topParams =
                new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        android.view.Gravity.TOP);
        // 隐藏顶部连接状态信息，让远程画面完整显示。
        topPanel.setVisibility(android.view.View.GONE);
        videoArea.addView(topPanel, topParams);

        LinearLayout bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setPadding(0, 0, 0, 0);
        bottomPanel.setBackgroundColor(android.graphics.Color.BLACK);
        // 状态提示保留为不可见字段，避免影响控制连接逻辑；底栏不再显示多余提示。
        controlStatus = new TextView(this);
        controlStatus.setVisibility(android.view.View.GONE);
        // 仅保留三键导航：返回、主页、最近任务。
        LinearLayout commandBar = new LinearLayout(this);
        commandBar.setOrientation(LinearLayout.HORIZONTAL);
        commandBar.setGravity(android.view.Gravity.CENTER);
        commandBar.setBackgroundColor(android.graphics.Color.BLACK);
        addNavigationButton(commandBar, "◁  返回", 4);
        addNavigationButton(commandBar, "⌂  主页", 3);
        addNavigationButton(commandBar, "□  最近任务", 187);
        bottomPanel.addView(commandBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(48 * getResources().getDisplayMetrics().density)));

        // 仅保留音量减、音量加和快捷设置；移除通知栏及读取控件入口。
        LinearLayout systemBar = new LinearLayout(this);
        systemBar.setOrientation(LinearLayout.HORIZONTAL);
        systemBar.setGravity(android.view.Gravity.CENTER);
        systemBar.setBackgroundColor(android.graphics.Color.BLACK);
        addNavigationButton(systemBar, "音量 −", -103);
        addNavigationButton(systemBar, "音量 +", -104);
        addNavigationButton(systemBar, "快捷设置", -101);
        bottomPanel.addView(systemBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(44 * getResources().getDisplayMetrics().density)));
        // The bottom controls are outside the video container, never overlaying video.
        root.addView(bottomPanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        surfaceView.getHolder().addCallback(this);
    }

    private void addNavigationButton(LinearLayout bar, String label, int keyCode) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(android.graphics.Color.WHITE);
        button.setTextSize(12);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(2, 0, 2, 0);
        button.setBackgroundColor(0x00000000);
        button.setOnClickListener(v -> {
            if (keyCode == 0) {
                requestAccessibilityTree();
            } else if (keyCode == -103 || keyCode == -104) {
                sendInputCommand("WRC1|VOLUME|" + (keyCode == -104 ? "UP" : "DOWN"));
            } else {
                sendInputCommand("WRC1|KEY|" + keyCode);
            }
        });
        bar.addView(button, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        String host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) {
            status.setText("没有提供被控设备 IP");
            return;
        }
        final int generation = ++sessionGeneration;
        running = true;
        receiveThread = new Thread(() -> {
            // Network receive and MediaCodec input are latency-sensitive display work.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            receiveVideo(host, holder.getSurface(), generation);
        }, "wrc-video-receiver-" + generation);
        receiveThread.start();
    }

    private void receiveVideo(String host, Surface surface, int generation) {
        while (running && generation == sessionGeneration) {
            receiveVideoOnce(host, surface, generation);
            if (!running || generation != sessionGeneration) break;
            runOnUiThread(() -> {
                if (generation == sessionGeneration) status.setText("连接中断，正在自动重连…");
            });
            try { Thread.sleep(1500L); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); break; }
        }
    }

    private void receiveVideoOnce(String host, Surface surface, int generation) {
        MediaCodec sessionDecoder = null;
        try (Socket connection = new Socket()) {
            socket = connection;
            connection.setTcpNoDelay(true);
            connection.setReceiveBufferSize(512 * 1024);
            connection.connect(new InetSocketAddress(host, STREAM_PORT), 5000);
            DataInputStream input = new DataInputStream(
                    new BufferedInputStream(connection.getInputStream(), 128 * 1024));
            int magic = input.readInt();
            int width = input.readInt();
            int height = input.readInt();
            if (magic != STREAM_MAGIC || width < 2 || height < 2
                    || width > 4096 || height > 4096) {
                throw new IOException("屏幕画面数据格式不正确");
            }
            int csd0Length = input.readInt();
            if (csd0Length <= 0 || csd0Length > 65536) {
                throw new IOException("视频编码参数异常");
            }
            byte[] csd0 = new byte[csd0Length];
            input.readFully(csd0);
            int csd1Length = input.readInt();
            if (csd1Length <= 0 || csd1Length > 65536) {
                throw new IOException("视频编码参数异常");
            }
            byte[] csd1 = new byte[csd1Length];
            input.readFully(csd1);

            videoWidth = width;
            videoHeight = height;
            runOnUiThread(() -> fitSurfaceToVideo());
            MediaFormat format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
            if (generation != sessionGeneration || !running) return;
            sessionDecoder = createAndStartDecoder(width, height, csd0, csd1, surface);
            decoder = sessionDecoder;
            // Temporarily use the proven TCP video path while diagnosing black-screen
            // reports on the UDP fragment receiver. The server already supports this
            // compatibility stream when no UDP HELLO has been registered.
            boolean udpReady = false;
            runOnUiThread(() -> status.setText("已连接 " + host + " · " + width + "×" + height
                    + (udpReady ? " · 低延迟模式" : " · 兼容模式")));

            if (udpReady) {
                receiveUdpVideo(host, sessionDecoder);
            } else {
                receiveTcpVideo(input, connection, sessionDecoder);
            }
            runOnUiThread(() -> status.setText("屏幕画面连接已断开"));
        } catch (Exception error) {
            if (generation == sessionGeneration && running) runOnUiThread(() -> {
                if (generation == sessionGeneration) status.setText(
                        "画面连接中断：" + (error.getMessage() == null ? "请检查网络和共享状态" : error.getMessage()));
            });
        } finally {
            if (decoder == sessionDecoder) decoder = null;
            if (sessionDecoder != null) {
                try { sessionDecoder.stop(); } catch (Exception ignored) { }
                try { sessionDecoder.release(); } catch (Exception ignored) { }
            }
            if (socket == null || socket.isClosed() || generation == sessionGeneration) socket = null;
            DatagramSocket udp = activeUdpSocket;
            if (udp != null && (generation == sessionGeneration || udp.isClosed())) {
                activeUdpSocket = null;
                udp.close();
            }
        }
    }


    // Android 11+ decoders may support the low-latency operating mode.
    // Try it opportunistically, then fall back to the ordinary AVC decoder
    // configuration if this device/codec does not accept the low-latency key.
    private MediaCodec createAndStartDecoder(int width, int height,
            byte[] csd0, byte[] csd1, Surface surface) throws IOException {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            MediaCodec lowLatencyDecoder = null;
            try {
                MediaFormat lowLatencyFormat = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                lowLatencyFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
                lowLatencyFormat.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
                lowLatencyFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                lowLatencyDecoder = MediaCodec.createDecoderByType(
                        MediaFormat.MIMETYPE_VIDEO_AVC);
                lowLatencyDecoder.configure(lowLatencyFormat, surface, null, 0);
                lowLatencyDecoder.start();
                android.util.Log.i("ScreenViewer", "Using Android low-latency AVC decoder mode");
                return lowLatencyDecoder;
            } catch (Exception unsupported) {
                if (lowLatencyDecoder != null) {
                    try { lowLatencyDecoder.stop(); } catch (Exception ignored) { }
                    try { lowLatencyDecoder.release(); } catch (Exception ignored) { }
                }
                android.util.Log.i("ScreenViewer",
                        "Low-latency decoder mode unavailable; using standard AVC mode",
                        unsupported);
            }
        }

        MediaFormat standardFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        standardFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
        standardFormat.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
        MediaCodec standardDecoder = null;
        try {
            standardDecoder = MediaCodec.createDecoderByType(
                    MediaFormat.MIMETYPE_VIDEO_AVC);
            standardDecoder.configure(standardFormat, surface, null, 0);
            standardDecoder.start();
            return standardDecoder;
        } catch (IOException error) {
            if (standardDecoder != null) {
                try { standardDecoder.release(); } catch (Exception ignored) { }
            }
            throw error;
        } catch (RuntimeException error) {
            if (standardDecoder != null) {
                try { standardDecoder.release(); } catch (Exception ignored) { }
            }
            throw error;
        }
    }

    private boolean tryStartUdp(String host) {
        DatagramSocket udp = null;
        try {
            udp = new DatagramSocket();
            // Keep the UDP receive queue deliberately small: a large kernel queue can
            // preserve old screen fragments after a brief decoder stall, making the
            // displayed image lag behind real time. Lost frames recover through the
            // existing key-frame request path; the UDP protocol and session stay intact.
            udp.setReceiveBufferSize(64 * 1024);
            udp.setSoTimeout(700);
            udp.connect(InetAddress.getByName(host), UDP_PORT);
            byte[] hello = ByteBuffer.allocate(8)
                    .putInt(UDP_MAGIC).putInt(UDP_HELLO).array();
            byte[] ack = new byte[16];
            for (int attempt = 0; attempt < 3; attempt++) {
                udp.send(new DatagramPacket(hello, hello.length));
                try {
                    DatagramPacket response = new DatagramPacket(ack, ack.length);
                    udp.receive(response);
                    if (response.getLength() >= 8) {
                        ByteBuffer message = ByteBuffer.wrap(response.getData(),
                                response.getOffset(), response.getLength());
                        if (message.getInt() == UDP_MAGIC && message.getInt() == UDP_ACK) {
                            udp.setSoTimeout(1500);
                            activeUdpSocket = udp;
                            return true;
                        }
                    }
                } catch (java.net.SocketTimeoutException retry) {
                    // Retry the small UDP registration message before falling back to TCP.
                }
            }
        } catch (Exception unavailable) {
            // Older builds and networks that block UDP continue over the TCP stream.
        }
        if (udp != null) udp.close();
        activeUdpSocket = null;
        return false;
    }

    private volatile DatagramSocket activeUdpSocket;

    private void receiveUdpVideo(String host, MediaCodec videoDecoder) throws IOException {
        DatagramSocket udp = activeUdpSocket;
        if (udp == null) throw new IOException("低延迟传输通道未建立");
        byte[] buffer = new byte[UDP_DATAGRAM_BYTES];
        DatagramPacket incoming = new DatagramPacket(buffer, buffer.length);
        ByteBuffer header = ByteBuffer.wrap(buffer);
        byte[] keyFrameRequestBytes = ByteBuffer.allocate(8)
                .putInt(UDP_MAGIC).putInt(UDP_NEED_KEY_FRAME).array();
        DatagramPacket keyFrameRequestPacket =
                new DatagramPacket(keyFrameRequestBytes, keyFrameRequestBytes.length);
        int activeFrameId = Integer.MIN_VALUE;
        int highestSeenFrameId = Integer.MIN_VALUE;
        boolean needKeyFrame = true;
        final int fragmentPayloadBytes = UDP_DATAGRAM_BYTES - UDP_HEADER_BYTES;
        // Sender fragments are fixed-size except for the final fragment.
        byte[] frameBuffer = new byte[4 * 1024 * 1024];
        int[] fragmentLengths = new int[4096];
        int expectedFragments = 0;
        int receivedFragments = 0;
        int totalBytes = 0;
        long ptsUs = 0L;
        int flags = 0;
        long lastKeyFrameRequestMs = 0L;
        long statsWindowStartMs = android.os.SystemClock.elapsedRealtime();
        long statsDecodedFrames = 0L;
        long statsLossEvents = 0L;
        // One receive thread owns this decoder session; reuse BufferInfo per frame.
        MediaCodec.BufferInfo decodeInfo = new MediaCodec.BufferInfo();
        while (running && !udp.isClosed()) {
            incoming.setLength(buffer.length);
            try {
                udp.receive(incoming);
            } catch (java.net.SocketTimeoutException timeout) {
                continue;
            }
            DatagramPacket datagram = incoming;
            if (datagram.getLength() < UDP_HEADER_BYTES) continue;
            header.clear();
            header.position(datagram.getOffset());
            header.limit(datagram.getOffset() + datagram.getLength());
            int magic = header.getInt();
            int frameId = header.getInt();
            long packetPts = header.getLong();
            int packetFlags = header.getInt();
            int fragmentCount = header.getShort() & 0xffff;
            int fragmentIndex = header.getShort() & 0xffff;
            int payloadLength = datagram.getLength() - UDP_HEADER_BYTES;
            if (magic != UDP_MAGIC || fragmentCount <= 0 || fragmentCount > 4096
                    || fragmentIndex >= fragmentCount || payloadLength <= 0) continue;
            if (frameId != activeFrameId) {
                if (highestSeenFrameId != Integer.MIN_VALUE
                        && frameId - highestSeenFrameId <= 0) continue;
                // Any missing or incomplete access unit can invalidate dependent H.264
                // frames. Resume decoding only at the next complete key frame.
                boolean requestKeyFrame = false;
                if (highestSeenFrameId != Integer.MIN_VALUE
                        && frameId != highestSeenFrameId + 1) {
                    needKeyFrame = true;
                    requestKeyFrame = true;
                }
                if (activeFrameId != Integer.MIN_VALUE
                        && receivedFragments < expectedFragments) {
                    needKeyFrame = true;
                    requestKeyFrame = true;
                }
                if (requestKeyFrame) {
                    statsLossEvents++;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastKeyFrameRequestMs >= 500L) {
                        try {
                            udp.send(keyFrameRequestPacket);
                            lastKeyFrameRequestMs = now;
                        } catch (IOException ignored) { }
                    }
                }
                highestSeenFrameId = frameId;
                activeFrameId = frameId;
                expectedFragments = fragmentCount;
                java.util.Arrays.fill(fragmentLengths, 0, fragmentCount, 0);
                receivedFragments = 0;
                totalBytes = 0;
                ptsUs = packetPts;
                flags = packetFlags;
            }
            if (fragmentCount != expectedFragments || fragmentLengths[fragmentIndex] != 0) continue;
            int fragmentOffset = fragmentIndex * fragmentPayloadBytes;
            if (payloadLength > fragmentPayloadBytes || fragmentOffset < 0
                    || fragmentOffset + payloadLength > frameBuffer.length
                    || (fragmentIndex < fragmentCount - 1
                            && payloadLength != fragmentPayloadBytes)) {
                expectedFragments = 0;
                activeFrameId = Integer.MIN_VALUE;
                needKeyFrame = true;
                continue;
            }
            System.arraycopy(datagram.getData(), datagram.getOffset() + UDP_HEADER_BYTES,
                    frameBuffer, fragmentOffset, payloadLength);
            fragmentLengths[fragmentIndex] = payloadLength;
            receivedFragments++;
            totalBytes += payloadLength;
            if (totalBytes > frameBuffer.length) {
                expectedFragments = 0;
                activeFrameId = Integer.MIN_VALUE;
                needKeyFrame = true;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastKeyFrameRequestMs >= 500L) {
                    try {
                        udp.send(keyFrameRequestPacket);
                        lastKeyFrameRequestMs = now;
                    } catch (IOException ignored) { }
                }
                continue;
            }
            if (receivedFragments == expectedFragments) {
                int assembledBytes = 0;
                for (int i = 0; i < expectedFragments; i++) {
                    int partLength = fragmentLengths[i];
                    if (partLength <= 0 || (i < expectedFragments - 1
                            && partLength != fragmentPayloadBytes)) {
                        assembledBytes = -1;
                        break;
                    }
                    assembledBytes += partLength;
                }
                activeFrameId = Integer.MIN_VALUE;
                if (assembledBytes == totalBytes) {
                    boolean keyFrame = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (keyFrame) needKeyFrame = false;
                    if (!needKeyFrame) {
                        boolean decoded = decodeVideoPacket(videoDecoder, frameBuffer,
                                totalBytes, ptsUs, flags, decodeInfo);
                        if (decoded) {
                            statsDecodedFrames++;
                        } else {
                            // Decoder input pressure is local overload, not a network failure.
                            // Drop dependent frames until a fresh IDR arrives; keep this UDP
                            // session alive and use the existing key-frame request message.
                            needKeyFrame = true;
                            long now = android.os.SystemClock.elapsedRealtime();
                            if (now - lastKeyFrameRequestMs >= 500L) {
                                try {
                                    udp.send(keyFrameRequestPacket);
                                    lastKeyFrameRequestMs = now;
                                } catch (IOException ignored) { }
                            }
                        }
                    }
                    long statsNow = android.os.SystemClock.elapsedRealtime();
                    if (statsNow - statsWindowStartMs >= 5000L) {
                        final long fps = statsDecodedFrames * 1000L
                                / Math.max(1L, statsNow - statsWindowStartMs);
                        final long losses = statsLossEvents;
                        runOnUiThread(() -> status.setText("已连接 " + host
                                + " · 低延迟模式 · " + fps + " 帧/秒 · 丢帧次数 " + losses));
                        statsDecodedFrames = 0L;
                        statsWindowStartMs = statsNow;
                    }
                }
            }
        }
    }

    private void receiveTcpVideo(DataInputStream input, Socket connection,
            MediaCodec videoDecoder) throws IOException {
        boolean needKeyFrame = false;
        MediaCodec.BufferInfo decodeInfo = new MediaCodec.BufferInfo();
        while (running && !connection.isClosed()) {
            int length;
            try {
                length = input.readInt();
            } catch (IOException disconnected) {
                break;
            }
            long ptsUs = input.readLong();
            int flags = input.readInt();
            if (length <= 0 || length > 4 * 1024 * 1024) {
                throw new IOException("画面数据长度异常：" + length);
            }
            byte[] packet = new byte[length];
            input.readFully(packet);
            boolean keyFrame = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            if (needKeyFrame && !keyFrame) continue;
            if (keyFrame) needKeyFrame = false;
            if (!decodeVideoPacket(videoDecoder, packet, packet.length, ptsUs, flags, decodeInfo)) {
                // TCP compatibility mode has no key-frame request command. Keep the
                // existing TCP session and resume at the encoder's next periodic IDR.
                needKeyFrame = true;
            }
        }
    }

    private boolean decodeVideoPacket(MediaCodec videoDecoder, byte[] packet,
            int packetLength, long ptsUs, int flags, MediaCodec.BufferInfo info) throws IOException {
        int inputIndex = -1;
        // Keep the UDP receive loop responsive on Android 7: wait only briefly
        // for a decoder input slot so old screen frames cannot accumulate in the
        // kernel receive queue while this thread is blocked.
        // Do not let a slow decoder stall the UDP receive loop for a large part
        // of a frame interval. Drop this access unit and recover on the next IDR.
        long inputWaitMs = android.os.Build.VERSION.SDK_INT <= 25 ? 8L : 10L;
        long inputDeadline = android.os.SystemClock.elapsedRealtime() + inputWaitMs;
        while (running && inputIndex < 0
                && android.os.SystemClock.elapsedRealtime() < inputDeadline) {
            inputIndex = videoDecoder.dequeueInputBuffer(2_000);
        }
        if (!running) return false;
        if (inputIndex < 0) return false;
        ByteBuffer inputBuffer = videoDecoder.getInputBuffer(inputIndex);
        if (inputBuffer == null) {
            throw new IOException("无法获取视频解码缓冲区");
        }
        inputBuffer.clear();
        if (packetLength <= 0 || packetLength > packet.length
                || packetLength > inputBuffer.remaining()) {
            throw new IOException("画面数据超过解码缓冲区容量");
        }
        inputBuffer.put(packet, 0, packetLength);
        videoDecoder.queueInputBuffer(inputIndex, 0, packetLength, ptsUs, flags);
        // Never wait for a rendered output on the network receive thread.
        // Surface output is released as soon as it is ready; the next UDP datagram
        // can be received immediately instead of adding a fixed per-frame delay.
        int outputIndex = videoDecoder.dequeueOutputBuffer(info, 0);
        while (outputIndex >= 0) {
            videoDecoder.releaseOutputBuffer(outputIndex, true);
            outputIndex = videoDecoder.dequeueOutputBuffer(info, 0);
        }
        return true;
    }

    /**
     * Keep the remote display surface edge-to-edge. The decoder scales its output
     * to the full viewer surface so the controller screen is filled without
     * letterbox margins; touch coordinates use this same surface area.
     */
    private void fitSurfaceToVideo() {
        if (viewerRoot == null || surfaceView == null) return;
        int rootWidth = viewerRoot.getWidth();
        int rootHeight = viewerRoot.getHeight();
        if (rootWidth <= 0 || rootHeight <= 0) return;
        android.widget.FrameLayout.LayoutParams params =
                (android.widget.FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (params.width != android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                || params.height != android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                || params.gravity != android.view.Gravity.CENTER) {
            params.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT;
            params.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT;
            params.gravity = android.view.Gravity.CENTER;
            surfaceView.setLayoutParams(params);
        }
        lastFitRootWidth = rootWidth;
        lastFitRootHeight = rootHeight;
        lastFitVideoWidth = videoWidth;
        lastFitVideoHeight = videoHeight;
    }

    private long lastTouchMoveSentAt;
    private float lastTouchMoveX;
    private float lastTouchMoveY;
    private boolean streamingTouchActive;

    private boolean handleTouch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            touchDownX = event.getX();
            touchDownY = event.getY();
            touchDownAt = android.os.SystemClock.elapsedRealtime();
            lastTouchMoveSentAt = touchDownAt;
            lastTouchMoveX = touchDownX;
            lastTouchMoveY = touchDownY;
            // The remote device, not this controller, selects the API-appropriate touch backend.
            streamingTouchActive = true;
            if (streamingTouchActive) {
                int[] point = mapToVideo(touchDownX, touchDownY);
                if (point != null) sendInputCommand("WRC1|TOUCH|DOWN|" + point[0] + "|" + point[1], false);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (streamingTouchActive) {
                long now = android.os.SystemClock.elapsedRealtime();
                float x = event.getX();
                float y = event.getY();
                // Limit move reports to about 30 per second to avoid flooding
                // the single ordered TCP control stream with redundant points.
                if (now - lastTouchMoveSentAt >= 32L
                        && Math.hypot(x - lastTouchMoveX, y - lastTouchMoveY) >= 2.0f) {
                    int[] point = mapToVideo(x, y);
                    if (point != null) {
                        sendInputCommand("WRC1|TOUCH|MOVE|" + point[0] + "|" + point[1], false);
                        lastTouchMoveSentAt = now;
                        lastTouchMoveX = x;
                        lastTouchMoveY = y;
                    }
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            float endX = event.getX();
            float endY = event.getY();
            int[] end = mapToVideo(endX, endY);
            if (streamingTouchActive) {
                if (end != null) sendInputCommand("WRC1|TOUCH|UP|" + end[0] + "|" + end[1], false);
                streamingTouchActive = false;
                return true;
            }
            // Android 7.0 keeps its existing single complete-gesture path.
            long duration = Math.max(50L, Math.min(800L,
                    android.os.SystemClock.elapsedRealtime() - touchDownAt));
            int[] start = mapToVideo(touchDownX, touchDownY);
            if (start == null || end == null) return true;
            float distance = (float) Math.hypot(endX - touchDownX, endY - touchDownY);
            if (distance < 8.0f * getResources().getDisplayMetrics().density) {
                sendInputCommand("WRC1|TAP|" + end[0] + "|" + end[1]);
            } else {
                sendInputCommand("WRC1|SWIPE|" + start[0] + "|" + start[1] + "|"
                        + end[0] + "|" + end[1] + "|" + duration);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            if (streamingTouchActive) {
                int[] point = mapToVideo(event.getX(), event.getY());
                if (point != null) sendInputCommand("WRC1|TOUCH|CANCEL|" + point[0] + "|" + point[1], false);
                streamingTouchActive = false;
            }
            return true;
        }
        return false;
    }

    private int[] mapToVideo(float x, float y) {
        int viewWidth = Math.max(1, surfaceView.getWidth());
        int viewHeight = Math.max(1, surfaceView.getHeight());
        // The decoder renders into the full-screen SurfaceView. Map touches over
        // that same full area so the remote coordinates match the displayed image.
        float normalizedX = Math.max(0.0f, Math.min(1.0f, x / viewWidth));
        float normalizedY = Math.max(0.0f, Math.min(1.0f, y / viewHeight));
        return new int[] {
                Math.round(normalizedX * 10000.0f),
                Math.round(normalizedY * 10000.0f)
        };
    }

    private void sendInputCommand(String command) { sendInputCommand(command, true); }

    private void sendInputCommand(String command, boolean showStatus) {
        final String host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) return;
        controlWorker.execute(() -> {
            String message;
            try {
                String response = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        if (controlSocket == null || controlSocket.isClosed()
                                || controlSocket.isInputShutdown() || controlSocket.isOutputShutdown()
                                || controlCommandCount >= 900) {
                            closeControlConnection();
                            Socket connection = new Socket();
                            connection.setTcpNoDelay(true);
                            connection.connect(new InetSocketAddress(host, 38472), 1800);
                            connection.setSoTimeout(2500);
                            controlSocket = connection;
                            controlOutput = new PrintWriter(new OutputStreamWriter(
                                    connection.getOutputStream(), StandardCharsets.UTF_8), true);
                            controlInput = new java.io.BufferedReader(new java.io.InputStreamReader(
                                    connection.getInputStream(), StandardCharsets.UTF_8));
                            controlCommandCount = 0;
                        }
                        controlOutput.println(command);
                        if (controlOutput.checkError()) throw new IOException("控制指令发送失败");
                        response = controlInput.readLine();
                        if (response == null) throw new IOException("控制连接已断开");
                        controlCommandCount++;
                        break;
                    } catch (IOException reconnect) {
                        closeControlConnection();
                        if (attempt == 1) throw reconnect;
                    }
                }
                if (response != null && "WRC1|RESULT|OK".equals(response)) {
                    message = "触控指令已执行";
                } else if (response != null && response.startsWith("WRC1|RESULT|REJECTED|")) {
                    String encoded = response.substring("WRC1|RESULT|REJECTED|".length());
                    try {
                        message = "被控设备执行失败：" + new String(
                                android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP),
                                StandardCharsets.UTF_8);
                    } catch (Exception decodeError) {
                        message = "被控设备执行失败，请查看被控设备 Shizuku 输入服务状态";
                    }
                } else if ("WRC1|ERROR|CONTROL_DISABLED".equals(response)) {
                    message = "控制未开启：请在被控设备设置中开启“允许未配对设备直接控制”";
                    closeControlConnection();
                } else if ("WRC1|ERROR|INPUT_SERVICE_OFFLINE".equals(response)) {
                    message = "控制不可用：请在被控设备连接 Shizuku 输入服务";
                    closeControlConnection();
                } else if ("WRC1|ERROR|NOT_SAME_WIFI".equals(response)) {
                    message = "控制被拒绝：两台设备必须处于同一 Wi-Fi 网段";
                    closeControlConnection();
                } else {
                    message = "控制失败：" + (response == null ? "对方无响应" : response);
                    closeControlConnection();
                }
            } catch (Exception error) {
                closeControlConnection();
                message = "远程控制连接失败，请检查网络和对方设备状态。";
            }
            final String result = message;
            if (showStatus && !isFinishing()) runOnUiThread(() -> controlStatus.setText(result));
        });
    }

    private void requestAccessibilityTree() {
        final String host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) return;
        controlStatus.setText("正在读取被控设备的窗口控件…");
        controlWorker.execute(() -> {
            String message;
            try {
                if (controlSocket == null || controlSocket.isClosed()
                        || controlSocket.isInputShutdown() || controlSocket.isOutputShutdown()
                        || controlCommandCount >= 90) {
                    closeControlConnection();
                    Socket connection = new Socket();
                    connection.setTcpNoDelay(true);
                    connection.connect(new InetSocketAddress(host, 38472), 2500);
                    connection.setSoTimeout(7000);
                    controlSocket = connection;
                    controlOutput = new PrintWriter(new OutputStreamWriter(
                            connection.getOutputStream(), StandardCharsets.UTF_8), true);
                    controlInput = new java.io.BufferedReader(new java.io.InputStreamReader(
                            connection.getInputStream(), StandardCharsets.UTF_8));
                    controlCommandCount = 0;
                } else {
                    controlSocket.setSoTimeout(7000);
                }
                controlOutput.println("WRC1|DUMP_NODES");
                if (controlOutput.checkError()) throw new IOException("控件读取请求发送失败");
                String response = controlInput.readLine();
                controlCommandCount++;
                if (response != null && response.startsWith("WRC1|NODES|")) {
                    String encoded = response.substring("WRC1|NODES|".length());
                    message = new String(android.util.Base64.decode(encoded,
                            android.util.Base64.NO_WRAP), StandardCharsets.UTF_8);
                } else if ("WRC1|NODES_ERROR|ACCESSIBILITY_OFFLINE".equals(response)) {
                    message = "被控设备的无障碍服务尚未连接，请在被控设备设置中开启无障碍服务。";
                } else if ("WRC1|ERROR|CONTROL_DISABLED".equals(response)) {
                    message = "被控设备尚未开启“允许未配对设备直接控制”。";
                    closeControlConnection();
                } else {
                    message = "读取失败：" + (response == null ? "被控设备没有响应" : response);
                }
            } catch (Exception error) {
                closeControlConnection();
                message = "读取控件失败，请确认被控设备已开启无障碍服务并处于同一 Wi-Fi。";
            }
            final String result = message;
            if (!isFinishing()) runOnUiThread(() -> {
                controlStatus.setText(result.startsWith("窗口控件树")
                        ? "已读取被控设备窗口控件" : result);
                android.widget.ScrollView scroll = new android.widget.ScrollView(this);
                TextView content = new TextView(this);
                content.setText(result);
                content.setTextSize(12);
                content.setTextIsSelectable(true);
                content.setPadding(24, 18, 24, 18);
                scroll.addView(content);
                new android.app.AlertDialog.Builder(this)
                        .setTitle("被控设备控件信息")
                        .setView(scroll)
                        .setPositiveButton("关闭", null)
                        .show();
            });
        });
    }

    private void closeControlConnection() {
        Socket old = controlSocket;
        controlSocket = null;
        controlOutput = null;
        controlInput = null;
        controlCommandCount = 0;
        if (old != null) {
            try { old.close(); } catch (IOException ignored) { }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersiveMode();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopViewer();
    }

    private void stopViewer() {
        running = false;
        sessionGeneration++;
        DatagramSocket udp = activeUdpSocket;
        activeUdpSocket = null;
        if (udp != null) udp.close();
        Socket current = socket;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) { }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The viewer may keep its socket and decoder while the Activity is backgrounded.
        // Ask for a fresh IDR frame so the resumed Surface does not wait for the next
        // periodic key frame before showing the live screen.
        requestFreshKeyFrame();
    }

    private void requestFreshKeyFrame() {
        DatagramSocket udp = activeUdpSocket;
        if (udp == null || udp.isClosed()) return;
        try {
            byte[] request = ByteBuffer.allocate(8)
                    .putInt(UDP_MAGIC).putInt(UDP_NEED_KEY_FRAME).array();
            udp.send(new DatagramPacket(request, request.length));
        } catch (IOException error) {
            android.util.Log.w("ScreenViewer", "Unable to request key frame on resume", error);
        }
    }

    @Override
    protected void onDestroy() {
        stopViewer();
        controlWorker.shutdownNow();
        closeControlConnection();
        super.onDestroy();
    }
}
