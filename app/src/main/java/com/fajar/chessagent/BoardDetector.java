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
        Mat src = new Mat(4, 1, CvType.CV_32FC2);
        src.put(0, 0, logicalCorners);
        Mat dst = new Mat(4, 1, CvType.CV_32FC2);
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

    /**
     * Deteksi keberadaan & warna bidak per petak (3 kelas: '.' kosong, 'W' putih,
     * 'B' hitam) TANPA prototipe bentuk bidak. Latar tiap petak diestimasi dari
     * pita tepi 3 px, lalu fraksi piksel yang jauh lebih gelap/terang dari latar
     * menentukan kelasnya.
     *
     * Terukur pada frame iQOO nyata: 64/64 cocok dengan FEN otoritatif, termasuk
     * saat ada highlight langkah terakhir/toast. Indeks 0 = a8, 63 = h1.
     */
    /** Metrik mentah yang dipakai classifier: satu sumber untuk keputusan & diagnostik. */
    public static final class OccMetrics {
        public final char[] occ = new char[64];
        public final double[] dark = new double[64];
        public final double[] bright = new double[64];
        public final double[] bg = new double[64];
        /** Selisih kanal R (tengah - tepi) per petak, untuk konfirmasi warna & diagnostik. */
        public final double[] red = new double[64];
    }

    /**
     * Konfirmasi kanal R sebelum menyimpulkan bidak hitam dari kanal B.
     * Highlight hangat (kuning/merah/oranye pada petak skak atau last-move)
     * menekan kanal B hingga < -40 pada bidak PUTIH, tetapi kanal R justru
     * naik (deltaR >= +16 pada log & uji sintetis). Bidak hitam asli selalu
     * ber-deltaR < 0 (pion d6/e5/c7 -16/-17, raja e8 di highlight skak merah
     * -3), jadi `deltaR < 0` menolak false-'B' tanpa menolak bidak hitam.
     * DARK_B_OVERRIDE = -90 mengamankan bidak hitam sangat gelap bila highlight
     * merah kuat mendorong R ke >= 0, sementara bidak putih ber-highlight
     * tak pernah mencapai deltaB < -90 (maks -88 pada uji sintetis a=0,65).
     * Riwayat: -18 (v1.0.57) menolak pion d6, -12 (v1.0.58) menolak raja e8
     * di skak Bb5+ → v1.0.59 pakai R < 0 + override B < -90.
     * v1.0.62: highlight last-move hangat yang lembut membuat bidak hitam
     * ber-deltaR >= 0 dengan deltaB > -90 (banteng d8 fisik B=-79.8, R=+0.8
     * → 63/64 d8:W/B, STALL 10:13). Skor gabungan deltaB + 0.75*deltaR < -65
     * (-79.2) menerimanya sementara putih ber-highlight (-80 + 0.75*40 = -50)
     * tetap ditolak; identik dengan board_occ.py di STB.
     */
    public static final float DARK_R_CONFIRM = 0f;
    public static final float DARK_B_OVERRIDE = -90f;
    public static final float DARK_WARM_R_WEIGHT = 0.75f;
    public static final float DARK_WARM_SCORE = -65f;

    public static char[] occupancy(Mat rgba, float[] logicalCorners) {
        return occupancyMetrics(rgba, logicalCorners).occ;
    }

    /** Okupansi + metrik per petak dari frame, memakai classifier yang sama persis. */
    public static OccMetrics occupancyMetrics(Mat rgba, float[] logicalCorners) {
        if (!init()) throw new IllegalStateException("OpenCV gagal dimuat");
        Mat warped = warp(rgba, logicalCorners);
        try {
            return occupancyMetricsWarped(warped);
        } finally {
            warped.release();
        }
    }

    /** Okupansi dari citra yang sudah di-warp ke GRID x GRID (satu bulk read, tanpa JNI per piksel). */
    public static char[] occupancyWarped(Mat warped) {
        return occupancyMetricsWarped(warped).occ;
    }

    public static OccMetrics occupancyMetricsWarped(Mat warped) {
        Mat b8 = new Mat();
        Mat b = new Mat();
        Mat r8 = new Mat();
        Mat r = new Mat();
        Mat lap = new Mat();
        Mat lap32 = new Mat();
        try {
            // warped = RGBA: kanal 2 = B (kebal highlight cyan), kanal 0 = R
            // (konfirmasi agar highlight hangat tak mengubah Putih jadi Hitam).
            Core.extractChannel(warped, b8, 2);
            Core.extractChannel(warped, r8, 0);
            Imgproc.Laplacian(b8, lap, CvType.CV_64F);
            b8.convertTo(b, CvType.CV_32F);
            r8.convertTo(r, CvType.CV_32F);
            lap.convertTo(lap32, CvType.CV_32F);
            float[] bv = new float[GRID * GRID];
            float[] rv = new float[GRID * GRID];
            float[] lv = new float[GRID * GRID];
            b.get(0, 0, bv);
            r.get(0, 0, rv);
            lap32.get(0, 0, lv);
            return occFromBlue(bv, rv, lv);
        } finally {
            b8.release(); b.release(); r8.release(); r.release();
            lap.release(); lap32.release();
        }
    }

    /** Klasifikasi 3 kelas ('.'/'W'/'B') dari kanal B + Laplacian 32F GRID x GRID (tanpa R). */
    static OccMetrics occFromBlue(float[] b, float[] lap) {
        return occFromBlue(b, null, lap);
    }

    /** Klasifikasi 3 kelas dengan konfirmasi kanal R (r == null → mode warisan/unit-test). */
    static OccMetrics occFromBlue(float[] b, float[] r, float[] lap) {
        OccMetrics m = new OccMetrics();
        double cellArea = (double) CELL * CELL;
        for (int r0 = 0; r0 < 8; r0++) {
            for (int c = 0; c < 8; c++) {
                int base = (r0 * CELL) * GRID + c * CELL;
                double bg = 0, inner = 0, edge = 0;
                double bgR = 0, innerR = 0;
                int nBorder = 0, nInner = 0;
                for (int y = 0; y < CELL; y++) {
                    int row = base + y * GRID;
                    for (int x = 0; x < CELL; x++) {
                        int i = row + x;
                        edge += Math.abs(lap[i]);
                        if (x < 3 || x >= CELL - 3 || y < 3 || y >= CELL - 3) {
                            bg += b[i]; nBorder++;
                            if (r != null) bgR += r[i];
                        } else if (x >= 8 && x < CELL - 8 && y >= 8 && y < CELL - 8) {
                            inner += b[i]; nInner++;
                            if (r != null) innerR += r[i];
                        }
                    }
                }
                double delta = inner / Math.max(1, nInner) - bg / Math.max(1, nBorder);
                double deltaR = r == null ? 0 :
                        innerR / Math.max(1, nInner) - bgR / Math.max(1, nBorder);
                double edgeMean = edge / cellArea;
                int sq = r0 * 8 + c;
                m.bg[sq] = delta;
                m.red[sq] = deltaR;
                m.dark[sq] = edgeMean;
                m.bright[sq] = 0;
                // Sama persis dengan board_occ.occupancy di STB.
                // Ambang B -40 (bukan -45): bidak hitam di f8 pada orientasi
                // Putih bawah menghasilkan delta=-41, edge=22 → previously
                // salah kelas 'W' (63/64) dan mengunci whiteBottom lama sehingga
                // semua gestur Putih dikirim ke koordinat Hitam bawah.
                // Konfirmasi R (v1.0.59): deltaB < -40 + deltaR >= 0 berarti
                // kanal B ditekan highlight kuning/merah pada bidak PUTIH,
                // bukan bidak hitam → jangan salah kelas 'B'. Bidak hitam
                // sangat gelap (deltaB < -90, mis. raja e8 di skak Bb5+ dengan
                // B=-120/R=-3) tetap 'B' walau highlight merah menaikkan R.
                // v1.0.62: skor deltaB + 0.75*deltaR < -65 menangkap bidak hitam
                // di highlight last-move hangat (B=-79.8/R=+0.8 → -79.2) tanpa
                // menerima putih ber-highlight (B=-80/R=+40 → -50).
                boolean darkPiece = delta < -40
                        && (r == null || deltaR < DARK_R_CONFIRM
                            || delta < DARK_B_OVERRIDE
                            || delta + DARK_WARM_R_WEIGHT * deltaR < DARK_WARM_SCORE);
                m.occ[sq] = darkPiece ? 'B' : (edgeMean > 20 ? 'W' : '.');
            }
        }
        return m;
    }

    /** Kelas okupansi ('.'/'W'/'B') dari satu bidak ChessRules. */
    public static char occupancyOf(char piece) {
        if (piece == ChessRules.EMPTY) return '.';
        return ChessRules.isWhite(piece) ? 'W' : 'B';
    }

    /** Okupansi 64 petak yang diharapkan dari FEN/state. */
    public static char[] expectedOccupancy(ChessRules state) {
        char[] o = new char[64];
        for (int i = 0; i < 64; i++) o[i] = occupancyOf(state.board[i]);
        return o;
    }

    public static boolean occupancyEquals(char[] a, char[] b) {
        if (a == null || b == null || a.length != 64 || b.length != 64) return false;
        for (int i = 0; i < 64; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** Jumlah petak dengan okupansi sama (0..64). */
    public static int occupancyMatch(char[] obs, ChessRules state) {
        char[] exp = expectedOccupancy(state);
        int n = 0;
        for (int i = 0; i < 64; i++) if (obs[i] == exp[i]) n++;
        return n;
    }

    /**
     * Orientasi papan dari warna bidak, bukan dari kualitas prototipe (yang kebal
     * terhadap rotasi 180° sehingga tidak bisa membedakan Putih atas/bawah).
     * Mengembalikan true bila bidak Putih di baris bawah layar.
     */
    public static boolean detectWhiteBottom(Mat rgba, float[] quad, double[] outBright) {
        Mat warped = warp(rgba, quad);
        try {
            double[] top = new double[16], bot = new double[16];
            int ti = 0, bi = 0;
            for (int r = 0; r < 8; r++) {
                for (int c = 0; c < 8; c++) {
                    float[] f = feature(warped, r, c);
                    double m = 0;
                    for (int i = 0; i < 144; i++) m += f[i];
                    m /= 144.0;
                    if (r < 2) top[ti++] = m;
                    else if (r >= 6) bot[bi++] = m;
                }
            }
            java.util.Arrays.sort(top, 0, ti);
            java.util.Arrays.sort(bot, 0, bi);
            double t = top[ti / 2], b = bot[bi / 2]; // median tahan overlay/toast
            if (outBright != null) { outBright[0] = t; outBright[1] = b; }
            return b > t + 0.015;
        } finally {
            warped.release();
        }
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
     * Tanda tanda visual 64 petak untuk deteksi perubahan langkah tanpa template.
     * Tiap petak diringkas jadi 8x8 grayscale ternormalisasi terhadap rata-ratanya
     * + 3 fitur warna. Tahan terhadap tema papan/bidak apa pun, selama posisi papan
     * dan pencahayaan relatif stabil antarframe.
     */
    public static final class Signature {
        public final float[][] cell = new float[64][67]; // 64 gray + 3 warna
        public final int w, h;

        public Signature(int w, int h) { this.w = w; this.h = h; }
    }

    public static Signature frameSignature(Mat rgba, float[] logicalCorners) {
        if (!init()) throw new IllegalStateException("OpenCV gagal dimuat");
        Signature s = new Signature(rgba.width(), rgba.height());
        Mat warped = warp(rgba, logicalCorners);
        Mat small = new Mat();
        Mat smallGray8 = new Mat();
        Mat smallF = new Mat();
        try {
            Imgproc.resize(warped, small, new Size(GRID, GRID), 0, 0, Imgproc.INTER_AREA);
            Imgproc.cvtColor(small, smallGray8, Imgproc.COLOR_RGBA2GRAY);
            small.convertTo(smallF, CvType.CV_32F);
            float[] px = new float[GRID * GRID * 4];
            smallF.get(0, 0, px);
            Mat g8 = new Mat(), g8f = new Mat();
            try {
                for (int r = 0; r < 8; r++) {
                    for (int c = 0; c < 8; c++) {
                        float[] f = s.cell[r * 8 + c];
                        Mat sub = new Mat(smallGray8, new Rect(c * CELL, r * CELL, CELL, CELL));
                        try {
                            Imgproc.resize(sub, g8, new Size(8, 8), 0, 0, Imgproc.INTER_AREA);
                            g8.convertTo(g8f, CvType.CV_32F);
                            float[] gbuf = new float[64];
                            g8f.get(0, 0, gbuf);
                            double mean = 0;
                            for (float v : gbuf) mean += v;
                            mean /= 64.0;
                            for (int i = 0; i < 64; i++) f[i] = (float) ((gbuf[i] - mean) / 100.0);
                            double dr = 0, dg = 0, db = 0;
                            for (int y = 4; y < CELL; y += 8) {
                                for (int x = 4; x < CELL; x += 8) {
                                    int base = ((r * CELL + y) * GRID + (c * CELL + x)) * 4;
                                    dr += px[base]; dg += px[base + 1]; db += px[base + 2];
                                }
                            }
                            f[64] = (float) ((dr - dg) / 36.0 / 255.0);
                            f[65] = (float) ((dg - db) / 36.0 / 255.0);
                            f[66] = (float) (mean / 255.0);
                        } finally {
                            sub.release();
                        }
                    }
                }
            } finally {
                g8.release(); g8f.release();
            }
        } finally {
            small.release(); smallGray8.release(); smallF.release(); warped.release();
        }
        return s;
    }

    /** Selisih rata-rata per petak antara dua signature (0 = identik). */
    public static float[] signatureDiff(Signature a, Signature b) {
        float[] d = new float[64];
        for (int sq = 0; sq < 64; sq++) {
            float[] fa = a.cell[sq], fb = b.cell[sq];
            double sum = 0;
            for (int i = 0; i < 64; i++) sum += Math.abs(fa[i] - fb[i]);
            sum += 2.0 * Math.abs(fa[64] - fb[64]) + 2.0 * Math.abs(fa[65] - fb[65])
                    + 4.0 * Math.abs(fa[66] - fb[66]);
            d[sq] = (float) (sum / 72.0);
        }
        return d;
    }

    /**
     * Deteksi otomatis 4 sudut papan [TL,TR,BR,BL] dalam koordinat frame asli.
     * Strategi utama: segmen warna hangat papan (tema tan/coklat seperti Chess.com)
     * + refinement garis grid 9x9 (tahan tertutup bidak), lalu fallback
     * 7x7 inner chessboard corners dan kontur 4-sudut.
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
            // 0) Deteksi periodisitas 8x8 checkerboard (netral warna: biru/tan/hijau).
            //    Ini mengunci papan asli, bukan elemen UI berwarna hangat di bawahnya.
            float[] chk = findCheckerboardQuad(small, gray, bw, bh, baseScale);
            if (chk != null && validQuad(chk, W, H)) return chk;

            // 1) Papan digital bertema coklat/tan: warna petak hangat, bidak menutupi
            //    pola checkerboard sehingga deteksi checker gagal.
            float[] warm = findWarmBoardQuad(small, gray, bw, bh, baseScale);
            if (warm != null && validQuad(warm, W, H)) return warm;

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
            double minArea = 0.12 * bw * bh;
            for (Mat mask : masks) {
                List<MatOfPoint> contours = new ArrayList<>();
                Mat hier = new Mat();
                Imgproc.findContours(mask, contours, hier, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE);
                for (MatOfPoint c : contours) {
                    double area = Imgproc.contourArea(c);
                    if (area < minArea) continue;
                    MatOfPoint2f c2 = new MatOfPoint2f(c.toArray());
                    MatOfPoint2f approx = new MatOfPoint2f();
                    double peri = Imgproc.arcLength(c2, true);
                    Imgproc.approxPolyDP(c2, approx, 0.03 * peri, true);
                    Point[] ap = approx.toArray();
                    c2.release(); approx.release();
                    if (ap.length != 4) continue;
                    MatOfPoint convex = new MatOfPoint(ap);
                    boolean isConv = Imgproc.isContourConvex(convex);
                    convex.release();
                    if (!isConv) continue;
                    float[] q = orderQuad(ap, 1f / baseScale);
                    if (!validQuad(q, W, H) || squareness(q) < 0.72) continue;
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

    /**
     * Deteksi papan 8x8 murni dari pola checkerboard (netral terhadap tema warna).
     * Untuk tiap ukuran petak s, rata-rata tiap blok s x s dikorelasi dengan kernel
     * checker +1/-1 (8x8) memakai matchTemplate, lalu disempurnakan dengan kontras
     * checker presisi-piksel (integral image) + energi 9 garis grid.
     */
    private static float[] findCheckerboardQuad(Mat small, Mat gray, int bw, int bh, float baseScale) {
        Mat kernel = new Mat(8, 8, CvType.CV_32F);
        float[] k = new float[64];
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                k[r * 8 + c] = ((r + c) % 2 == 0) ? 1f / 64f : -1f / 64f;
            }
        }
        kernel.put(0, 0, k);
        Mat integral = new Mat(), mean = new Mat(), cropped = new Mat(), blocks = new Mat(), corr = new Mat();
        float bestS = 0, bestX = 0, bestY = 0, bestCoarse = 0;
        try {
            Imgproc.integral(gray, integral, CvType.CV_64F);
            int sMin = Math.max(14, bw / 14);
            int sMax = Math.min(bw / 4, bh / 4);
            for (int s = sMin; s <= sMax; s++) {
                // ddepth CV_32F + normalize agar skor kontras sebanding lintas s,
                // BORDER_REPLICATE agar papan yang menempel tepi layar tidak kehilangan kontras.
                Imgproc.boxFilter(gray, mean, CvType.CV_32F, new Size(s, s), new Point(-1, -1),
                        true, Core.BORDER_REPLICATE);
                // Papan bisa persis selebar layar (8*s >= bw), jadi hitung jumlah blok
                // dari titik tengah blok pertama, bukan dari (bw - s) / s.
                int cols = 1 + (bw - 1 - s / 2) / s;
                int rows = 1 + (bh - 1 - s / 2) / s;
                if (cols < 8 || rows < 8) continue;
                int lastX = s / 2 + (cols - 1) * s, lastY = s / 2 + (rows - 1) * s;
                if (lastX >= bw || lastY >= bh) continue;
                // Rata-rata tiap blok s x s tanpa Mat.get/put per elemen (rawan null).
                cropped = mean.submat(new Rect(s / 2, s / 2, lastX - s / 2 + 1, lastY - s / 2 + 1));
                Imgproc.resize(cropped, blocks, new Size(cols, rows), 0, 0, Imgproc.INTER_NEAREST);
                Imgproc.matchTemplate(blocks, kernel, corr, Imgproc.TM_CCORR);
                Core.MinMaxLocResult mm = Core.minMaxLoc(corr);
                double mn = mm.minVal, mx = mm.maxVal;
                org.opencv.core.Point mnLoc = mm.minLoc, mxLoc = mm.maxLoc;
                boolean pos = Math.abs(mx) >= Math.abs(mn);
                double val = pos ? mx : mn;
                double score = Math.abs(val) * (0.85 + 0.15 * (double) s / sMax);
                if (score > bestCoarse) {
                    bestCoarse = (float) score;
                    bestS = s;
                    bestX = (float) ((pos ? mxLoc.x : mnLoc.x) * s);
                    bestY = (float) ((pos ? mxLoc.y : mnLoc.y) * s);
                }
            }
        } finally {
            kernel.release(); mean.release(); blocks.release(); corr.release();
        }
        // Bidak menutupi sebagian petak sehingga korelasi checker kasar bisa serendah
        // ~4 pada papan asli; penyempurnaan presisi di bawah yang memutuskan.
        if (bestS <= 0 || bestCoarse < 2f) return null;

        Mat sx = new Mat(), sy = new Mat();
        double[] gx = new double[bw], gy = new double[bh];
        try {
            Imgproc.Sobel(gray, sx, CvType.CV_32F, 1, 0, 3);
            Imgproc.Sobel(gray, sy, CvType.CV_32F, 0, 1, 3);
            for (int y = 0; y < bh; y++) {
                for (int x = 0; x < bw; x++) {
                    gx[x] += Math.abs(sx.get(y, x)[0]);
                    gy[y] += Math.abs(sy.get(y, x)[0]);
                }
            }
        } finally {
            sx.release(); sy.release();
        }
        for (int x = 0; x < bw; x++) gx[x] /= Math.max(1, bh);
        for (int y = 0; y < bh; y++) gy[y] /= Math.max(1, bw);

        // Kontras checker presisi + energi garis grid, dengan s/x0/y0 sub-piksel.
        double best = -1e9;
        double outS = bestS, outX = bestX, outY = bestY;
        for (double s = bestS - 2; s <= bestS + 2.001; s += 0.25) {
            int si = (int) Math.round(s);
            if (si < 8) continue;
            for (int x0 = (int) bestX - 5; x0 <= bestX + 5; x0++) {
                if (x0 < 0 || x0 + 8 * s > bw + s * 0.2) continue;
                double ex = 0;
                for (int i = 0; i <= 8; i++) {
                    int ix = (int) Math.round(x0 + i * s);
                    ex += gx[Math.min(bw - 1, ix)];
                }
                for (int y0 = (int) bestY - 5; y0 <= bestY + 5; y0++) {
                    if (y0 < 0 || y0 + 8 * s > bh + s * 0.2) continue;
                    double chk = 0;
                    for (int r = 0; r < 8; r++) {
                        for (int c = 0; c < 8; c++) {
                            int ix = Math.min(bw - si, Math.max(0, (int) Math.round(x0 + c * s)));
                            int iy = Math.min(bh - si, Math.max(0, (int) Math.round(y0 + r * s)));
                            double m = (integralAt(integral, iy + si, ix + si)
                                    - integralAt(integral, iy, ix + si)
                                    - integralAt(integral, iy + si, ix)
                                    + integralAt(integral, iy, ix)) / (si * si);
                            chk += ((r + c) % 2 == 0) ? m : -m;
                        }
                    }
                    chk /= 64.0;
                    if (Math.abs(chk) < 10) continue;
                    double ey = 0;
                    for (int i = 0; i <= 8; i++) {
                        int iy = (int) Math.round(y0 + i * s);
                        ey += gy[Math.min(bh - 1, iy)];
                    }
                    double score = Math.abs(chk) + 0.06 * ((ex + ey) / 9.0);
                    if (score > best) {
                        best = score; outS = s; outX = x0; outY = y0;
                    }
                }
            }
        }
        integral.release();
        if (best < 0) return null;
        float inv = 1f / baseScale;
        return new float[]{
                (float) outX * inv, (float) outY * inv,
                (float) (outX + 8 * outS) * inv, (float) outY * inv,
                (float) (outX + 8 * outS) * inv, (float) (outY + 8 * outS) * inv,
                (float) outX * inv, (float) (outY + 8 * outS) * inv
        };
    }

    /**
     * Deteksi papan bertema hangat (tan/terracotta seperti Chess.com) dari warna petak,
     * lalu perbaiki 4 sudut memakai periodisitas 9 garis grid (8 petak).
     * Bidak di tengah petak tidak mengganggu karena warna latar diambil dari tepi petak
     * dan energi gradient dijumlahkan sepanjang garis.
     */
    private static float[] findWarmBoardQuad(Mat small, Mat gray, int bw, int bh, float baseScale) {
        Mat rgb = new Mat(), hsv = new Mat(), mask = new Mat();
        try {
            Imgproc.cvtColor(small, rgb, Imgproc.COLOR_RGBA2RGB);
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV);
            List<Mat> hsvCh = new ArrayList<>();
            List<Mat> rgbCh = new ArrayList<>();
            Core.split(hsv, hsvCh);
            Core.split(rgb, rgbCh);
            try {
                Mat lt28 = new Mat(), gt170 = new Mat(), warmHue = new Mat();
                Core.compare(hsvCh.get(0), new Scalar(28), lt28, Core.CMP_LT);
                Core.compare(hsvCh.get(0), new Scalar(170), gt170, Core.CMP_GT);
                Core.bitwise_or(lt28, gt170, warmHue);
                Mat m = new Mat(), ge45 = new Mat(), ge75 = new Mat(), gt25 = new Mat(), rb = new Mat();
                Core.compare(hsvCh.get(1), new Scalar(45), ge45, Core.CMP_GE);
                Core.bitwise_and(warmHue, ge45, m);
                Core.compare(hsvCh.get(2), new Scalar(75), ge75, Core.CMP_GE);
                Core.bitwise_and(m, ge75, m);
                Core.subtract(rgbCh.get(0), rgbCh.get(2), rb); // R - B
                Core.compare(rb, new Scalar(25), gt25, Core.CMP_GT);
                Core.bitwise_and(m, gt25, m);
                Imgproc.morphologyEx(m, mask, Imgproc.MORPH_CLOSE,
                        Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(9, 9)));
                m.release(); rb.release(); warmHue.release();
                lt28.release(); gt170.release(); ge45.release(); ge75.release(); gt25.release();
            } finally {
                for (Mat m : hsvCh) m.release();
                for (Mat m : rgbCh) m.release();
            }

            List<MatOfPoint> contours = new ArrayList<>();
            Mat hier = new Mat();
            Imgproc.findContours(mask, contours, hier, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE);
            hier.release();
            MatOfPoint bestContour = null;
            double bestArea = 0.05 * bw * bh;
            for (MatOfPoint c : contours) {
                double a = Imgproc.contourArea(c);
                if (a > bestArea) { bestArea = a; bestContour = c; }
            }
            if (bestContour == null) return null;

            float[] qSmall = null;
            MatOfPoint2f c2 = new MatOfPoint2f(bestContour.toArray());
            MatOfPoint2f approx = new MatOfPoint2f();
            double peri = Imgproc.arcLength(c2, true);
            Imgproc.approxPolyDP(c2, approx, 0.03 * peri, true);
            Point[] ap = approx.toArray();
            if (ap.length == 4) {
                Point[] ordered = orderPoints(ap);
                qSmall = new float[8];
                for (int i = 0; i < 4; i++) {
                    qSmall[i * 2] = (float) ordered[i].x;
                    qSmall[i * 2 + 1] = (float) ordered[i].y;
                }
            }
            c2.release(); approx.release();
            if (qSmall == null) {
                Rect r = Imgproc.boundingRect(bestContour);
                qSmall = new float[]{ r.x, r.y, r.x + r.width, r.y,
                        r.x + r.width, r.y + r.height, r.x, r.y + r.height };
            }

            float[] refined = refineQuadWithGrid(gray, qSmall, bw, bh);
            float[] q = refined != null ? refined : qSmall;
            // Papan asli seluruhnya berwarna hangat (semua 64 petak); UI agen tidak.
            // Harus dialokasikan seukuran mask; Mat kosong membuat fillConvexPoly
            // menghasilkan ukuran yang tidak cocok dengan mask pada Core.bitwise_and.
            Mat quadMask = new Mat(small.size(), CvType.CV_8UC1, new Scalar(0));
            try {
                MatOfPoint poly = new MatOfPoint(
                        new Point(q[0], q[1]), new Point(q[2], q[3]),
                        new Point(q[4], q[5]), new Point(q[6], q[7]));
                Imgproc.fillConvexPoly(quadMask, poly, new Scalar(255));
                poly.release();
                double inside = Core.countNonZero(quadMask);
                Mat m2 = new Mat();
                Core.bitwise_and(mask, quadMask, m2);
                double warmInside = Core.countNonZero(m2);
                m2.release();
                if (inside < 100 || warmInside / inside < 0.55) return null;
            } finally { quadMask.release(); }
            float inv = 1f / baseScale;
            float[] out = new float[8];
            for (int i = 0; i < 8; i++) out[i] = q[i] * inv;
            return out;
        } finally {
            rgb.release(); hsv.release(); mask.release();
        }
    }

    /** Cari 9 garis grid berjarak sama (8 petak) di sekitar kandidat sudut. */
    private static float[] refineQuadWithGrid(Mat gray, float[] q, int bw, int bh) {
        Mat sx = new Mat(), sy = new Mat();
        try {
            Imgproc.Sobel(gray, sx, CvType.CV_32F, 1, 0, 3);
            Imgproc.Sobel(gray, sy, CvType.CV_32F, 0, 1, 3);
            double[] gx = new double[bw], gy = new double[bh];
            for (int y = 0; y < bh; y++) {
                for (int x = 0; x < bw; x++) {
                    gx[x] += Math.abs(sx.get(y, x)[0]);
                    gy[y] += Math.abs(sy.get(y, x)[0]);
                }
            }
            for (int x = 0; x < bw; x++) gx[x] /= Math.max(1, bh);
            for (int y = 0; y < bh; y++) gy[y] /= Math.max(1, bw);

            double step0 = ((q[2] - q[0]) / 8.0 + (q[5] - q[1]) / 8.0) * 0.5;
            if (step0 < 10 || step0 > Math.min(bw, bh) * 0.35) return null;
            double best = -1;
            double bestStep = step0, bestX = q[0], bestY = q[1];
            for (double step = step0 * 0.96; step <= step0 * 1.04; step += 0.4) {
                if (q[0] + 8 * step >= bw - 1 || q[1] + 8 * step >= bh - 1) continue;
                for (double offx = q[0] - 6; offx <= q[0] + 6; offx += 0.5) {
                    if (offx < 0 || offx + 8 * step >= bw) continue;
                    double ex = 0;
                    for (int i = 0; i < 9; i++) ex += gx[(int) Math.round(offx + i * step)];
                    ex /= 9.0;
                    for (double offy = q[1] - 6; offy <= q[1] + 6; offy += 0.5) {
                        if (offy < 0 || offy + 8 * step >= bh) continue;
                        double ey = 0;
                        for (int i = 0; i < 9; i++) ey += gy[(int) Math.round(offy + i * step)];
                        ey /= 9.0;
                        double score = ex + ey;
                        if (score > best) {
                            best = score; bestStep = step; bestX = offx; bestY = offy;
                        }
                    }
                }
            }
            if (best < 0) return null;
            return new float[]{
                    (float) bestX, (float) bestY,
                    (float) (bestX + 8 * bestStep), (float) bestY,
                    (float) (bestX + 8 * bestStep), (float) (bestY + 8 * bestStep),
                    (float) bestX, (float) (bestY + 8 * bestStep)
            };
        } finally {
            sx.release(); sy.release();
        }
    }

    private static Point[] orderPoints(Point[] p) {
        int tl = 0, tr = 1, br = 2, bl = 3;
        for (int i = 1; i < 4; i++) {
            if (p[i].x + p[i].y < p[tl].x + p[tl].y) tl = i;
            if (p[i].x - p[i].y > p[tr].x - p[tr].y) tr = i;
            if (p[i].x + p[i].y > p[br].x + p[br].y) br = i;
            if (p[i].x - p[i].y < p[bl].x - p[bl].y) bl = i;
        }
        return new Point[]{ p[tl], p[tr], p[br], p[bl] };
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

    private static double integralAt(Mat integral, int y, int x) {
        double[] v = integral.get(y, x);
        return v != null && v.length > 0 ? v[0] : 0;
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
        // Papan di layar hampir persegi (perspektif ringan). Ambang longgar 0,55
        // menerima quad yang kebablasan ke bawah (~0,76, tinggi 1,24x lebar),
        // sehingga gestur jatuh di luar baris bawah papan. Tolak quad < 0,85.
        if (squareness(q) < 0.85) return false;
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
