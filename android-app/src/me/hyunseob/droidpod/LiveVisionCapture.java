package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DroidDive Phase 3 Live Vision Capture Engine:
 * - Uses opt-in MediaProjection + VirtualDisplay for zero-cooldown frame access (up to 30 fps),
 *   bypassing Android's 333ms AccessibilityService.takeScreenshot() limit.
 * - Maintains a latest-frame Bitmap snapshot for <15ms DirtyRegionEncoder delta patches.
 * - Optionally runs a hardware MediaCodec H.264 encoder (video/avc) streaming length-prefixed
 *   Annex-B NALUs over loopback TCP (127.0.0.1:18789) to tsfunnel's Pion WebRTC VideoTrack.
 * - Respects Android 14+ single-use consent and Android 15 QPR1+ lock-stop callbacks cleanly.
 */
final class LiveVisionCapture {
    private static final String TAG = "DroidDiveVision";
    static final int H264_LOOPBACK_PORT = 18889;
    private static final int MAX_LONG_EDGE = 720;
    private static final int H264_FPS = 20;
    private static final int H264_BITRATE = 1_200_000;

    private static final Object LOCK = new Object();
    private static volatile Context appContext;
    private static volatile boolean active;
    private static volatile boolean consentPending;
    private static volatile int captureWidth;
    private static volatile int captureHeight;
    private static volatile long frameSeq;

    private static MediaProjection projection;
    private static VirtualDisplay virtualDisplay;
    private static VirtualDisplay h264Display;
    private static ImageReader imageReader;
    private static HandlerThread workerThread;
    private static Handler workerHandler;
    private static CountDownLatch fgLatch;

    private static final Object FRAME_LOCK = new Object();
    private static Bitmap latestFrame;

    // Hardware H.264 loopback streamer for Pion WebRTC VideoTrack
    private static ServerSocket h264Server;
    private static Thread h264AcceptThread;
    private static volatile MediaCodec h264Codec;
    private static final AtomicBoolean h264Running = new AtomicBoolean(false);

    private LiveVisionCapture() {}

    static boolean isActive() {
        return active;
    }

    static boolean isConsentPending() {
        return consentPending;
    }

    static void markConsentPending(boolean pending) {
        consentPending = pending;
        BridgeState.update(bs -> {});
        QuickTiles.requestUpdate(appContext);
    }

    static void onForegroundReady(Context ctx) {
        if (ctx != null) appContext = ctx.getApplicationContext();
        CountDownLatch latch;
        synchronized (LOCK) {
            latch = fgLatch;
        }
        if (latch != null) latch.countDown();
    }

    static void onServiceDestroyed() {
        teardown(false);
    }

    static boolean startFromConsent(Context ctx, int resultCode, Intent data) {
        consentPending = false;
        Context app = ctx.getApplicationContext();
        appContext = app;
        if (resultCode != Activity.RESULT_OK || data == null) {
            QuickTiles.requestUpdate(app);
            return false;
        }
        stop(app);

        CountDownLatch latch = new CountDownLatch(1);
        synchronized (LOCK) {
            fgLatch = latch;
        }
        Intent svc = new Intent(app, LiveVisionService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(svc);
        } else {
            app.startService(svc);
        }
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out waiting for LiveVisionService foreground");
                stop(app);
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop(app);
            return false;
        }

        try {
            MediaProjectionManager mpm = (MediaProjectionManager) app.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                stop(app);
                return false;
            }
            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) {
                stop(app);
                return false;
            }

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
            } else {
                dm = app.getResources().getDisplayMetrics();
            }
            int screenW = Math.max(1, dm.widthPixels);
            int screenH = Math.max(1, dm.heightPixels);
            int dpi = Math.max(160, dm.densityDpi);

            int longEdge = Math.max(screenW, screenH);
            double scale = longEdge > MAX_LONG_EDGE ? (double) MAX_LONG_EDGE / longEdge : 1.0;
            // Align to 16px boundaries for hardware H.264 MediaCodec compatibility
            int w = Math.max(160, ((int) Math.round(screenW * scale)) & ~15);
            int h = Math.max(160, ((int) Math.round(screenH * scale)) & ~15);

            HandlerThread ht = new HandlerThread("droiddive-vision");
            ht.start();
            Handler handler = new Handler(ht.getLooper());

            mp.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    Log.i(TAG, "MediaProjection stopped by OS/user; reverting to Phase 2");
                    stop(app);
                }
            }, handler);

            ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    Bitmap bmp = imageToBitmap(img, w, h);
                    if (bmp != null) {
                        synchronized (FRAME_LOCK) {
                            Bitmap old = latestFrame;
                            latestFrame = bmp;
                            frameSeq++;
                            if (old != null && !old.isRecycled()) old.recycle();
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Frame acquire error: " + t.getMessage());
                } finally {
                    if (img != null) img.close();
                }
            }, handler);

            VirtualDisplay vd = mp.createVirtualDisplay(
                    "DroidDiveLiveVision",
                    w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(),
                    null,
                    handler);

            synchronized (LOCK) {
                projection = mp;
                virtualDisplay = vd;
                imageReader = reader;
                workerThread = ht;
                workerHandler = handler;
                captureWidth = w;
                captureHeight = h;
                active = true;
            }
            startH264LoopbackServer(dpi);
            DirtyRegionEncoder.clearAll();
            BridgeState.update(bs -> {});
            QuickTiles.requestUpdate(app);
            Log.i(TAG, "Live Vision (Phase 3) started at " + w + "x" + h);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start Live Vision: " + t.getMessage(), t);
            stop(app);
            return false;
        }
    }

    static void stop(Context ctx) {
        if (ctx != null) appContext = ctx.getApplicationContext();
        teardown(true);
        if (ctx != null) {
            try {
                ctx.getApplicationContext().stopService(new Intent(ctx.getApplicationContext(), LiveVisionService.class));
            } catch (Throwable ignored) {}
        }
    }

    private static void teardown(boolean stopProjection) {
        active = false;
        consentPending = false;
        h264Running.set(false);
        synchronized (LOCK) {
            if (h264Server != null) {
                try { h264Server.close(); } catch (Throwable ignored) {}
                h264Server = null;
            }
            stopH264EncoderLocked();
            if (virtualDisplay != null) {
                try { virtualDisplay.release(); } catch (Throwable ignored) {}
                virtualDisplay = null;
            }
            if (imageReader != null) {
                try { imageReader.close(); } catch (Throwable ignored) {}
                imageReader = null;
            }
            if (projection != null) {
                if (stopProjection) {
                    try { projection.stop(); } catch (Throwable ignored) {}
                }
                projection = null;
            }
            if (workerThread != null) {
                workerThread.quitSafely();
                workerThread = null;
                workerHandler = null;
            }
        }
        synchronized (FRAME_LOCK) {
            if (latestFrame != null && !latestFrame.isRecycled()) {
                latestFrame.recycle();
            }
            latestFrame = null;
        }
        DirtyRegionEncoder.clearAll();
        BridgeState.update(bs -> {});
        QuickTiles.requestUpdate(appContext);
    }

    /** Returns a mutable copy of the latest Live Vision frame, or null if inactive/not yet ready. */
    static Bitmap copyLatestFrame() {
        if (!active) return null;
        synchronized (FRAME_LOCK) {
            if (latestFrame == null || latestFrame.isRecycled()) return null;
            return latestFrame.copy(Bitmap.Config.ARGB_8888, false);
        }
    }

    private static Bitmap imageToBitmap(Image img, int width, int height) {
        Image.Plane[] planes = img.getPlanes();
        if (planes == null || planes.length == 0) return null;
        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int rowPadding = rowStride - pixelStride * width;
        int paddedW = width + rowPadding / Math.max(1, pixelStride);
        Bitmap raw = Bitmap.createBitmap(paddedW, height, Bitmap.Config.ARGB_8888);
        raw.copyPixelsFromBuffer(buffer);
        if (paddedW == width) return raw;
        Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, width, height);
        raw.recycle();
        return cropped;
    }

    /**
     * Localhost-only H.264 Annex-B streaming server (127.0.0.1:18789) consumed by
     * tsfunnel's Pion WebRTC /dive/rtc VideoTrack. Starts hardware MediaCodec on demand
     * only while a WebRTC consumer is connected, so idle battery/CPU cost is near zero.
     */
    private static void startH264LoopbackServer(int dpi) {
        h264Running.set(true);
        h264AcceptThread = new Thread(() -> {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket(H264_LOOPBACK_PORT, 2, InetAddress.getByName("127.0.0.1"));
                synchronized (LOCK) {
                    h264Server = ss;
                }
                while (h264Running.get() && active) {
                    Socket client = ss.accept();
                    streamH264ToClient(client, dpi);
                }
            } catch (IOException ignored) {
            } finally {
                if (ss != null) {
                    try { ss.close(); } catch (IOException ignored) {}
                }
            }
        }, "droiddive-h264-srv");
        h264AcceptThread.setDaemon(true);
        h264AcceptThread.start();
    }

    private static void streamH264ToClient(Socket client, int dpi) {
        MediaCodec codec = null;
        Surface inputSurface = null;
        try {
            client.setTcpNoDelay(true);
            int w = captureWidth;
            int h = captureHeight;
            if (!active || w <= 0 || h <= 0) return;

            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, H264_BITRATE);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, H264_FPS);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L);

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = codec.createInputSurface();
            codec.start();

            synchronized (LOCK) {
                h264Codec = codec;
            }

            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream(), 64 * 1024));
            // Header: width (4B), height (4B), fps (4B)
            out.writeInt(w);
            out.writeInt(h);
            out.writeInt(H264_FPS);
            out.flush();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] buf = new byte[128 * 1024];
            long lastFedSeq = -1L;
            long lastPushMs = 0L;
            final long minIntervalMs = Math.max(16L, 1000L / H264_FPS);

            while (h264Running.get() && active && !client.isClosed()) {
                long nowMs = android.os.SystemClock.uptimeMillis();
                long curSeq = frameSeq;
                // Frame-change gating: push frame to H.264 encoder only when a new frame arrived
                // (or periodic 1s keepalive so decoder stays synced without wasting bitrate on static screens).
                boolean shouldFeed = (curSeq != lastFedSeq && nowMs - lastPushMs >= minIntervalMs)
                        || (lastFedSeq == -1L && curSeq > 0L)
                        || (nowMs - lastPushMs >= 1000L && curSeq > 0L);
                if (shouldFeed) {
                    Bitmap snap = copyLatestFrame();
                    if (snap != null) {
                        try {
                            android.graphics.Canvas canvas = inputSurface.lockCanvas(null);
                            try {
                                canvas.drawBitmap(snap, 0f, 0f, null);
                            } finally {
                                inputSurface.unlockCanvasAndPost(canvas);
                            }
                            lastFedSeq = curSeq;
                            lastPushMs = nowMs;
                        } finally {
                            snap.recycle();
                        }
                    }
                }

                int index = codec.dequeueOutputBuffer(info, 25_000);
                if (index >= 0) {
                    try {
                        if (info.size > 0) {
                            ByteBuffer ob = codec.getOutputBuffer(index);
                            if (ob != null) {
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                if (buf.length < info.size) buf = new byte[info.size];
                                ob.get(buf, 0, info.size);
                                // Frame packet: [4B len][8B ptsUs][1B flags][Annex-B bytes]
                                out.writeInt(info.size);
                                out.writeLong(info.presentationTimeUs);
                                out.writeByte(info.flags & 0xff);
                                out.write(buf, 0, info.size);
                                out.flush();
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "H.264 stream ended: " + t.getMessage());
        } finally {
            synchronized (LOCK) {
                stopH264EncoderLocked();
            }
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Throwable ignored) {}
            }
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private static void stopH264EncoderLocked() {
        if (h264Display != null) {
            try { h264Display.release(); } catch (Throwable ignored) {}
            h264Display = null;
        }
        if (h264Codec != null) {
            try { h264Codec.stop(); } catch (Throwable ignored) {}
            try { h264Codec.release(); } catch (Throwable ignored) {}
            h264Codec = null;
        }
    }
}
