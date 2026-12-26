package com.fajar.chessagent;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.opencv.core.CvType;
import org.opencv.core.Mat;

/** Kalibrasi 4 sudut papan pada frame beku: TL, TR, BR, BL (urutan layar). */
public final class CalibrationActivity extends Activity {
    private static final String[] LABEL = {"TL (kiri-atas)", "TR (kanan-atas)", "BR (kanan-bawah)", "BL (kiri-bawah)"};
    private final float[] taps = new float[8];
    private int tapCount = 0;
    private Bitmap bmp;
    private CalView calView;
    private TextView hint;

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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(20, 23, 28));
        root.setPadding(16, 16, 16, 16);

        hint = new TextView(this);
        hint.setTextColor(Color.WHITE);
        hint.setText("Tap 1/4: " + LABEL[0]);
        root.addView(hint);

        calView = new CalView(this);
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(calView, vp);

        TextView fenLabel = new TextView(this);
        fenLabel.setText("FEN posisi saat frame ini diambil (untuk mempelajari template bidak):");
        fenLabel.setTextColor(Color.rgb(200, 210, 225));
        fenLabel.setPadding(0, 10, 0, 4);
        root.addView(fenLabel);

        final EditText fenEdit = new EditText(this);
        fenEdit.setText(AgentSettings.initialFen(this));
        fenEdit.setTextColor(Color.WHITE);
        fenEdit.setSingleLine(true);
        root.addView(fenEdit);

        Button reset = new Button(this);
        reset.setText("Ulangi tap");
        reset.setOnClickListener(v -> { tapCount = 0; updateHint(); calView.invalidate(); });
        root.addView(reset);

        Button save = new Button(this);
        save.setText("Simpan & latih template");
        save.setOnClickListener(v -> {
            if (tapCount < 4) {
                Toast.makeText(this, "Tap ke-4 sudut dulu", Toast.LENGTH_SHORT).show();
                return;
            }
            AgentSettings.setScreenCorners(this, taps, bmp.getWidth(), bmp.getHeight());
            String fen = fenEdit.getText().toString().trim();
            if (fen.isEmpty()) fen = ChessRules.start().toFen();
            AgentSettings.setInitialFen(this, fen);
            Mat m = bitmapToRgba(bmp);
            try {
                boolean ok = AgentController.calibrate(this, m, bmp.getWidth(), bmp.getHeight(), fen);
                Toast.makeText(this, ok ? "Kalibrasi berhasil" : "Kalibrasi gagal", Toast.LENGTH_SHORT).show();
                if (ok) finish();
            } finally {
                m.release();
            }
        });
        root.addView(save);

        setContentView(root);
        updateHint();
    }

    private void updateHint() {
        hint.setText(tapCount < 4
                ? "Tap " + (tapCount + 1) + "/4: " + LABEL[tapCount]
                : "4 sudut terkumpul. Tekan 'Simpan & latih template'.");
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
            float s = Math.min((float) getWidth() / bmp.getWidth(), (float) getHeight() / bmp.getHeight());
            scale = s;
            offX = (getWidth() - bmp.getWidth() * s) / 2f;
            offY = (getHeight() - bmp.getHeight() * s) / 2f;
            paint.setColor(Color.BLACK);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            canvas.save();
            canvas.translate(offX, offY);
            canvas.scale(s, s);
            canvas.drawBitmap(bmp, 0, 0, null);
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
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && tapCount < 4) {
                float sx = (ev.getX() - offX) / scale;
                float sy = (ev.getY() - offY) / scale;
                taps[tapCount * 2] = Math.max(0, Math.min(bmp.getWidth(), sx));
                taps[tapCount * 2 + 1] = Math.max(0, Math.min(bmp.getHeight(), sy));
                tapCount++;
                updateHint();
                invalidate();
                return true;
            }
            return super.onTouchEvent(ev);
        }
    }
}
