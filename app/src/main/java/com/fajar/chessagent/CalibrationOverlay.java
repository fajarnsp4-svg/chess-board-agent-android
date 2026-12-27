package com.fajar.chessagent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

/** Kalibrasi 4 sudut sebagai overlay (tanpa pindah Activity, jadi papan tetap konteksnya aman). */
public final class CalibrationOverlay {
    private static final String[] LABEL = {"TL (kiri-atas)", "TR (kanan-atas)", "BR (kanan-bawah)", "BL (kiri-bawah)"};
    private static View rootView;

    private CalibrationOverlay() {}

    public static void show(Context ctx) {
        hide();
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return;
        Bitmap frame = ScreenCaptureService.frozenFrame != null
                ? ScreenCaptureService.frozenFrame : ScreenCaptureService.lastFrame;
        if (frame == null) {
            Toast.makeText(ctx, "Belum ada frame. Aktifkan tangkap layar dulu.", Toast.LENGTH_LONG).show();
            return;
        }
        final Bitmap bmp = frame;
        final float[] taps = new float[8];
        final int[] tapCount = {0};

        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.argb(235, 20, 23, 28));
        root.setPadding(12, 24, 12, 12);

        TextView hint = new TextView(ctx);
        hint.setTextColor(Color.WHITE);
        hint.setPadding(8, 6, 8, 6);
        root.addView(hint);

        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float[] geom = new float[3]; // scale, offX, offY
        View calView = new View(ctx) {
            @Override protected void onDraw(Canvas canvas) {
                float s = Math.min((float) getWidth() / bmp.getWidth(), (float) getHeight() / bmp.getHeight());
                geom[0] = s;
                geom[1] = (getWidth() - bmp.getWidth() * s) / 2f;
                geom[2] = (getHeight() - bmp.getHeight() * s) / 2f;
                canvas.drawColor(Color.BLACK);
                canvas.save();
                canvas.translate(geom[1], geom[2]);
                canvas.scale(s, s);
                canvas.drawBitmap(bmp, 0, 0, null);
                canvas.restore();
                for (int i = 0; i < tapCount[0]; i++) {
                    float x = geom[1] + taps[i * 2] * s;
                    float y = geom[2] + taps[i * 2 + 1] * s;
                    paint.setColor(Color.RED); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(4);
                    canvas.drawCircle(x, y, 18, paint);
                    paint.setStyle(Paint.Style.FILL); paint.setColor(Color.YELLOW); paint.setTextSize(24);
                    canvas.drawText(String.valueOf(i + 1), x + 18, y - 12, paint);
                }
            }
            @Override public boolean onTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && tapCount[0] < 4) {
                    float sx = (ev.getX() - geom[1]) / geom[0];
                    float sy = (ev.getY() - geom[2]) / geom[0];
                    taps[tapCount[0] * 2] = Math.max(0, Math.min(bmp.getWidth(), sx));
                    taps[tapCount[0] * 2 + 1] = Math.max(0, Math.min(bmp.getHeight(), sy));
                    tapCount[0]++;
                    updateHint(hint, tapCount[0]);
                    invalidate();
                    return true;
                }
                return true;
            }
        };
        root.addView(calView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView fenLabel = new TextView(ctx);
        fenLabel.setText("FEN posisi yang terlihat di papan:");
        fenLabel.setTextColor(Color.rgb(210, 220, 235));
        fenLabel.setPadding(8, 6, 8, 2);
        root.addView(fenLabel);

        EditText fenEdit = new EditText(ctx);
        fenEdit.setText(AgentSettings.initialFen(ctx));
        fenEdit.setTextColor(Color.WHITE);
        fenEdit.setSingleLine(true);
        root.addView(fenEdit);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button auto = new Button(ctx); auto.setText("Auto-detect");
        Button reset = new Button(ctx); reset.setText("Ulangi tap");
        Button refreeze = new Button(ctx); refreeze.setText("Ambil frame baru");
        Button cancel = new Button(ctx); cancel.setText("Batal");
        row.addView(auto, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(reset, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(refreeze, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(cancel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);

        Button save = new Button(ctx);
        save.setText("Simpan & latih template");
        root.addView(save);

        auto.setOnClickListener(v -> {
            Mat m = bitmapToRgba(bmp);
            try {
                float[] q = BoardDetector.findBoardCorners(m);
                if (q == null) {
                    Toast.makeText(ctx, "Sudut papan tak terdeteksi; tap manual", Toast.LENGTH_LONG).show();
                    return;
                }
                float sx = (float) bmp.getWidth() / Math.max(1, ScreenCaptureService.frozenFrameFullW > 0
                        ? ScreenCaptureService.frozenFrameFullW : ScreenCaptureService.lastFrameFullW);
                float sy = (float) bmp.getHeight() / Math.max(1, ScreenCaptureService.frozenFrameFullH > 0
                        ? ScreenCaptureService.frozenFrameFullH : ScreenCaptureService.lastFrameFullH);
                for (int i = 0; i < 8; i += 2) { taps[i] = q[i] * sx; taps[i + 1] = q[i + 1] * sy; }
                tapCount[0] = 4;
                updateHint(hint, 4);
                calView.invalidate();
                Toast.makeText(ctx, "4 sudut terdeteksi — cek lalu Simpan", Toast.LENGTH_SHORT).show();
            } finally { m.release(); }
        });
        reset.setOnClickListener(v -> { tapCount[0] = 0; updateHint(hint, 0); calView.invalidate(); });
        refreeze.setOnClickListener(v -> {
            hide();
            Toast.makeText(ctx, "Buka app catur — ambil frame baru dalam 3 detik…", Toast.LENGTH_LONG).show();
            ScreenCaptureService.requestFreshPreview();
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                ScreenCaptureService.frozenFrame = ScreenCaptureService.lastFrame;
                ScreenCaptureService.frozenFrameFullW = ScreenCaptureService.lastFrameFullW;
                ScreenCaptureService.frozenFrameFullH = ScreenCaptureService.lastFrameFullH;
                CalibrationOverlay.show(ctx);
            }, 3000);
        });
        cancel.setOnClickListener(v -> { hide(); OverlayController.showStored(); });

        save.setOnClickListener(v -> {
            if (tapCount[0] < 4) {
                Toast.makeText(ctx, "Tap ke-4 sudut dulu", Toast.LENGTH_SHORT).show();
                return;
            }
            AgentSettings.setScreenCorners(ctx, taps, bmp.getWidth(), bmp.getHeight());
            String fen = fenEdit.getText().toString().trim();
            if (fen.isEmpty()) fen = ChessRules.start().toFen();
            AgentSettings.setInitialFen(ctx, fen);
            Mat m = bitmapToRgba(bmp);
            try {
                boolean ok = AgentController.calibrate(ctx, m, bmp.getWidth(), bmp.getHeight(), fen);
                Toast.makeText(ctx, ok ? "Kalibrasi berhasil" : "Kalibrasi gagal (cek FEN)", Toast.LENGTH_SHORT).show();
                if (ok) {
                    hide();
                    // tampilkan kembali overlay kontrol
                    OverlayController.showStored();
                }
            } finally { m.release(); }
        });

        updateHint(hint, 0);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        try {
            wm.addView(root, lp);
            rootView = root;
        } catch (Throwable t) {
            Toast.makeText(ctx, "Gagal buka overlay kalibrasi: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    public static void hide() {
        if (rootView == null) return;
        try {
            WindowManager wm = (WindowManager) rootView.getContext().getSystemService(Context.WINDOW_SERVICE);
            wm.removeView(rootView);
        } catch (Throwable ignored) { }
        rootView = null;
    }

    private static void updateHint(TextView hint, int tapCount) {
        hint.setText(tapCount < 4
                ? "Tap " + (tapCount + 1) + "/4: " + LABEL[tapCount] + "  (frame papan yang dibekukan)"
                : "4 sudut terkumpul. Cek lingkaran merah, lalu 'Simpan & latih template'.");
    }

    private static Mat bitmapToRgba(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        byte[] rgba = new byte[w * h * 4];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            rgba[i * 4] = (byte) ((p >> 16) & 0xff);
            rgba[i * 4 + 1] = (byte) ((p >> 8) & 0xff);
            rgba[i * 4 + 2] = (byte) (p & 0xff);
            rgba[i * 4 + 3] = (byte) ((p >> 24) & 0xff);
        }
        Mat m = new Mat(h, w, CvType.CV_8UC4);
        m.put(0, 0, rgba);
        return m;
    }
}
