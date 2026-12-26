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
    private TextView status;
    private TextView controlStatus;
    private final ExecutorService controlWorker = Executors.newSingleThreadExecutor();
    private float touchDownX;
    private float touchDownY;
    private long touchDownAt;
    private volatile int videoWidth;
    private volatile int videoHeight;
    private volatile boolean running;
    private volatile Socket socket;
    private volatile MediaCodec decoder;
    private Thread receiveThread;

    private void enterImmersiveMode() {
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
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
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setText("正在等待屏幕画面…");
        status.setPadding(16, 16, 16, 16);
        layout.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout commandBar = new LinearLayout(this);
        commandBar.setOrientation(LinearLayout.HORIZONTAL);
        Button remoteBack = new Button(this);
        remoteBack.setText("对方返回");
        remoteBack.setOnClickListener(v -> sendInputCommand("WRC1|KEY|4"));
        commandBar.addView(remoteBack, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button remoteHome = new Button(this);
        remoteHome.setText("对方主页");
        remoteHome.setOnClickListener(v -> sendInputCommand("WRC1|KEY|3"));
        commandBar.addView(remoteHome, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        layout.addView(commandBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        controlStatus = new TextView(this);
        controlStatus.setText("触摸屏幕即可控制对方设备");
        controlStatus.setPadding(16, 4, 16, 8);
        layout.addView(controlStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        surfaceView = new SurfaceView(this);
        surfaceView.setOnTouchListener((view, event) -> handleTouch(event));
        layout.addView(surfaceView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(layout);
        surfaceView.getHolder().addCallback(this);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        String host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) {
            status.setText("没有提供被控设备 IP");
            return;
        }
        running = true;
        receiveThread = new Thread(() -> receiveVideo(host, holder.getSurface()),
                "wrc-video-receiver");
        receiveThread.start();
    }

    private void receiveVideo(String host, Surface surface) {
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
            MediaFormat format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
            MediaCodec videoDecoder = MediaCodec.createDecoderByType(
                    MediaFormat.MIMETYPE_VIDEO_AVC);
            decoder = videoDecoder;
            videoDecoder.configure(format, surface, null, 0);
            videoDecoder.start();
            boolean udpReady = tryStartUdp(host);
            runOnUiThread(() -> status.setText("已连接 " + host + " · " + width + "×" + height
                    + (udpReady ? " · 低延迟模式" : " · 兼容模式")));

            if (udpReady) {
                receiveUdpVideo(host, videoDecoder);
            } else {
                receiveTcpVideo(input, connection, videoDecoder);
            }
            runOnUiThread(() -> status.setText("屏幕画面连接已断开"));
        } catch (Exception error) {
            if (running) runOnUiThread(() -> status.setText(
                    "屏幕画面连接失败，请检查两台设备是否连接同一无线网络，并确认对方已开启屏幕共享。"));
        } finally {
            running = false;
            MediaCodec current = decoder;
            decoder = null;
            if (current != null) {
                try { current.stop(); } catch (Exception ignored) { }
                try { current.release(); } catch (Exception ignored) { }
            }
            socket = null;
            DatagramSocket udp = activeUdpSocket;
            activeUdpSocket = null;
            if (udp != null) udp.close();
        }
    }


    private boolean tryStartUdp(String host) {
        DatagramSocket udp = null;
        try {
            udp = new DatagramSocket();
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
        int activeFrameId = Integer.MIN_VALUE;
        int highestSeenFrameId = Integer.MIN_VALUE;
        boolean needKeyFrame = true;
        int expectedFragments = 0;
        byte[][] fragments = null;
        int receivedFragments = 0;
        int totalBytes = 0;
        long ptsUs = 0L;
        int flags = 0;
        long lastKeyFrameRequestMs = 0L;
        long statsWindowStartMs = android.os.SystemClock.elapsedRealtime();
        long statsDecodedFrames = 0L;
        long statsLossEvents = 0L;
        while (running && !udp.isClosed()) {
            DatagramPacket datagram = new DatagramPacket(buffer, buffer.length);
            try {
                udp.receive(datagram);
            } catch (java.net.SocketTimeoutException timeout) {
                continue;
            }
            if (datagram.getLength() < UDP_HEADER_BYTES) continue;
            ByteBuffer header = ByteBuffer.wrap(
                    datagram.getData(), datagram.getOffset(), datagram.getLength());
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
                if (fragments != null && receivedFragments < expectedFragments) {
                    needKeyFrame = true;
                    requestKeyFrame = true;
                }
                if (requestKeyFrame) {
                    statsLossEvents++;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastKeyFrameRequestMs >= 500L) {
                        byte[] request = ByteBuffer.allocate(8)
                                .putInt(UDP_MAGIC).putInt(UDP_NEED_KEY_FRAME).array();
                        try {
                            udp.send(new DatagramPacket(request, request.length));
                            lastKeyFrameRequestMs = now;
                        } catch (IOException ignored) { }
                    }
                }
                highestSeenFrameId = frameId;
                activeFrameId = frameId;
                expectedFragments = fragmentCount;
                fragments = new byte[fragmentCount][];
                receivedFragments = 0;
                totalBytes = 0;
                ptsUs = packetPts;
                flags = packetFlags;
            }
            if (fragmentCount != expectedFragments || fragments[fragmentIndex] != null) continue;
            byte[] part = new byte[payloadLength];
            System.arraycopy(datagram.getData(), datagram.getOffset() + UDP_HEADER_BYTES,
                    part, 0, payloadLength);
            fragments[fragmentIndex] = part;
            receivedFragments++;
            totalBytes += payloadLength;
            if (totalBytes > 4 * 1024 * 1024) {
                fragments = null;
                activeFrameId = Integer.MIN_VALUE;
                needKeyFrame = true;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastKeyFrameRequestMs >= 500L) {
                    byte[] request = ByteBuffer.allocate(8)
                            .putInt(UDP_MAGIC).putInt(UDP_NEED_KEY_FRAME).array();
                    try {
                        udp.send(new DatagramPacket(request, request.length));
                        lastKeyFrameRequestMs = now;
                    } catch (IOException ignored) { }
                }
                continue;
            }
            if (receivedFragments == expectedFragments) {
                byte[] frame = new byte[totalBytes];
                int offset = 0;
                for (int i = 0; i < expectedFragments; i++) {
                    byte[] partBytes = fragments[i];
                    if (partBytes == null) {
                        offset = -1;
                        break;
                    }
                    System.arraycopy(partBytes, 0, frame, offset, partBytes.length);
                    offset += partBytes.length;
                }
                fragments = null;
                activeFrameId = Integer.MIN_VALUE;
                if (offset == totalBytes) {
                    boolean keyFrame = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (keyFrame) needKeyFrame = false;
                    if (!needKeyFrame) {
                        decodeVideoPacket(videoDecoder, frame, ptsUs, flags);
                        statsDecodedFrames++;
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
            decodeVideoPacket(videoDecoder, packet, ptsUs, flags);
        }
    }

    private void decodeVideoPacket(MediaCodec videoDecoder, byte[] packet,
            long ptsUs, int flags) throws IOException {
        int inputIndex = -1;
        long inputDeadline = android.os.SystemClock.elapsedRealtime() + 1000L;
        while (running && inputIndex < 0
                && android.os.SystemClock.elapsedRealtime() < inputDeadline) {
            inputIndex = videoDecoder.dequeueInputBuffer(5_000);
        }
        if (!running) return;
        if (inputIndex < 0) throw new IOException("画面解码缓冲区繁忙");
        ByteBuffer inputBuffer = videoDecoder.getInputBuffer(inputIndex);
        if (inputBuffer == null) return;
        inputBuffer.clear();
        if (packet.length > inputBuffer.remaining()) {
            throw new IOException("画面数据超过解码缓冲区容量");
        }
        inputBuffer.put(packet);
        videoDecoder.queueInputBuffer(inputIndex, 0, packet.length, ptsUs, flags);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int outputIndex = videoDecoder.dequeueOutputBuffer(info, 5_000);
        while (outputIndex >= 0) {
            videoDecoder.releaseOutputBuffer(outputIndex, true);
            outputIndex = videoDecoder.dequeueOutputBuffer(info, 0);
        }
    }

    private boolean handleTouch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            touchDownX = event.getX();
            touchDownY = event.getY();
            touchDownAt = android.os.SystemClock.elapsedRealtime();
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            float endX = event.getX();
            float endY = event.getY();
            long duration = Math.max(50L, Math.min(2000L,
                    android.os.SystemClock.elapsedRealtime() - touchDownAt));
            int[] start = mapToVideo(touchDownX, touchDownY);
            int[] end = mapToVideo(endX, endY);
            if (start == null || end == null) return true;
            int x1 = start[0];
            int y1 = start[1];
            int x2 = end[0];
            int y2 = end[1];
            float distance = (float) Math.hypot(endX - touchDownX, endY - touchDownY);
            if (distance < 18.0f * getResources().getDisplayMetrics().density) {
                sendInputCommand("WRC1|TAP|" + x2 + "|" + y2);
            } else {
                sendInputCommand("WRC1|SWIPE|" + x1 + "|" + y1 + "|"
                        + x2 + "|" + y2 + "|" + duration);
            }
            return true;
        }
        return action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_CANCEL;
    }

    private int[] mapToVideo(float x, float y) {
        int viewWidth = Math.max(1, surfaceView.getWidth());
        int viewHeight = Math.max(1, surfaceView.getHeight());
        int sourceWidth = videoWidth > 0 ? videoWidth : viewWidth;
        int sourceHeight = videoHeight > 0 ? videoHeight : viewHeight;
        float scale = Math.min((float) viewWidth / sourceWidth,
                (float) viewHeight / sourceHeight);
        float renderedWidth = sourceWidth * scale;
        float renderedHeight = sourceHeight * scale;
        float left = (viewWidth - renderedWidth) / 2.0f;
        float top = (viewHeight - renderedHeight) / 2.0f;
        if (x < left || y < top || x >= left + renderedWidth
                || y >= top + renderedHeight) return null;
        float sourceX = Math.max(0.0f, Math.min(sourceWidth - 1.0f,
                (x - left) / scale));
        float sourceY = Math.max(0.0f, Math.min(sourceHeight - 1.0f,
                (y - top) / scale));
        return new int[] {
                Math.round(sourceX * 10000.0f / Math.max(1, sourceWidth - 1)),
                Math.round(sourceY * 10000.0f / Math.max(1, sourceHeight - 1))
        };
    }

    private void sendInputCommand(String command) {
        final String host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) return;
        controlWorker.execute(() -> {
            String message;
            try (Socket control = new Socket()) {
                control.connect(new InetSocketAddress(host, 38472), 2500);
                control.setSoTimeout(3000);
                java.io.PrintWriter output = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(control.getOutputStream(),
                                java.nio.charset.StandardCharsets.UTF_8), true);
                java.io.BufferedReader input = new java.io.BufferedReader(
                        new java.io.InputStreamReader(control.getInputStream(),
                                java.nio.charset.StandardCharsets.UTF_8));
                output.println(command);
                String response = input.readLine();
                message = response != null && "WRC1|RESULT|OK".equals(response)
                        ? "触控指令已执行" : "控制失败：" + response;
            } catch (Exception error) {
                message = "远程控制连接失败，请检查网络和对方设备状态。";
            }
            final String result = message;
            if (!isFinishing()) runOnUiThread(() -> controlStatus.setText(result));
        });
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
        DatagramSocket udp = activeUdpSocket;
        activeUdpSocket = null;
        if (udp != null) udp.close();
        Socket current = socket;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) { }
        }
    }

    @Override
    protected void onDestroy() {
        stopViewer();
        controlWorker.shutdownNow();
        super.onDestroy();
    }
}
