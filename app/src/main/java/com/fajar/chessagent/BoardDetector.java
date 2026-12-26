package com.fajar.chessagent;

import org.opencv.calib3d.Calib3d;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.opencv.core.TermCriteria;

import java.util.ArrayList;
import java.util.List;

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
        /** Rata-rata jarak leave-one-out saat belajar; kecil = FEN cocok dengan visual papan. */
        public float quality = 1f;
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
            float[][] feats = new float[64][];
            int[] idxOf = new int[64];
            for (int r = 0; r < 8; r++) {
                for (int c = 0; c < 8; c++) {
                    int sq = r * 8 + c;
                    int idx = protoIndex(start.board[sq], ((r + c) % 2) == 0);
                    float[] f = feature(warped, r, c);
                    feats[sq] = f;
                    idxOf[sq] = idx;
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
            // Leave-one-out: bila FEN salah, satu kelas berisi bidak berbeda → jarak naik.
            double err = 0;
            int n = 0;
            for (int sq = 0; sq < 64; sq++) {
                int idx = idxOf[sq];
                if (p.counts[idx] < 2) continue;
                float[] f = feats[sq];
                float[] other = new float[FEAT];
                int cnt = p.counts[idx];
                for (int j = 0; j < FEAT; j++) {
                    other[j] = (p.proto[idx][j] * cnt - f[j]) / (cnt - 1);
                }
                err += distance(f, other);
                n++;
            }
            p.quality = n > 0 ? (float) (err / n) : 1f;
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

    /**
     * Deteksi otomatis 4 sudut papan [TL,TR,BR,BL] dalam koordinat frame asli.
     * Strategi: 7x7 inner chessboard corners (OpenCV) + fallback kontur 4-sudut.
     * Mengembalikan null bila tidak ada kandidat yang meyakinkan.
     */
    public static float[] findBoardCorners(Mat rgba) {
        if (!init()) return null;
        int W = rgba.width(), H = rgba.height();
        float baseScale = Math.min(1f, 640f / Math.max(W, H));
        int bw = Math.max(128, (int) (W * baseScale));
        int bh = Math.max(128, (int) (H * baseScale));
        Mat small = new Mat();
        Imgproc.resize(rgba, small, new Size(bw, bh), 0, 0, Imgproc.INTER_AREA);
        Mat gray = new Mat();
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY);
        try {
            // 1) Chessboard 8x8 = 7x7 sudut dalam
            float[] subScales = {1f, 0.75f, 0.55f};
            for (float ss : subScales) {
                int gw = Math.max(96, (int) (bw * ss));
                int gh = Math.max(96, (int) (bh * ss));
                Mat g = new Mat();
                if (ss == 1f) g = gray;
                else Imgproc.resize(gray, g, new Size(gw, gh), 0, 0, Imgproc.INTER_AREA);
                try {
                    Mat otsu = new Mat();
                    Imgproc.threshold(g, otsu, 0, 255,
                            Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU);
                    Mat[] variants = {g, otsu};
                    int[] flagSets = ss == 1f
                            ? new int[]{
                                    Calib3d.CALIB_CB_ADAPTIVE_THRESH + Calib3d.CALIB_CB_NORMALIZE_IMAGE
                                            + Calib3d.CALIB_CB_FAST_CHECK,
                                    Calib3d.CALIB_CB_ADAPTIVE_THRESH + Calib3d.CALIB_CB_NORMALIZE_IMAGE}
                            : new int[]{
                                    Calib3d.CALIB_CB_ADAPTIVE_THRESH + Calib3d.CALIB_CB_NORMALIZE_IMAGE
                                            + Calib3d.CALIB_CB_FAST_CHECK};
                    float[] q = null;
                    for (Mat m : variants) {
                        for (int flags : flagSets) {
                            MatOfPoint2f corners = new MatOfPoint2f();
                            boolean found = Calib3d.findChessboardCorners(m, new Size(7, 7), corners, flags);
                            if (found) {
                                Imgproc.cornerSubPix(g, corners, new Size(3, 3), new Size(-1, -1),
                                        new TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER,
                                                30, 0.01));
                                Point[] pts = corners.toArray();
                                if (pts.length == 49) {
                                    // Ekstrapolasi satu petak keluar dari grid 7x7 sudut dalam
                                    float inv = 1f / (baseScale * ss);
                                    Point tl = pts[0], tr = pts[6], br = pts[48], bl = pts[42];
                                    double topDx = (tr.x - tl.x) / 6.0, topDy = (tr.y - tl.y) / 6.0;
                                    double botDx = (br.x - bl.x) / 6.0, botDy = (br.y - bl.y) / 6.0;
                                    double leftDx = (bl.x - tl.x) / 6.0, leftDy = (bl.y - tl.y) / 6.0;
                                    double rightDx = (br.x - tr.x) / 6.0, rightDy = (br.y - tr.y) / 6.0;
                                    q = new float[]{
                                            (float) ((tl.x - topDx - leftDx) * inv),
                                            (float) ((tl.y - topDy - leftDy) * inv),
                                            (float) ((tr.x + topDx - rightDx) * inv),
                                            (float) ((tr.y + topDy - rightDy) * inv),
                                            (float) ((br.x + botDx + rightDx) * inv),
                                            (float) ((br.y + botDy + rightDy) * inv),
                                            (float) ((bl.x - botDx + leftDx) * inv),
                                            (float) ((bl.y - botDy + leftDy) * inv)
                                    };
                                }
                            }
                            corners.release();
                            if (q != null && validQuad(q, W, H)) {
                                otsu.release();
                                return q;
                            }
                            q = null;
                        }
                    }
                    otsu.release();
                } finally {
                    if (g != gray) g.release();
                }
            }

            // 2) Fallback: kontur persegi terbesar (tepi papan / bidang papan)
            Mat blur = new Mat();
            Imgproc.GaussianBlur(gray, blur, new Size(3, 3), 0);
            Mat[] masks = new Mat[3];
            masks[0] = new Mat();
            Imgproc.Canny(blur, masks[0], 35, 110);
            Imgproc.dilate(masks[0], masks[0],
                    Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(3, 3)));
            masks[1] = new Mat();
            Imgproc.Canny(blur, masks[1], 25, 80);
            Imgproc.morphologyEx(masks[1], masks[1], Imgproc.MORPH_CLOSE,
                    Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(7, 7)));
            masks[2] = new Mat();
            Imgproc.adaptiveThreshold(gray, masks[2], 255,
                    Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY, 31, 10);
            Imgproc.morphologyEx(masks[2], masks[2], Imgproc.MORPH_GRADIENT,
                    Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(3, 3)));

            float[] best = null;
            double bestScore = 0;
            double minArea = 0.05 * bw * bh;
            for (Mat mask : masks) {
                List<MatOfPoint> contours = new ArrayList<>();
                Mat hier = new Mat();
                Imgproc.findContours(mask, contours, hier, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE);
                for (MatOfPoint c : contours) {
                    double area = Imgproc.contourArea(c);
                    if (area < minArea) continue;
                    MatOfPoint2f c2 = new MatOfPoint2f(c.toArray());
                    MatOfPoint2f approx = new MatOfPoint2f();
                    double peri = Core.arcLength(c2, true);
                    Imgproc.approxPolyDP(c2, approx, 0.03 * peri, true);
                    Point[] ap = approx.toArray();
                    c2.release(); approx.release();
                    if (ap.length != 4) continue;
                    MatOfPoint2f convex = new MatOfPoint2f(ap);
                    boolean isConv = Imgproc.isContourConvex(convex);
                    convex.release();
                    if (!isConv) continue;
                    float[] q = orderQuad(ap, 1f / baseScale);
                    if (!validQuad(q, W, H)) continue;
                    double score = quadArea(q) * squareness(q);
                    if (score > bestScore) { bestScore = score; best = q; }
                }
                hier.release();
                mask.release();
            }
            blur.release();
            return best;
        } finally {
            gray.release();
            small.release();
        }
    }

    /** Urutkan 4 titik ke [TL,TR,BR,BL] lalu skalakan ke koordinat frame asli. */
    private static float[] orderQuad(Point[] p, float scale) {
        int tl = 0, tr = 1, br = 2, bl = 3;
        for (int i = 1; i < 4; i++) {
            if (p[i].x + p[i].y < p[tl].x + p[tl].y) tl = i;
            if (p[i].x - p[i].y > p[tr].x - p[tr].y) tr = i;
            if (p[i].x + p[i].y > p[br].x + p[br].y) br = i;
            if (p[i].x - p[i].y < p[bl].x - p[bl].y) bl = i;
        }
        int[] order = {tl, tr, br, bl};
        float[] q = new float[8];
        for (int i = 0; i < 4; i++) {
            q[i * 2] = (float) p[order[i]].x * scale;
            q[i * 2 + 1] = (float) p[order[i]].y * scale;
        }
        return q;
    }

    private static double quadArea(float[] q) {
        double s = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            s += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1];
        }
        return Math.abs(s) * 0.5;
    }

    private static double squareness(float[] q) {
        double min = Double.MAX_VALUE, max = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            double dx = q[j * 2] - q[i * 2], dy = q[j * 2 + 1] - q[i * 2 + 1];
            double len = Math.hypot(dx, dy);
            min = Math.min(min, len); max = Math.max(max, len);
        }
        return max > 0 ? min / max : 0;
    }

    private static boolean validQuad(float[] q, int W, int H) {
        double area = quadArea(q);
        if (area < 0.04 * W * H || area > 0.98 * W * H) return false;
        if (squareness(q) < 0.55) return false;
        for (int i = 0; i < 8; i += 2) {
            if (q[i] < -0.05 * W || q[i] > 1.05 * W) return false;
            if (q[i + 1] < -0.05 * H || q[i + 1] > 1.05 * H) return false;
        }
        // Cek konveksitas (semua cross product bertanda sama)
        double sign = 0;
        for (int i = 0; i < 4; i++) {
            int a = i * 2, b = ((i + 1) % 4) * 2, c = ((i + 2) % 4) * 2;
            double cross = (q[b] - q[a]) * (q[c + 1] - q[b + 1])
                    - (q[b + 1] - q[a + 1]) * (q[c] - q[b]);
            if (Math.abs(cross) < 1e-6) continue;
            double s = Math.signum(cross);
            if (sign == 0) sign = s;
            else if (s != sign) return false;
        }
        return sign != 0;
    }
}
