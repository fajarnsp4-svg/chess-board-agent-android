package com.fajar.chessagent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

/** Layanan foreground MediaProjection: menyuapi frame RGBA ke AgentController. */
public final class ScreenCaptureService extends Service {
    private static final String CHANNEL = "chess_agent_capture";
    private static final long INTERVAL_MS = 250;

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_DATA = "data";

    /** Frame terakhir (downscale untuk kalibrasi), diakses dari CalibrationActivity. */
    public static volatile Bitmap lastFrame = null;
    /** Frame beku untuk kalibrasi (diambil saat tombol kalibrasi ditekan, agar tidak tertimpa frame layar agen). */
    public static volatile Bitmap frozenFrame = null;
    public static volatile int frozenFrameFullW = 0, frozenFrameFullH = 0;
    /** Berubah tiap kali lastFrame diperbarui; dipakai untuk menunggu frame segar. */
    public static volatile long previewSeq = 0;
    /** Ukuran frame penuh sebelum downscale (untuk memetakan hasil auto-detect ke lastFrame). */
    public static volatile int lastFrameFullW = 0, lastFrameFullH = 0;
    /** True setelah Accessibility.takeScreenshot berhasil: MediaProjection diabaikan. */
    public static volatile boolean useAccessibilityCapture = false;
    private static volatile boolean a11ySourceReported = false;
    /** True setelah frame MediaProjection pertama masuk; bila tetap false, fallback a11y aktif. */
    private static volatile boolean mediaProjectionFrames = false;
    /** Waktu frame terakhir dari sumber mana pun; dipakai mendeteksi MediaProjection yang mandek tanpa onStop. */
    private static volatile long lastFrameTs = 0;

    public static long lastFrameAgeMs() {
        return lastFrameTs == 0 ? -1 : System.currentTimeMillis() - lastFrameTs;
    }

    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private android.os.HandlerThread frameThread;
    private long lastTs = 0;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getParcelableExtra(EXTRA_DATA) == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            // OriginOS/Android 14 tetap mewajibkan tipe FGS mediaProjection meski targetSdk 33.
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1001, notification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(1001, notification());
            }
            if (!BoardDetector.init()) {
                AgentController.status("OpenCV gagal dimuat");
                stopSelf();
                return START_NOT_STICKY;
            }
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) {
                AgentController.status("MediaProjection gagal dibuat");
                stopSelf();
                return START_NOT_STICKY;
            }
            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    mediaProjectionFrames = false;
                    AgentController.status("Tangkap layar dihentikan sistem");
                    stopSelf();
                }
            };
            projection.registerCallback(projectionCallback, new Handler(Looper.getMainLooper()));

            DisplayMetrics dm = new DisplayMetrics();
            Display display = ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
            display.getRealMetrics(dm);
            int w = dm.widthPixels, h = dm.heightPixels, dpi = dm.densityDpi;

            frameThread = new android.os.HandlerThread("chess-agent-frames");
            frameThread.start();

            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);

            // Urutan & parameter sama dengan implementasi referensi:
            // ImageReader(RGBA_8888, 2) → createVirtualDisplay("screencap", ..., flag 16) → listener.
            virtualDisplay = projection.createVirtualDisplay("screencap", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
            reader.setOnImageAvailableListener(imgReader -> {
                long now = System.currentTimeMillis();
                if (now - lastTs < INTERVAL_MS) return;
                Image image = imgReader.acquireLatestImage();
                if (image == null) return;
                lastTs = now;
                if (useAccessibilityCapture) { image.close(); return; }
                mediaProjectionFrames = true;
                lastFrameTs = now;
                try {
                    Image.Plane plane = image.getPlanes()[0];
                    java.nio.ByteBuffer buf = plane.getBuffer();
                    int stride = plane.getRowStride();
                    byte[] src = new byte[buf.remaining()];
                    buf.get(src);
                    int rowBytes = w * 4;
                    byte[] packed = new byte[rowBytes * h];
                    for (int y = 0; y < h; y++) {
                        System.arraycopy(src, y * stride, packed, y * rowBytes, rowBytes);
                    }
                    Mat rgba = new Mat(h, w, CvType.CV_8UC4);
                    rgba.put(0, 0, packed);
                    try {
                        // Preview dulu: seluruh klasifikasi agen memakai piksel
                        // yang SAMA PERSIS dengan yang di-upload ke STB.
                        if (lastFrame == null || now - lastFrameTs() > 1000) {
                            updatePreview(rgba, w, h);
                        }
                        AgentController.onFrame(rgba, w, h);
                    } finally {
                        rgba.release();
                    }
                } catch (Throwable t) {
                    AgentController.status("Frame error: " + t.getMessage());
                } finally {
                    image.close();
                }
            }, new Handler(frameThread.getLooper()));
            AgentController.status("Tangkap layar aktif (" + w + "x" + h + ")");
        } catch (Throwable t) {
            Log.e("ChessAgent", "Gagal memulai tangkap layar", t);
            AgentController.status("Tangkap layar gagal: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /** Terima frame dari AccessibilityService.takeScreenshot (seluruh layar, lintas app). */
    public static void onScreenshotFrame(Bitmap bmp) {
        if (bmp == null) return;
        useAccessibilityCapture = true;
        lastFrameTs = System.currentTimeMillis();
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (!a11ySourceReported) {
            a11ySourceReported = true;
            AgentController.status("Sumber frame: Accessibility.takeScreenshot (" + w + "x" + h + ")");
        }
        try {
            // Bitmap dari HardwareBuffer bisa punya layout/step tak biasa: selalu salin
            // ke ARGB_8888 CPU sebelum membaca piksel.
            Bitmap argb = bmp.copy(Bitmap.Config.ARGB_8888, false);
            if (argb == null || argb.getWidth() != w || argb.getHeight() != h) {
                AgentController.status("Frame aksesibilitas error: salinan bitmap gagal");
                return;
            }
            int[] px = new int[w * h];
            argb.getPixels(px, 0, w, 0, 0, w, h);
            byte[] rgba = new byte[w * h * 4];
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                rgba[i * 4]     = (byte) ((p >> 16) & 0xff);
                rgba[i * 4 + 1] = (byte) ((p >> 8) & 0xff);
                rgba[i * 4 + 2] = (byte) (p & 0xff);
                rgba[i * 4 + 3] = (byte) ((p >> 24) & 0xff);
            }
            Mat mat = new Mat(h, w, CvType.CV_8UC4);
            try {
                mat.put(0, 0, rgba);
                // Preview dulu agar agen mengklasifikasikan byte JPEG yang sama
                // persis dengan last_frame.jpg yang dibaca STB (bukan Mat mentah
                // dari HardwareBuffer yang kanal R/B-nya terbalik).
                updatePreview(mat, w, h);
                AgentController.onFrame(mat, w, h);
            } finally {
                mat.release();
            }
        } catch (Throwable t) {
            StackTraceElement[] st = t.getStackTrace();
            String where = st.length > 0 ? st[0].toString() : "?";
            AgentController.status("Frame aksesibilitas error: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage() + " @ " + where);
        }
    }

    /** Fallback a11y dipakai bila MediaProjection belum pernah kirim frame ATAU sudah mandek >2,5 dtk. */
    public static boolean shouldUseAccessibilityCapture() {
        long age = lastFrameAgeMs();
        return useAccessibilityCapture || !mediaProjectionFrames || (age >= 0 && age > 2500);
    }

    /** Sumber frame aktif untuk diagnostik deterministik. */
    public static String captureSource() {
        if (useAccessibilityCapture) return "a11y";
        return mediaProjectionFrames ? "mediaProjection" : "none";
    }

    public static void resetCaptureSource() {
        useAccessibilityCapture = false;
        a11ySourceReported = false;
        mediaProjectionFrames = false;
        lastFrameTs = 0;
    }

    private static volatile long previewTs = 0;
    private static long lastFrameTs() { return previewTs; }

    public static void requestFreshPreview() { previewTs = 0; }

    private static void updatePreview(Mat rgba, int w, int h) {
        previewTs = System.currentTimeMillis();
        try {
            // Downscale agar memori Preview tetap ringan (max ~900 px)
            float scale = Math.min(1f, 900f / Math.max(w, h));
            int tw = Math.max(1, (int) (w * scale));
            int th = Math.max(1, (int) (h * scale));
            byte[] argb = new byte[tw * th * 4];
            // OpenCV Mat = RGBA; Bitmap ARGB_8888 (little-endian) = [B,G,R,A]
            Mat small = new Mat();
            org.opencv.imgproc.Imgproc.resize(rgba, small, new org.opencv.core.Size(tw, th));
            byte[] raw = new byte[tw * th * 4];
            small.get(0, 0, raw);
            for (int i = 0; i < raw.length; i += 4) {
                argb[i]     = raw[i + 2]; // B
                argb[i + 1] = raw[i + 1]; // G
                argb[i + 2] = raw[i];     // R
                argb[i + 3] = raw[i + 3]; // A
            }
            small.release();
            Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(argb)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN));
            lastFrameFullW = w;
            lastFrameFullH = h;
            lastFrame = bmp;
            previewSeq++;
        } catch (Throwable ignored) { }
    }

    private Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle(getString(R.string.notif_title))
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        try {
            if (virtualDisplay != null) virtualDisplay.release();
            if (reader != null) reader.close();
            if (projection != null) {
                if (projectionCallback != null) projection.unregisterCallback(projectionCallback);
                projection.stop();
            }
            if (frameThread != null) frameThread.quitSafely();
        } catch (Throwable t) {
            Log.w("ChessAgent", "Error saat menghentikan tangkap layar", t);
        }
        virtualDisplay = null; reader = null; projection = null; projectionCallback = null; frameThread = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
