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
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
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

    private MediaProjection projection;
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
        startForeground(1001, notification());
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
            stopSelf();
            return START_NOT_STICKY;
        }
        DisplayMetrics dm = new DisplayMetrics();
        Display display = ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        display.getRealMetrics(dm);
        int w = dm.widthPixels, h = dm.heightPixels, dpi = dm.densityDpi;

        frameThread = new android.os.HandlerThread("chess-agent-frames");
        frameThread.start();

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(imgReader -> {
            long now = System.currentTimeMillis();
            if (now - lastTs < INTERVAL_MS) return;
            Image image = imgReader.acquireLatestImage();
            if (image == null) return;
            lastTs = now;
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
                    AgentController.onFrame(rgba, w, h);
                    if (lastFrame == null || now - lastFrameTs() > 1000) {
                        updatePreview(rgba, w, h);
                    }
                } finally {
                    rgba.release();
                }
            } catch (Throwable t) {
                AgentController.status("Frame error: " + t.getMessage());
            } finally {
                image.close();
            }
        }, new android.os.Handler(frameThread.getLooper()));

        virtualDisplay = projection.createVirtualDisplay("ChessAgentCapture", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        AgentController.status("Tangkap layar aktif (" + w + "x" + h + ")");
        return START_NOT_STICKY;
    }

    private static volatile long previewTs = 0;
    private static long lastFrameTs() { return previewTs; }

    private static void updatePreview(Mat rgba, int w, int h) {
        previewTs = System.currentTimeMillis();
        try {
            // Downscale agar memori Preview tetap ringan (max ~900 px)
            float scale = Math.min(1f, 900f / Math.max(w, h));
            int tw = Math.max(1, (int) (w * scale));
            int th = Math.max(1, (int) (h * scale));
            byte[] argb = new byte[tw * th * 4];
            // Konversi RGBA -> ARGB untuk Bitmap
            Mat small = new Mat();
            org.opencv.imgproc.Imgproc.resize(rgba, small, new org.opencv.core.Size(tw, th));
            byte[] raw = new byte[tw * th * 4];
            small.get(0, 0, raw);
            for (int i = 0; i < raw.length; i += 4) {
                argb[i] = raw[i + 3];
                argb[i + 1] = raw[i];
                argb[i + 2] = raw[i + 1];
                argb[i + 3] = raw[i + 2];
            }
            small.release();
            Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(argb)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN));
            lastFrame = bmp;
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
        if (virtualDisplay != null) virtualDisplay.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (frameThread != null) frameThread.quitSafely();
        virtualDisplay = null; reader = null; projection = null; frameThread = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
