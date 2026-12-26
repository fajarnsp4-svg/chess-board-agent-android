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

/** Tombol mengambang kecil (SYSTEM_ALERT_WINDOW) agar bisa kalibrasi/stop tanpa menutup app catur. */
public final class OverlayController {
    private static View view;

    private OverlayController() {}

    public static boolean show(Context ctx, Runnable onCalibrate, Runnable onStop) {
        hide();
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return false;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.argb(210, 20, 23, 28));
        box.setPadding(10, 10, 10, 10);

        Button cal = new Button(ctx);
        cal.setText("Kalibrasi");
        cal.setTextColor(Color.WHITE);
        cal.setBackgroundColor(Color.rgb(45, 95, 160));
        cal.setOnClickListener(v -> onCalibrate.run());
        box.addView(cal);

        Button stop = new Button(ctx);
        stop.setText("Stop agen");
        stop.setTextColor(Color.WHITE);
        stop.setBackgroundColor(Color.rgb(150, 55, 55));
        stop.setOnClickListener(v -> onStop.run());
        box.addView(stop);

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
            return false;
        }
    }

    public static void hide() {
        if (view == null) return;
        try {
            WindowManager wm = (WindowManager) view.getContext().getSystemService(Context.WINDOW_SERVICE);
            wm.removeView(view);
        } catch (Throwable ignored) { }
        view = null;
    }

    public static boolean isShown() { return view != null; }
}
