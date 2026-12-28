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

/** Tombol mengambang Start/Stop + tombol tutup "×" (SYSTEM_ALERT_WINDOW).
 *  Auto-kalibrasi sudah sepaket dengan Start, sehingga cukup satu tombol aksi.
 *  "×" menyembunyikan overlay dan menyimpan keputusan user: tidak muncul lagi
 *  saat onResume / Start agen sampai diaktifkan kembali dari MainActivity. */
public final class OverlayController {
    private static View view;
    private static Context appCtx;
    private static java.util.function.Consumer<Context> onToggleStored;
    private static Button toggleBtn;

    private OverlayController() {}

    public static boolean show(Context ctx, java.util.function.Consumer<Context> onToggle) {
        return show(ctx, onToggle, false);
    }

    /** force=true dipakai saat user baru saja mengaktifkan kembali centang overlay. */
    public static boolean show(Context ctx, java.util.function.Consumer<Context> onToggle, boolean force) {
        appCtx = ctx.getApplicationContext();
        onToggleStored = onToggle;
        return showInternal(force);
    }

    public static void showStored() {
        if (appCtx == null || onToggleStored == null) return;
        showInternal(false);
    }

    private static boolean showInternal(boolean force) {
        hide();
        final Context ctx = appCtx;
        if (ctx == null) return false;
        if (!force && !AgentSettings.overlayVisible(ctx)) return false;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return false;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setBackgroundColor(Color.argb(210, 20, 23, 28));
        box.setPadding(6, 6, 6, 6);

        float density = ctx.getResources().getDisplayMetrics().density;
        int pad = Math.round(8 * density);

        toggleBtn = new Button(ctx);
        toggleBtn.setPadding(pad, pad / 2, pad, pad / 2);
        toggleBtn.setOnClickListener(v -> {
            if (onToggleStored != null) onToggleStored.accept(ctx);
        });

        Button closeBtn = new Button(ctx);
        closeBtn.setText("×");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setBackgroundColor(Color.rgb(70, 75, 85));
        closeBtn.setPadding(pad, pad / 2, pad, pad / 2);
        closeBtn.setOnClickListener(v -> hideByUser());

        box.addView(toggleBtn);
        box.addView(closeBtn);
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

    /** Tutup dari tombol "×": sembunyikan permanen sampai user aktifkan lagi. */
    public static void hideByUser() {
        if (appCtx != null) AgentSettings.setOverlayVisible(appCtx, false);
        hide();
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
