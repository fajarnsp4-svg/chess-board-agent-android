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
    private static volatile long lastStaleLog = 0;
    /** Paket window terakhir yang aktif; dipakai mempelajari app catur otomatis. */
    private static volatile String lastForegroundPkg = "";
    private static volatile boolean shotInFlight = false;
    private static volatile long shotInFlightSince = 0;
    /** Generasi screenshot: membedakan callback/watchdog shot lama dari yang baru. */
    private static volatile long shotSeq = 0;
    private static final long SHOT_TIMEOUT_MS = 2200;
    private static final Runnable shotTask = new Runnable() {
        @Override public void run() {
            Handler h = shotHandler;
            if (h == null) return;
            AgentAccessibilityService s = instance;
            if (s != null && AgentController.isRunning() && !shotInFlight) {
                long age = ScreenCaptureService.lastFrameAgeMs();
                long now = SystemClock.elapsedRealtime();
                if (age > 5000 && now - lastStaleLog > 12000) {
                    lastStaleLog = now;
                    AgentController.status("Frame layar mandek " + (age / 1000)
                            + " dtk; fallback aksesibilitas aktif");
                }
                final long seq = ++shotSeq;
                shotInFlight = true;
                shotInFlightSince = now;
                // Watchdog INDEPENDEN dijadwalkan di handler yang sama saat
                // screenshot dikirim. Watchdog lama ada di DALAM shotTask,
                // padahal shotTask baru dijadwalkan ulang oleh callback
                // takeScreenshot → bila callback mandek (OriginOS/Android 14
                // saat transisi UI / partai baru), watchdog tak pernah jalan
                // dan loop frame mengunci diri 40+ dtk atau selamanya.
                h.postDelayed(() -> {
                    if (seq != shotSeq || !shotInFlight) return;
                    shotInFlight = false;
                    shotSeq++; // batalkan callback terlambat dari shot ini
                    logShotError("callback mandek >2 dtk, loop diulang");
                    Handler hh = shotHandler;
                    if (hh != null) hh.postDelayed(shotTask, 300);
                }, SHOT_TIMEOUT_MS);
                s.takeFrame(() -> {
                    if (seq != shotSeq) return; // sudah di-timeout; watchdog yang lanjutkan loop
                    shotInFlight = false;
                    Handler hh = shotHandler;
                    if (hh != null) hh.postDelayed(shotTask, 300);
                });
            } else if (!shotInFlight) {
                h.postDelayed(this, 300);
            }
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
        shotSeq++; // batalkan watchdog & callback shot yang masih menggantung
        shotInFlight = false;
        Handler h = shotHandler;
        if (h != null) h.removeCallbacksAndMessages(null);
        shotHandler = null;
        if (shotThread != null) {
            shotThread.quitSafely();
            shotThread = null;
        }
    }

    private void takeFrame(Runnable done) {
        if (!ScreenCaptureService.shouldUseAccessibilityCapture()) {
            done.run();
            return;
        }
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
                        } finally {
                            done.run();
                        }
                    }
                    @Override public void onFailure(int errorCode) {
                        logShotError("error " + errorCode);
                        done.run();
                    }
                });
            } else {
                // API 26-33: metode lama takeScreenshot() (tidak ada di stub compileSdk 34)
                try {
                    java.lang.reflect.Method m = AccessibilityService.class.getMethod("takeScreenshot");
                    Bitmap bmp = (Bitmap) m.invoke(this);
                    if (bmp != null) ScreenCaptureService.onScreenshotFrame(bmp);
                    else logShotError("null (API<34)");
                } finally {
                    done.run();
                }
            }
        } catch (Throwable t) {
            logShotError(t.getMessage());
            done.run();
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

    public static String lastForegroundPackage() { return lastForegroundPkg; }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = event.getPackageName();
        if (pkg != null && pkg.length() > 0) lastForegroundPkg = pkg.toString();
    }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        instance = null;
        stopCaptureLoop();
        super.onDestroy();
    }

    /**
     * Drag satu stroke utuh: touch-down tepat di tengah bidak, geser lurus
     * ke tengah petak tujuan, lalu lepas. Continuation stroke terpisah rawan gagal
     * (Android mewajibkan willContinue + dispatch terpisah), jadi satu Path kontinu
     * dengan durasi ~200ms (dari v1.0.61 yang terbuat dari source lama).
     */
    public static boolean performDrag(float x1, float y1, float x2, float y2) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        Path path = new Path();
        path.moveTo(x1, y1);
        // Sedikit gerakan mikro di awal agar app mendaftarkan drag (bukan tap),
        // lalu lurus ke tujuan.
        path.lineTo(x1 + (x2 - x1) * 0.03f, y1 + (y2 - y1) * 0.03f);
        path.lineTo(x2, y2);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 200);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        return s.dispatchGesture(gesture, null, null);
    }

    /** Fallback: ketuk bidak lalu ketuk petak tujuan (tap-to-move). */
    public static boolean performTapMove(float x1, float y1, float x2, float y2) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        boolean ok = performTap(x1, y1);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                () -> performTap(x2, y2), 260);
        return ok;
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
