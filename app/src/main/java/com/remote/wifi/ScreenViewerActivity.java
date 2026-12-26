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
import java.nio.ByteBuffer;

public class ScreenViewerActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_HOST = "stream_host";
    private static final int STREAM_PORT = ScreenCaptureService.STREAM_PORT;
    private static final int STREAM_MAGIC = 0x57524331;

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

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setText("等待屏幕画面连接…");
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
        controlStatus.setText("触摸画面可控制对方设备");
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
                throw new IOException("视频流格式不正确");
            }
            int csd0Length = input.readInt();
            if (csd0Length <= 0 || csd0Length > 65536) {
                throw new IOException("H.264 SPS 数据异常");
            }
            byte[] csd0 = new byte[csd0Length];
            input.readFully(csd0);
            int csd1Length = input.readInt();
            if (csd1Length <= 0 || csd1Length > 65536) {
                throw new IOException("H.264 PPS 数据异常");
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
            runOnUiThread(() -> status.setText("已连接 " + host + " · " + width + "×" + height));

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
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
                    throw new IOException("视频数据包长度异常：" + length);
                }
                byte[] packet = new byte[length];
                input.readFully(packet);

                int inputIndex = -1;
                long inputDeadline = android.os.SystemClock.elapsedRealtime() + 2000L;
                while (running && inputIndex < 0
                        && android.os.SystemClock.elapsedRealtime() < inputDeadline) {
                    inputIndex = videoDecoder.dequeueInputBuffer(10_000);
                }
                if (!running) break;
                if (inputIndex < 0) {
                    throw new IOException("解码器长时间没有可用输入缓冲区");
                }
                ByteBuffer inputBuffer = videoDecoder.getInputBuffer(inputIndex);
                if (inputBuffer == null) continue;
                inputBuffer.clear();
                if (packet.length > inputBuffer.remaining()) {
                    throw new IOException("视频帧超过解码缓冲区");
                }
                inputBuffer.put(packet);
                videoDecoder.queueInputBuffer(inputIndex, 0, packet.length, ptsUs, flags);

                int outputIndex = videoDecoder.dequeueOutputBuffer(info, 10_000);
                while (outputIndex >= 0) {
                    videoDecoder.releaseOutputBuffer(outputIndex, true);
                    outputIndex = videoDecoder.dequeueOutputBuffer(info, 0);
                }
                // INFO_TRY_AGAIN_LATER and INFO_OUTPUT_FORMAT_CHANGED are
                // normal decoder states; the next frame continues the loop.
            }
            runOnUiThread(() -> status.setText("屏幕画面连接已断开"));
        } catch (Exception error) {
            if (running) runOnUiThread(() -> status.setText(
                    "画面连接失败：" + error.getMessage()));
        } finally {
            running = false;
            MediaCodec current = decoder;
            decoder = null;
            if (current != null) {
                try { current.stop(); } catch (Exception ignored) { }
                try { current.release(); } catch (Exception ignored) { }
            }
            socket = null;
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
                message = "控制连接失败：" + error.getMessage();
            }
            final String result = message;
            if (!isFinishing()) runOnUiThread(() -> controlStatus.setText(result));
        });
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopViewer();
    }

    private void stopViewer() {
        running = false;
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
