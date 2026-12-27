package com.fajar.chessagent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

/** Eksekutor input (tap/drag) + sumber frame layar penuh lewat aksesibilitas, tanpa root. */
public final class AgentAccessibilityService extends AccessibilityService {
    private static volatile AgentAccessibilityService instance;
    private static volatile HandlerThread shotThread;
    private static volatile Handler shotHandler;
    private static volatile long lastFailLog = 0;
    private static final Runnable shotTask = new Runnable() {
        @Override public void run() {
            AgentAccessibilityService s = instance;
            if (s != null && AgentController.isRunning()) s.takeFrame();
            Handler h = shotHandler;
            if (h != null) h.postDelayed(this, 1100); // Android membatasi ~1 screenshot/detik
        }
    };

    public static boolean isEnabled() {
        return instance != null;
    }

    public static synchronized void startCaptureLoop() {
        if (shotThread != null) return;
        shotThread = new HandlerThread("chess-a11y-screenshots");
        shotThread.start();
        shotHandler = new Handler(shotThread.getLooper());
        shotHandler.post(shotTask);
    }

    public static synchronized void stopCaptureLoop() {
        Handler h = shotHandler;
        if (h != null) h.removeCallbacksAndMessages(null);
        shotHandler = null;
        if (shotThread != null) {
            shotThread.quitSafely();
            shotThread = null;
        }
    }

    private void takeFrame() {
        if (!ScreenCaptureService.shouldUseAccessibilityCapture()) return;
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                takeScreenshot(android.view.Display.DEFAULT_DISPLAY,
                        r -> shotHandler.post(r), new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult result) {
                        try {
                            android.hardware.HardwareBuffer buf = result.getHardwareBuffer();
                            Bitmap hw = Bitmap.wrapHardwareBuffer(buf, result.getColorSpace());
                            if (hw != null) {
                                ScreenCaptureService.onScreenshotFrame(hw);
                                hw.recycle();
                            }
                            buf.close();
                        } catch (Throwable t) {
                            logShotError("wrap: " + t.getMessage());
                        }
                    }
                    @Override public void onFailure(int errorCode) {
                        logShotError("error " + errorCode);
                    }
                });
            } else {
                // API 26-33: metode lama takeScreenshot() (tidak ada di stub compileSdk 34)
                java.lang.reflect.Method m = AccessibilityService.class.getMethod("takeScreenshot");
                Bitmap bmp = (Bitmap) m.invoke(this);
                if (bmp != null) ScreenCaptureService.onScreenshotFrame(bmp);
                else logShotError("null (API<34)");
            }
        } catch (Throwable t) {
            logShotError(t.getMessage());
        }
    }

    private static void logShotError(String msg) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastFailLog > 5000) {
            lastFailLog = now;
            AgentController.status("Aksesibilitas screenshot gagal: " + msg);
        }
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        startCaptureLoop();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        instance = null;
        stopCaptureLoop();
        super.onDestroy();
    }

    /**
     * Drag yang meniru jari manusia: tekan-tahan di bidak → geser ke tujuan → tahan sebentar
     * lalu lepas. Banyak app catur menolak StrokeDescription satu segar yang langsung bergerak
     * (bidak sempat ikut lalu balik saat lepas).
     */
    public static boolean performDrag(float x1, float y1, float x2, float y2) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        Path hold = new Path();
        hold.moveTo(x1, y1);
        hold.lineTo(x1 + 0.5f, y1 + 0.5f);
        GestureDescription.StrokeDescription first =
                new GestureDescription.StrokeDescription(hold, 0, 180);
        Path move = new Path();
        move.moveTo(x1, y1);
        move.lineTo(x2, y2);
        GestureDescription.StrokeDescription second = first.continueStroke(move, 0, 360, false);
        Path end = new Path();
        end.moveTo(x2, y2);
        end.lineTo(x2 + 0.5f, y2 + 0.5f);
        GestureDescription.StrokeDescription last = second.continueStroke(end, 0, 120, true);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(first).build();
        return s.dispatchGesture(gesture, null, null);
    }

    public static boolean performTap(float x, float y) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 60);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        return s.dispatchGesture(gesture, null, null);
    }
}
