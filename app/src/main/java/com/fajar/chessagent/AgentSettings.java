package com.fajar.chessagent;

import android.content.Context;
import android.content.SharedPreferences;

/** Konfigurasi kalibrasi yang dipersistensi di perangkat (tanpa root). */
public final class AgentSettings {
    /** Sama dengan batas downscale ScreenCaptureService.updatePreview: max edge 900 px. */
    public static final int CANON_MAX_EDGE = 900;
    private static final String PREF = "chess_agent_prefs";
    private static final String STB_URL = "stb_url";
    private static final String WHITE_BOTTOM = "white_bottom"; // true = putih di bawah, false = diputar 180°
    private static final String CORNERS = "corners"; // 8 float: TL,TR,BR,BL (koordinat screenshot)
    private static final String CAP_W = "cap_w";
    private static final String CAP_H = "cap_h";
    private static final String INITIAL_FEN = "initial_fen";
    private static final String CHESS_PKG = "chess_pkg"; // paket app catur pilihan user
    private static final String OVERLAY_VISIBLE = "overlay_visible"; // izin user menampilkan tombol overlay

    private AgentSettings() {}

    private static SharedPreferences p(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String stbUrl(Context ctx, String def) {
        return p(ctx).getString(STB_URL, def);
    }

    public static void setStbUrl(Context ctx, String url) {
        p(ctx).edit().putString(STB_URL, url).apply();
    }

    public static String chessPackage(Context ctx) {
        return p(ctx).getString(CHESS_PKG, "");
    }

    public static void setChessPackage(Context ctx, String pkg) {
        p(ctx).edit().putString(CHESS_PKG, pkg == null ? "" : pkg).apply();
    }

    /** Overlay Start/Stop bisa disembunyikan user; keputusan ini dipersistensi. */
    public static boolean overlayVisible(Context ctx) {
        return p(ctx).getBoolean(OVERLAY_VISIBLE, true);
    }

    public static void setOverlayVisible(Context ctx, boolean v) {
        p(ctx).edit().putBoolean(OVERLAY_VISIBLE, v).apply();
    }

    public static boolean whiteBottom(Context ctx) {
        return p(ctx).getBoolean(WHITE_BOTTOM, true);
    }

    public static void setWhiteBottom(Context ctx, boolean v) {
        p(ctx).edit().putBoolean(WHITE_BOTTOM, v).apply();
    }

    public static String initialFen(Context ctx) {
        return p(ctx).getString(INITIAL_FEN, ChessRules.start().toFen());
    }

    public static void setInitialFen(Context ctx, String fen) {
        p(ctx).edit().putString(INITIAL_FEN, fen).apply();
    }

    /**
     * Ukuran kanonik yang identik dengan preview yang di-upload ke STB
     * (ScreenCaptureService.updatePreview: max edge 900 px). Murni matematika.
     */
    public static int[] canonicalSize(int fullW, int fullH) {
        if (fullW <= 0 || fullH <= 0) return null;
        float scale = Math.min(1f, (float) CANON_MAX_EDGE / Math.max(fullW, fullH));
        return new int[]{ Math.max(1, (int) (fullW * scale)),
                          Math.max(1, (int) (fullH * scale)) };
    }

    /** Kalibrasi hanya sah bila disimpan dalam ruang kanonik yang sama dengan STB. */
    public static boolean hasCalibration(Context ctx) {
        int cw = captureWidth(ctx), ch = captureHeight(ctx);
        if (!p(ctx).contains(CORNERS) || cw <= 0 || ch <= 0) return false;
        int[] canon = canonicalSize(cw, ch);
        return canon != null && canon[0] == cw && canon[1] == ch;
    }

    /** Simpan 4 sudut layar [TL,TR,BR,BL] dan ukuran frame saat kalibrasi. */
    public static void setScreenCorners(Context ctx, float[] tlTrBrBl, int capW, int capH) {
        StringBuilder sb = new StringBuilder();
        for (float v : tlTrBrBl) {
            if (sb.length() > 0) sb.append(',');
            sb.append(v);
        }
        p(ctx).edit().putString(CORNERS, sb.toString()).putInt(CAP_W, capW).putInt(CAP_H, capH).apply();
    }

    public static float[] screenCorners(Context ctx) {
        String s = p(ctx).getString(CORNERS, "");
        if (s == null || s.isEmpty()) return null;
        String[] parts = s.split(",");
        if (parts.length != 8) return null;
        float[] out = new float[8];
        try {
            for (int i = 0; i < 8; i++) out[i] = Float.parseFloat(parts[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    public static int captureWidth(Context ctx) { return p(ctx).getInt(CAP_W, 0); }
    public static int captureHeight(Context ctx) { return p(ctx).getInt(CAP_H, 0); }

    /** Skala quad normalisasi [0..1] dari STB ke ukuran frame (w,h). Murni matematika. */
    public static float[] scaleNormalizedQuad(float[] nq, int w, int h) {
        if (nq == null || nq.length != 8) return null;
        float[] q = new float[8];
        for (int i = 0; i < 8; i += 2) {
            q[i] = nq[i] * w;
            q[i + 1] = nq[i + 1] * h;
        }
        for (float v : q) if (!Float.isFinite(v)) return null;
        return q;
    }

    /** Format quad layar ke string ter-normalisasi [0..1] untuk dilaporkan ke STB. */
    public static String normalizedQuadString(float[] screen, int cw, int ch) {
        if (screen == null || screen.length != 8 || cw <= 0 || ch <= 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i += 2) {
            if (sb.length() > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.US, "%.6f,%.6f",
                    screen[i] / cw, screen[i + 1] / ch));
        }
        return sb.toString();
    }

    /** Parse quad ter-normalisasi [0..1] dari STB; null bila invalid. Murni matematika. */
    public static float[] parseNormalizedQuad(String s) {
        if (s == null || s.isEmpty()) return null;
        String[] p = s.split(",");
        if (p.length != 8) return null;
        float[] q = new float[8];
        try {
            for (int i = 0; i < 8; i++) {
                q[i] = Float.parseFloat(p[i].trim());
                if (!Float.isFinite(q[i]) || q[i] < 0f || q[i] > 1f) return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return q;
    }

    /**
     * Konversi sudut [TL,TR,BR,BL] di layar ke urutan logis [a8,h8,h1,a1]
     * yang dipakai BoardDetector (baris 0 = rank 8, kolom 0 = file a).
     */
    public static float[] logicalCorners(float[] tlTrBrBl, boolean whiteBottom) {
        float[] out = new float[8];
        if (whiteBottom) {
            // layar TL=a8, TR=h8, BR=h1, BL=a1
            System.arraycopy(tlTrBrBl, 0, out, 0, 8);
        } else {
            // papan diputar 180°: a8=BR, h8=BL, h1=TL, a1=TR
            System.arraycopy(tlTrBrBl, 4, out, 0, 2); // a8 <- BR
            System.arraycopy(tlTrBrBl, 6, out, 2, 2); // h8 <- BL
            System.arraycopy(tlTrBrBl, 0, out, 4, 2); // h1 <- TL
            System.arraycopy(tlTrBrBl, 2, out, 6, 2); // a1 <- TR
        }
        return out;
    }

    /** Titik tengah petak dalam koordinat screenshot (berdasarkan kalibrasi). */
    public static float[] squareCenterInCapture(Context ctx, int sq, boolean whiteBottom) {
        float[] c = logicalCorners(screenCorners(ctx), whiteBottom);
        if (c == null) return null;
        // Bilinear pada 4 sudut logis: TL=a8(0), TR=h8(1), BR=h1(2), BL=a1(3)
        float u = (sq % 8 + 0.5f) / 8f;
        float v = (sq / 8 + 0.5f) / 8f;
        float topX = c[0] + (c[2] - c[0]) * u;
        float topY = c[1] + (c[3] - c[1]) * u;
        float botX = c[6] + (c[4] - c[6]) * u;
        float botY = c[7] + (c[5] - c[7]) * u;
        return new float[]{ topX + (botX - topX) * v, topY + (botY - topY) * v };
    }

    /** Titik tengah petak dalam koordinat gestur aksesibilitas (layar saat ini). */
    public static float[] squareCenterInDisplay(Context ctx, int sq, boolean whiteBottom) {
        float[] p = squareCenterInCapture(ctx, sq, whiteBottom);
        if (p == null) return null;
        int cw = captureWidth(ctx), ch = captureHeight(ctx);
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        ((android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE))
                .getDefaultDisplay().getRealMetrics(dm);
        if (cw <= 0 || ch <= 0) return p;
        return new float[]{ p[0] * dm.widthPixels / cw, p[1] * dm.heightPixels / ch };
    }
}
