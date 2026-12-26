package com.fajar.chessagent;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Point;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/**
 * Deteksi papan & bidak adaptif-tema tanpa model latihan eksternal.
 *
 * Kalibrasi: dari frame posisi awal (FEN diketahui), pelajari 14 prototipe tampilan
 * (kosong terang, kosong gelap, 6 putih, 6 hitam) dari 64 petak. Deteksi berikutnya
 * mencocokkan tiap petak ke prototipe terdekat → papan 64 karakter + confidence.
 *
 * Urutan sudut `logicalCorners` = [a8, h8, h1, a1] (koordinat screenshot).
 */
public final class BoardDetector {
    public static final int CELL = 48;
    public static final int GRID = CELL * 8;
    public static final int FEAT = 12 * 12 + 3; // 144 grayscale + 3 warna/garis
    private static final String[] LABELS = {
        ".", ".", "P", "N", "B", "R", "Q", "K", "p", "n", "b", "r", "q", "k"
    };
    private static volatile boolean loaded = false;

    private BoardDetector() {}

    public static synchronized boolean init() {
        if (loaded) return true;
        try {
            System.loadLibrary("opencv_java4");
            loaded = true;
        } catch (UnsatisfiedLinkError ignored) {
            try {
                org.opencv.android.OpenCVLoader.initLocal();
                loaded = true;
            } catch (Throwable t) {
                loaded = false;
            }
        }
        return loaded;
    }

    public static final class Prototypes {
        public final float[][] proto = new float[14][FEAT];
        public final int[] counts = new int[14];
    }

    public static final class Observation {
        public final char[] board = new char[64];
        public final float confidence;
        public final float[] distances = new float[64];

        public Observation(char[] board, float confidence, float[] distances) {
            System.arraycopy(board, 0, this.board, 0, 64);
            this.confidence = confidence;
            System.arraycopy(distances, 0, this.distances, 0, 64);
        }

        /** Hanya penempatan bidak (8 baris FEN), tanpa giliran/hak rokade. */
        public String boardPlacement() {
            StringBuilder sb = new StringBuilder();
            for (int r = 0; r < 8; r++) {
                int empty = 0;
                for (int f = 0; f < 8; f++) {
                    char p = board[r * 8 + f];
                    if (p == ChessRules.EMPTY) empty++;
                    else {
                        if (empty > 0) { sb.append(empty); empty = 0; }
                        sb.append(p);
                    }
                }
                if (empty > 0) sb.append(empty);
                if (r < 7) sb.append('/');
            }
            return sb.toString();
        }
    }

    private static Mat warp(Mat rgba, float[] logicalCorners) {
        Mat src = new Mat(4, 1, CvType.CV_32F);
        src.put(0, 0, logicalCorners);
        Mat dst = new Mat(4, 1, CvType.CV_32F);
        dst.put(0, 0, new float[]{
            0, 0,
            GRID, 0,
            GRID, GRID,
            0, GRID
        });
        Mat h = Imgproc.getPerspectiveTransform(src, dst);
        Mat out = new Mat();
        Imgproc.warpPerspective(rgba, out, h, new Size(GRID, GRID), Imgproc.INTER_LINEAR);
        src.release(); dst.release(); h.release();
        return out;
    }

    /** Fitur satu petak: grayscale ternormalisasi terhadap warna latar petak itu. */
    private static float[] feature(Mat warped, int r, int c) {
        Mat cell = new Mat(warped, new Rect(c * CELL, r * CELL, CELL, CELL));
        Mat gray8 = new Mat();
        Imgproc.cvtColor(cell, gray8, Imgproc.COLOR_RGBA2GRAY);
        Mat gray = new Mat();
        gray8.convertTo(gray, CvType.CV_32F);

        // Latar = rata-rata pita tepi 3 px (mengabaikan bidak di tengah)
        double bg = 0;
        int n = 0;
        for (int y = 0; y < CELL; y++) {
            for (int x = 0; x < CELL; x++) {
                if (x < 3 || x >= CELL - 3 || y < 3 || y >= CELL - 3) {
                    bg += gray.get(y, x)[0]; n++;
                }
            }
        }
        bg /= Math.max(1, n);

        Mat norm = new Mat();
        Core.subtract(gray, new Scalar(bg), norm);
        Core.min(norm, new Scalar(140), norm);
        Core.max(norm, new Scalar(-70), norm);
        // Peta [-70,140] -> [0,1]
        Core.add(norm, new Scalar(70), norm);
        Core.multiply(norm, new Scalar(1.0 / 210.0), norm);

        Mat small = new Mat();
        Imgproc.resize(norm, small, new Size(12, 12), 0, 0, Imgproc.INTER_AREA);

        float[] f = new float[FEAT];
        int k = 0;
        for (int y = 0; y < 12; y++) {
            for (int x = 0; x < 12; x++) {
                f[k++] = (float) small.get(y, x)[0];
            }
        }
        // Fitur warna: selisih kanal terhadap nilai latar, + fraksi piksel gelap (outline)
        double dr = 0, dg = 0, dark = 0;
        int total = CELL * CELL;
        for (int y = 0; y < CELL; y++) {
            for (int x = 0; x < CELL; x++) {
                double[] bgra = cell.get(y, x);
                dr += bgra[0] - bgra[1]; // R-G
                dg += bgra[1] - bgra[2]; // G-B
                if (gray.get(y, x)[0] < bg - 38) dark++;
            }
        }
        f[k++] = (float) (dr / total / 255.0);
        f[k++] = (float) (dg / total / 255.0);
        f[k++] = (float) (dark / total);

        cell.release(); gray8.release(); gray.release(); norm.release(); small.release();
        return f;
    }

    private static int protoIndex(char p, boolean lightSquare) {
        if (p == ChessRules.EMPTY) return lightSquare ? 0 : 1;
        if (p >= 'A' && p <= 'Z') return " PNBRQK".indexOf(p);
        return 7 + " pnbrqk".indexOf(p);
    }

    /** Pelajari prototipe dari frame posisi awal yang FEN-nya diketahui. */
    public static Prototypes learn(Mat rgba, float[] logicalCorners, String initialFen) {
        if (!init()) throw new IllegalStateException("OpenCV gagal dimuat");
        ChessRules start = ChessRules.fromFen(initialFen);
        Prototypes p = new Prototypes();
        Mat warped = warp(rgba, logicalCorners);
        try {
            for (int r = 0; r < 8; r++) {
                for (int c = 0; c < 8; c++) {
                    int idx = protoIndex(start.board[r * 8 + c], ((r + c) % 2) == 0);
                    float[] f = feature(warped, r, c);
                    for (int j = 0; j < FEAT; j++) p.proto[idx][j] += f[j];
                    p.counts[idx]++;
                }
            }
            for (int i = 0; i < 14; i++) {
                int n = Math.max(1, p.counts[i]);
                for (int j = 0; j < FEAT; j++) p.proto[i][j] /= n;
            }
            // Fallback kalau ada prototipe tanpa contoh (mis. FEN tidak standar)
            for (int i = 0; i < 14; i++) {
                if (p.counts[i] == 0) System.arraycopy(p.proto[0], 0, p.proto[i], 0, FEAT);
            }
        } finally {
            warped.release();
        }
        return p;
    }

    private static float distance(float[] f, float[] proto) {
        double sum = 0;
        for (int i = 0; i < 144; i++) {
            double d = f[i] - proto[i];
            sum += d * d;
        }
        // Fitur warna berbobot lebih kecil
        for (int i = 144; i < FEAT; i++) {
            double d = f[i] - proto[i];
            sum += 0.05 * d * d;
        }
        return (float) (sum / 144.0);
    }

    public static Observation detect(Mat rgba, float[] logicalCorners, Prototypes p) {
        if (!init()) throw new IllegalStateException("OpenCV gagal dimuat");
        char[] board = new char[64];
        float[] dist = new float[64];
        double total = 0;
        Mat warped = warp(rgba, logicalCorners);
        try {
            for (int r = 0; r < 8; r++) {
                for (int c = 0; c < 8; c++) {
                    float[] f = feature(warped, r, c);
                    float best = Float.MAX_VALUE;
                    int bestIdx = 0;
                    for (int i = 0; i < 14; i++) {
                        float d = distance(f, p.proto[i]);
                        if (d < best) { best = d; bestIdx = i; }
                    }
                    String label = LABELS[bestIdx];
                    board[r * 8 + c] = label.equals(".") ? ChessRules.EMPTY : label.charAt(0);
                    dist[r * 8 + c] = best;
                    total += best;
                }
            }
        } finally {
            warped.release();
        }
        float avg = (float) (total / 64.0);
        float conf = Math.max(0f, Math.min(1f, 1f - avg / 0.12f));
        return new Observation(board, conf, dist);
    }
}
