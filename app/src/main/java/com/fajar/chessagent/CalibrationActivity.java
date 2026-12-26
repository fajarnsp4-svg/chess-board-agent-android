package com.fajar.chessagent;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

/** Kalibrasi 4 sudut papan pada frame langsung: TL, TR, BR, BL (urutan layar). */
public final class CalibrationActivity extends Activity {
    private static final String[] LABEL = {"TL (kiri-atas)", "TR (kanan-atas)", "BR (kanan-bawah)", "BL (kiri-bawah)"};
    private final float[] taps = new float[8];
    private int tapCount = 0;
    private volatile Bitmap bmp;
    private CalView calView;
    private TextView hint;
    private final Handler refresh = new Handler();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        bmp = ScreenCaptureService.lastFrame;
        if (bmp == null) {
            Toast.makeText(this, "Belum ada frame. Aktifkan tangkap layar dulu.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        OverlayController.hide();
        ScreenCaptureService.requestFreshPreview();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setPadding(12, 12, 12, 12);

        hint = new TextView(this);
        hint.setTextColor(Color.WHITE);
        hint.setBackgroundColor(Color.argb(190, 20, 23, 28));
        hint.setPadding(10, 8, 10, 8);
        root.addView(hint);

        calView = new CalView(this);
        root.addView(calView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView fenLabel = new TextView(this);
        fenLabel.setText("FEN posisi yang terlihat di papan (untuk mempelajari template bidak):");
        fenLabel.setTextColor(Color.rgb(210, 220, 235));
        fenLabel.setBackgroundColor(Color.argb(190, 20, 23, 28));
        fenLabel.setPadding(10, 6, 10, 2);
        root.addView(fenLabel);

        final EditText fenEdit = new EditText(this);
        fenEdit.setText(AgentSettings.initialFen(this));
        fenEdit.setTextColor(Color.WHITE);
        fenEdit.setBackgroundColor(Color.argb(210, 30, 34, 42));
        fenEdit.setSingleLine(true);
        root.addView(fenEdit);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button auto = new Button(this);
        auto.setText("Auto-detect sudut");
        auto.setOnClickListener(v -> autoDetect());
        Button reset = new Button(this);
        reset.setText("Ulangi tap");
        reset.setOnClickListener(v -> { tapCount = 0; updateHint(); calView.invalidate(); });
        row.addView(auto, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(reset, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);

        Button save = new Button(this);
        save.setText("Simpan & latih template");
        save.setOnClickListener(v -> {
            if (tapCount < 4) {
                Toast.makeText(this, "Tap ke-4 sudut dulu (atau tekan Auto-detect)", Toast.LENGTH_SHORT).show();
                return;
            }
            Bitmap frame = bmp;
            if (frame == null) return;
            AgentSettings.setScreenCorners(this, taps, frame.getWidth(), frame.getHeight());
            String fen = fenEdit.getText().toString().trim();
            if (fen.isEmpty()) fen = ChessRules.start().toFen();
            AgentSettings.setInitialFen(this, fen);
            Mat m = bitmapToRgba(frame);
            try {
                boolean ok = AgentController.calibrate(this, m, frame.getWidth(), frame.getHeight(), fen);
                Toast.makeText(this, ok ? "Kalibrasi berhasil" : "Kalibrasi gagal (cek FEN)", Toast.LENGTH_SHORT).show();
                if (ok) finish();
            } finally {
                m.release();
            }
        });
        root.addView(save);

        setContentView(root);
        updateHint();
        refresh.postDelayed(this::tick, 300);
    }

    @Override
    protected void onDestroy() {
        refresh.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void tick() {
        Bitmap fresh = ScreenCaptureService.lastFrame;
        if (fresh != null && (bmp == null || fresh.getWidth() == bmp.getWidth()
                && fresh.getHeight() == bmp.getHeight())) {
            bmp = fresh;
            calView.invalidate();
        }
        refresh.postDelayed(this::tick, 300);
    }

    private void autoDetect() {
        Bitmap frame = bmp;
        if (frame == null) return;
        Mat m = bitmapToRgba(frame);
        try {
            float[] q = BoardDetector.findBoardCorners(m);
            if (q == null) {
                Toast.makeText(this, "Sudut papan tak terdeteksi; tap 4 sudut manual", Toast.LENGTH_LONG).show();
                return;
            }
            float sx = (float) frame.getWidth() / Math.max(1, ScreenCaptureService.lastFrameFullW);
            float sy = (float) frame.getHeight() / Math.max(1, ScreenCaptureService.lastFrameFullH);
            for (int i = 0; i < 8; i += 2) {
                taps[i] = q[i] * sx;
                taps[i + 1] = q[i + 1] * sy;
            }
            tapCount = 4;
            updateHint();
            calView.invalidate();
            Toast.makeText(this, "4 sudut terdeteksi — cek lingkaran merah, lalu Simpan", Toast.LENGTH_LONG).show();
        } finally {
            m.release();
        }
    }

    private void updateHint() {
        hint.setText(tapCount < 4
                ? "Tap " + (tapCount + 1) + "/4: " + LABEL[tapCount]
                        + "  (papan catur harus terlihat di layar)"
                : "4 sudut terkumpul. Cek lingkaran merah, lalu tekan 'Simpan & latih template'.");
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

    private final class CalView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float scale = 1f, offX = 0f, offY = 0f;

        CalView(Context c) { super(c); }

        @Override
        protected void onDraw(Canvas canvas) {
            Bitmap frame = bmp;
            if (frame == null) return;
            float s = Math.min((float) getWidth() / frame.getWidth(),
                    (float) getHeight() / frame.getHeight());
            scale = s;
            offX = (getWidth() - frame.getWidth() * s) / 2f;
            offY = (getHeight() - frame.getHeight() * s) / 2f;
            paint.setColor(Color.BLACK);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            canvas.save();
            canvas.translate(offX, offY);
            canvas.scale(s, s);
            canvas.drawBitmap(frame, 0, 0, null);
            canvas.restore();

            for (int i = 0; i < tapCount; i++) {
                float x = offX + taps[i * 2] * s;
                float y = offY + taps[i * 2 + 1] * s;
                paint.setColor(Color.RED);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(4);
                canvas.drawCircle(x, y, 18, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.YELLOW);
                paint.setTextSize(24);
                canvas.drawText(String.valueOf(i + 1), x + 18, y - 12, paint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            Bitmap frame = bmp;
            if (frame == null) return super.onTouchEvent(ev);
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && tapCount < 4) {
                float sx = (ev.getX() - offX) / scale;
                float sy = (ev.getY() - offY) / scale;
                taps[tapCount * 2] = Math.max(0, Math.min(frame.getWidth(), sx));
                taps[tapCount * 2 + 1] = Math.max(0, Math.min(frame.getHeight(), sy));
                tapCount++;
                updateHint();
                invalidate();
                return true;
            }
            return super.onTouchEvent(ev);
        }
    }
}
