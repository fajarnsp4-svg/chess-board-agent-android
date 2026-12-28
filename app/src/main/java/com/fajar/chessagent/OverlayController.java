package com.fajar.chessagent;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;

/** Tombol mengambang Start/Stop (SYSTEM_ALERT_WINDOW): auto-kalibrasi sudah
 *  sepaket dengan Start, sehingga cukup satu tombol. Overlay TIDAK pernah
 *  hilang saat di-stop agar tetap bisa dikontrol kembali. */
public final class OverlayController {
    private static View view;
    private static Context appCtx;
    private static java.util.function.Consumer<Context> onToggleStored;
    private static Button toggleBtn;

    private OverlayController() {}

    public static boolean show(Context ctx, java.util.function.Consumer<Context> onToggle) {
        appCtx = ctx.getApplicationContext();
        onToggleStored = onToggle;
        return showInternal();
    }

    public static void showStored() {
        if (appCtx == null || onToggleStored == null) return;
        showInternal();
    }

    private static boolean showInternal() {
        hide();
        final Context ctx = appCtx;
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return false;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.argb(210, 20, 23, 28));
        box.setPadding(10, 10, 10, 10);

        toggleBtn = new Button(ctx);
        toggleBtn.setOnClickListener(v -> {
            if (onToggleStored != null) onToggleStored.accept(ctx);
        });
        box.addView(toggleBtn);
        refresh();

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.x = 12; lp.y = 90;
        try {
            wm.addView(box, lp);
            view = box;
            return true;
        } catch (Throwable t) {
            toggleBtn = null;
            return false;
        }
    }

    /** Perbarui label tombol Start/Stop mengikuti status agen (tanpa hide/show overlay). */
    public static void refresh() {
        Button b = toggleBtn;
        if (b == null) return;
        boolean running = AgentController.isRunning();
        b.setText(running ? "Stop agen" : "Start agen");
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.rgb(running ? 150 : 45, running ? 55 : 95, running ? 55 : 160));
    }

    public static void hide() {
        if (view == null) return;
        try {
            WindowManager wm = (WindowManager) view.getContext().getSystemService(Context.WINDOW_SERVICE);
            wm.removeView(view);
        } catch (Throwable ignored) { }
        view = null;
        toggleBtn = null;
    }

    public static boolean isShown() { return view != null; }
}
