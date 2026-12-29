package com.fajar.chessagent;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.json.JSONObject;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/**
 * Orkestrator di HP: baca papan → cocokkan dengan legal move → kirim ke STB
 * → terima perintah `play` → eksekusi drag lewat AccessibilityService.
 *
 * Protokol WebSocket (JSON, satu baris per pesan):
 *   HP -> STB : hello / opponent_move / played / status / desync
 *   STB -> HP : play / resync / calibrate
 */
public final class AgentController {
    /** Versi rilis untuk telemetri [DIAG] (sinkron dengan app/build.gradle). */
    public static final String APP_VERSION = "1.0.64";

    public interface StatusListener {
        void onStatus(String message);
    }

    private static volatile AgentController instance;
    private static volatile StatusListener statusListener;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Context app;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .pingInterval(10, java.util.concurrent.TimeUnit.SECONDS)
            .build();
    private final Handler reconnectHandler = new Handler(Looper.getMainLooper());

    private volatile WebSocket ws;
    private volatile boolean running = false;
    private volatile boolean awaitingBoard = false; // menunggu papan sesuai state (setelah langkah)
    /** Mulai menunggu verifikasi gestur; watchdog mencegah await tanpa batas saat motion > ambang. */
    private long awaitingSince = 0;
    private static final long AWAIT_BOARD_TIMEOUT_MS = 12000;
    private volatile String stbUrl;
    private volatile boolean whiteBottom = true;
    private volatile String agentSide = "b"; // sisi yang dimainkan pengguna/agen (bisa w atau b)
    private volatile BoardDetector.Signature lastSig; // baseline visual untuk deteksi perubahan langkah
    private volatile char[] lastOcc; // okupansi ('.'/'W'/'B') pada baseline
    private volatile BoardDetector.Signature prevSig; // frame sebelumnya (deteksi animasi)
    private volatile String stableCandidate = null;
    private volatile int stableCount = 0;
    /** previewSeq terakhir yang dihitung ke stableCount; mencegah 2 panggilan
     *  pada bitmap cache yang sama (MediaProjection) dianggap 2 screenshot. */
    private volatile long stableSeq = -1;
    private volatile int motionStable = 0;
    private volatile String pendingFen = null;   // FEN terbaru dari STB untuk auto-kalibrasi
    private volatile String pendingSide = null;  // sisi eksplisit dari STB untuk kalibrasi
    private volatile float[] pendingQuad = null; // quad otoritatif ter-normalisasi dari STB
    private volatile ChessRules.Move pendingPlayMove = null; // langkah yang menunggu verifikasi visual
    private volatile int playRetryStage = 0; // 0=drag, 1=tap-tap, 2=orientasi dibalik
    private volatile boolean autoCalRequest = false;
    private volatile boolean autoCalBusy = false;
    private long lastAutoTry = 0;
    private long lastDiagAt = 0;
    private final Object lock = new Object();
    private ChessRules state = ChessRules.start();
    private long lastStatusAt = 0;
    private long lastFenCheckAt = 0;

    private AgentController(Context ctx, String url, boolean whiteBottom) {
        this.app = ctx.getApplicationContext();
        this.stbUrl = url;
        this.whiteBottom = whiteBottom;
        this.agentSide = whiteBottom ? "w" : "b";
    }

    /** Setel ulang baseline visual dari frame kanonik terakhir (dipakai saat resync FEN). */
    private void refreshBaseline() {
        float[] screen = AgentSettings.screenCorners(app);
        if (screen == null || screen.length != 8) return;
        Mat rgba = previewMatForCalibration();
        if (rgba == null) return;
        try {
            int cw = AgentSettings.captureWidth(app), ch = AgentSettings.captureHeight(app);
            if (cw != rgba.width() || ch != rgba.height()) return; // kalibrasi basi → tunggu STB
            float[] logical = AgentSettings.logicalCorners(screen, whiteBottom);
            lastSig = BoardDetector.frameSignature(rgba, logical);
            lastOcc = BoardDetector.occupancy(rgba, logical);
            prevSig = null;
            resetStable();
            motionStable = 0;
        } catch (Throwable ignored) { } finally { rgba.release(); }
    }

    /**
     * Terapkan orientasi otoritatif dari STB (bukti okupansi fisik 64/64 di sisi
     * STB) tanpa bergantung pada auto-kalibrasi 64/64 lokal yang bisa mentok pada
     * satu petak borderline. Quad + FEN + whiteBottom satu sumber kebenaran.
     */
    public static synchronized boolean applyAuthoritativeOrientation(
            Context ctx, String viewSide, String fen, float[] quadNorm) {
        AgentController c = instance;
        if (c == null || (!"w".equals(viewSide) && !"b".equals(viewSide))) return false;
        boolean wb = "w".equals(viewSide);
        if (quadNorm != null) {
            Mat rgba = previewMatForCalibration();
            if (rgba != null) {
                try {
                    float[] quad = AgentSettings.scaleNormalizedQuad(
                            quadNorm, rgba.width(), rgba.height());
                    if (quad != null) {
                        AgentSettings.setScreenCorners(ctx, quad, rgba.width(), rgba.height());
                    }
                } finally {
                    rgba.release();
                }
            }
        }
        if (!AgentSettings.hasCalibration(ctx)) {
            // Frame kanonik belum tersedia saat pesan datang → biarkan
            // auto-kalibrasi memakai quad otoritatif yang sudah ditunda.
            c.autoCalRequest = true;
            return false;
        }
        boolean changed = c.whiteBottom != wb;
        AgentSettings.setWhiteBottom(ctx, wb);
        c.whiteBottom = wb;
        c.autoCalRequest = false;
        synchronized (c.lock) {
            c.resetStable();
            c.motionStable = 0;
            if (fen != null && !fen.isEmpty()) {
                try {
                    ChessRules ref = ChessRules.fromFen(fen);
                    c.state = ref;
                    c.awaitingBoard = false;
                    c.awaitingSince = 0;
                    c.pendingPlayMove = null;
                    c.playRetryStage = 0;
                } catch (Throwable ignored) { }
            }
        }
        c.refreshBaseline();
        c.sendHello();
        status("Orientasi otoritatif dari STB: " + (wb ? "Putih bawah" : "Hitam bawah")
                + (changed ? " (diterapkan)" : " (sudah sesuai)"));
        return true;
    }

    /** Kirim identitas lengkap ke STB: FEN, sisi agen, orientasi & quad tersimpan. */
    private void sendHello() {
        boolean calibrated = AgentSettings.hasCalibration(app);
        // Sebelum kalibrasi, whiteBottom berasal dari preferensi lama yang bisa
        // basi → jangan laporkan sebagai orientasi papan fisik ke STB/Mi 17.
        send("hello", "fen", currentFen(), "side", agentSide,
                "viewSide", calibrated ? (whiteBottom ? "w" : "b") : "",
                "calibrated", String.valueOf(calibrated),
                "quad", AgentSettings.normalizedQuadString(
                        AgentSettings.screenCorners(app),
                        AgentSettings.captureWidth(app), AgentSettings.captureHeight(app)));
    }

    /** Perbarui sisi agen dari bukti nyata (warna bidak yang digerakkan / dilawan). */
    private void setAgentSide(String s) {
        if (!"w".equals(s) && !"b".equals(s)) return;
        if (!s.equals(agentSide)) {
            agentSide = s;
            status("Sisi agen: " + (s.equals("w") ? "Putih" : "Hitam"));
            sendHello();
        }
    }

    public static void setStatusListener(StatusListener l) {
        statusListener = l;
    }

    public static void status(String s) {
        final String msg = "[" + java.text.SimpleDateFormat.getInstance().format(new java.util.Date()) + "] " + s;
        AgentController c = instance;
        if (c != null && c.running) {
            // Timestamp HP asli (bukan jam STB / turunan log): dipakai mengukur
            // latency deteksi langsung dari perangkat.
            c.send("status", "message", s, "t", String.valueOf(System.currentTimeMillis()));
        }
        MAIN.post(() -> {
            StatusListener l = statusListener;
            if (l != null) l.onStatus(msg);
        });
    }

    public static synchronized void start(Context ctx, String url, boolean whiteBottom) {
        if (instance != null) instance.stop();
        AgentSettings.setStbUrl(ctx, url);
        AgentSettings.setWhiteBottom(ctx, whiteBottom);
        if (!BoardDetector.init()) {
            status("OpenCV gagal dimuat");
            return;
        }
        instance = new AgentController(ctx, url, whiteBottom);
        instance.running = true;
        ScreenCaptureService.resetCaptureSource();
        AgentAccessibilityService.startCaptureLoop();
        status("Agen starting → " + url);
        instance.connect();
        OverlayController.refresh();
    }

    /** Start dari overlay + langsung auto-kalibrasi, tanpa setelan ulang. */
    public static void startAgent(Context ctx) {
        if (ctx == null) return;
        start(ctx.getApplicationContext(),
                AgentSettings.stbUrl(ctx, "ws://192.168.50.106:8765/ws"),
                AgentSettings.whiteBottom(ctx));
        OverlayController.showStored();
        requestAutoCalibrate();
    }

    /** Tombol toggle Start/Stop di overlay: overlay tetap tampil setelah stop. */
    public static void toggleAgent(Context ctx) {
        if (isRunning()) stop();
        else startAgent(ctx);
    }

    public static synchronized void stop() {
        AgentController c = instance;
        if (c == null) return;
        c.running = false;
        c.reconnectHandler.removeCallbacksAndMessages(null);
        if (c.ws != null) c.ws.close(1000, "stop");
        c.ws = null;
        AgentAccessibilityService.stopCaptureLoop();
        ScreenCaptureService.resetCaptureSource();
        instance = null;
        status("Agen dihentikan");
        // Overlay sengaja TIDAK di-hide agar Start/Stop tetap bisa dikontrol.
        OverlayController.refresh();
    }

    public static boolean isRunning() {
        return instance != null && instance.running;
    }

    /** Frame baru dari ScreenCaptureService (dipanggil di thread frame khusus). */
    public static void onFrame(Mat rgba, int w, int h) {
        AgentController c = instance;
        if (c != null && c.running) c.processFrame(rgba, w, h);
    }

    /**
     * Pelajari paket app catur OTOMATIS dari frame yang benar-benar memuat papan
     * (okupansi >= 60/64) + window foreground dari aksesibilitas. Menggantikan
     * menu "Pilih app catur": MediaProjection "pilih target" hanya menentukan
     * sumber frame, sedangkan gestur aksesibilitas tetap butuh app catur di
     * foreground, jadi paketnya tetap harus diketahui tanpa pilih manual.
     */
    private static void learnChessPackage(Context ctx, int match) {
        if (match < 60) return;
        String fg = AgentAccessibilityService.lastForegroundPackage();
        if (fg.isEmpty() || fg.equals(ctx.getPackageName())
                || fg.startsWith("com.android.") || fg.equals("android")
                || fg.contains("systemui") || fg.contains("inputmethod")) return;
        if (!fg.equals(AgentSettings.chessPackage(ctx))) {
            AgentSettings.setChessPackage(ctx, fg);
            status("App catur terdeteksi otomatis: " + fg);
        }
    }

    /** Daftar paket dengan launcher (termasuk app catur), diurutkan yang mirip catur dulu. */
    public static java.util.List<String> launcherPackages(Context ctx) {
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        java.util.List<String> chess = new java.util.ArrayList<>();
        java.util.List<String> others = new java.util.ArrayList<>();
        for (android.content.pm.PackageInfo p : pm.getInstalledPackages(0)) {
            String pkg = p.packageName;
            if (pkg.equals(ctx.getPackageName())) continue;
            if (pm.getLaunchIntentForPackage(pkg) == null) continue;
            String n = pkg.toLowerCase();
            if (n.equals("com.chess") || n.contains("chess") || n.contains("lichess")) chess.add(pkg);
            else others.add(pkg);
        }
        java.util.Collections.sort(chess);
        java.util.Collections.sort(others);
        chess.addAll(others);
        return chess;
    }

    /** Cari app catur terpasang (pilihan user didahulukan, lalu Chess.com / Lichess). */
    public static String findChessPackage(Context ctx) {
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        String chosen = AgentSettings.chessPackage(ctx);
        if (chosen != null && !chosen.isEmpty() && pm.getLaunchIntentForPackage(chosen) != null) {
            return chosen;
        }
        // Belum ada paket terpelajari: coba window foreground terakhir dari aksesibilitas.
        String fg = AgentAccessibilityService.lastForegroundPackage();
        if (fg != null && !fg.isEmpty() && !fg.equals(ctx.getPackageName())
                && pm.getLaunchIntentForPackage(fg) != null) {
            AgentSettings.setChessPackage(ctx, fg);
            status("App catur terdeteksi dari window aktif: " + fg);
            return fg;
        }
        java.util.List<String> pkgs = launcherPackages(ctx);
        status("Paket launcher terlihat: " + pkgs.size()
                + (pkgs.isEmpty() ? "" : " | chess: " + pkgs.get(0)));
        for (String pkg : pkgs) {
            String n = pkg.toLowerCase();
            if (n.equals("com.chess") || n.contains("chess.com") || n.contains("lichess")) return pkg;
        }
        for (String pkg : pkgs) if (pkg.toLowerCase().contains("chess")) return pkg;
        return null;
    }

    /** Bawa app catur ke foreground agar MediaProjection menangkap papan, bukan UI agen. */
    public static boolean bringChessAppToFront(Context ctx) {
        String pkg = findChessPackage(ctx);
        if (pkg == null) {
            status("App catur tidak ditemukan di daftar paket");
            return false;
        }
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) {
            status("Tidak ada launcher untuk " + pkg);
            return false;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        status("Membuka app catur: " + pkg);
        return true;
    }

    /** Quad otoritatif tersimpan (satu sumber kebenaran yang sama dengan STB). */
    private static float[] authoritativeQuad(Context ctx) {
        return AgentSettings.parseNormalizedQuad(AgentSettings.normalizedQuadString(
                AgentSettings.screenCorners(ctx),
                AgentSettings.captureWidth(ctx), AgentSettings.captureHeight(ctx)));
    }

    /** Buka app catur otomatis, lalu auto-kalibrasi segera (tanpa delay start). */
    public static void requestAutoCalibrate() {
        if (!isRunning()) { status("Agen belum jalan — tekan 'Start agen'"); return; }
        AgentController c = instance;
        if (c == null) { status("Agen belum jalan"); return; }
        if (c.autoCalBusy) return;
        c.autoCalBusy = true;
        c.autoCalRequest = true;
        c.lastAutoTry = 0;
        boolean opened = bringChessAppToFront(c.app);
        toast(c.app, opened
                ? "Membuka app catur… kalibrasi otomatis"
                : "Buka app catur manual — kalibrasi otomatis");
        status("Auto-kalibrasi diminta; tunjukkan papan catur di layar...");
        ScreenCaptureService.requestFreshPreview();
        MAIN.post(() -> {
            try {
                // Frame segar (<1 dtk) dikalibrasi langsung; bila belum ada,
                // processCanonicalFrame() memakai frame berikutnya segera saat
                // tiba (lastAutoTry = 0), tanpa menunggu 3 detik.
                long age = ScreenCaptureService.lastFrameAgeMs();
                if (age < 0 || age > 1000) {
                    status("Auto-kalibrasi: menunggu frame segar");
                    return;
                }
                android.graphics.Bitmap bmp = ScreenCaptureService.lastFrame;
                if (bmp == null) {
                    status("Auto-kalibrasi: belum ada frame tangkap layar");
                    toast(c.app, "Belum ada frame tangkap layar — aktifkan tangkap layar dulu");
                    return;
                }
                float[] quad = c.pendingQuad != null ? c.pendingQuad : authoritativeQuad(c.app);
                if (quad == null) {
                    status("Auto-kalibrasi: quad otoritatif dari STB belum diterima");
                    return;
                }
                // Pesan calibrate dari STB saat hello sudah menerapkan orientasi +
                // quad otoritatif; jangan ulangi kalibrasi lokal yang rentan animasi.
                if (!c.autoCalRequest) {
                    status("Auto-kalibrasi: orientasi otoritatif dari STB sudah diterapkan");
                    return;
                }
                uploadDebugFrame(c.app, bmp);
                Mat m = previewMatForCalibration();
                if (m == null) {
                    status("Auto-kalibrasi: frame kanonik belum tersedia");
                    return;
                }
                try {
                    autoCalibrate(c.app, m, m.width(), m.height(),
                            c.pendingFen != null ? c.pendingFen : AgentSettings.initialFen(c.app),
                            quad);
                } finally { m.release(); }
            } catch (Throwable t) {
                status("Auto-kalibrasi error: " + t.getMessage());
                toast(c.app, "Auto-kalibrasi error: " + t.getMessage());
            } finally {
                c.autoCalBusy = false;
            }
        });
    }

    /** Kirim frame terakhir ke STB (POST /frame) untuk diagnostik visual deteksi papan. */
    private static void uploadDebugFrame(Context ctx, android.graphics.Bitmap bmp) {
        uploadDebugFrame(ctx, bmp, ScreenCaptureService.previewSeq, null);
    }

    /**
     * Upload byte JPEG persis yang diklasifikasikan ke STB dengan identitas
     * X-Frame-Seq = previewSeq. `onDone` (bila ada) dikirim setelah STB
     * menyimpan frame itu, sehingga klaim played/opponent_move dengan seq
     * yang sama tak pernah mendahului bukti fisiknya (WS & HTTP = 2 koneksi).
     */
    private static void uploadDebugFrame(Context ctx, android.graphics.Bitmap bmp,
                                         long seq, Runnable onDone) {
        AgentController c = instance;
        if (c == null || c.stbUrl == null) return;
        String url = c.stbUrl;
        if (!url.startsWith("ws")) return;
        final String httpUrl = "http" + url.substring(2).replace("/ws", "/frame");
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, bos);
            byte[] jpg = bos.toByteArray();
            bos.close();
            okhttp3.RequestBody body = okhttp3.RequestBody.create(
                    okhttp3.MediaType.parse("image/jpeg"), jpg);
            okhttp3.Request req = new okhttp3.Request.Builder().url(httpUrl)
                    .addHeader("X-Frame-Seq", Long.toString(seq)).post(body).build();
            c.client.newCall(req).enqueue(new okhttp3.Callback() {
                @Override public void onFailure(okhttp3.Call call, java.io.IOException e) {
                    if (onDone != null) onDone.run();
                }
                @Override public void onResponse(okhttp3.Call call, okhttp3.Response resp) {
                    resp.close();
                    if (onDone != null) onDone.run();
                }
            });
        } catch (Throwable ignored) {
            if (onDone != null) onDone.run();
        }
    }

    private static void toast(Context ctx, String msg) {
        MAIN.post(() -> {
            try {
                android.widget.Toast.makeText(ctx.getApplicationContext(), msg,
                        android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) { }
        });
    }

    private static Mat bitmapToRgba(android.graphics.Bitmap b) {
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
        Mat m = new Mat(h, w, org.opencv.core.CvType.CV_8UC4);
        m.put(0, 0, rgba);
        return m;
    }

    /**
     * Normalisasi ke ukuran kanonik STB (max edge 900 px, sama persis dengan
     * ScreenCaptureService.updatePreview / last_frame.jpg). return `frame`
     * tanpa alokasi bila sudah kanonik (caller tak boleh me-release-nya).
     */
    private static Mat canonicalMat(Mat frame, int w, int h) {
        int[] c = AgentSettings.canonicalSize(w, h);
        if (c == null) return null;
        if (c[0] == w && c[1] == h) return frame;
        Mat out = new Mat();
        Imgproc.resize(frame, out, new Size(c[0], c[1]), 0, 0, Imgproc.INTER_LINEAR);
        return out;
    }

    /**
     * Kalibrasi dari SATU sumber kebenaran geometri: quad otoritatif dari STB.
     * Setiap frame (preview maupun penuh) dinormalisasi ke ukuran kanonik STB
     * sebelum warp, sehingga APK & STB mengklasifikasikan pipeline piksel yang
     * identik. Bukti eksak 64/64, tanpa deteksi sudut/heuristik/ambang baru.
     */
    public static synchronized boolean autoCalibrate(Context ctx, Mat frame, int w, int h,
                                                     String fen, float[] quadNorm) {
        AgentController c = instance;
        if (c == null) return false;
        Mat canon = canonicalMat(frame, w, h);
        if (canon == null) {
            status("Auto-kalibrasi: ukuran frame invalid");
            return false;
        }
        try {
            int cw = canon.width(), ch = canon.height();
            float[] quad = AgentSettings.scaleNormalizedQuad(quadNorm, cw, ch);
            if (quad == null) {
                status("Auto-kalibrasi: quad otoritatif invalid");
                return false;
            }
            final ChessRules ref;
            try {
                ref = ChessRules.fromFen(fen);
            } catch (Throwable t) {
                status("Auto-kalibrasi gagal: FEN invalid: " + t.getMessage());
                return false;
            }
            StringBuilder qs = new StringBuilder();
            for (int i = 0; i < 8; i += 2) {
                if (qs.length() > 0) qs.append(' ');
                qs.append('(').append((int) quad[i]).append(',').append((int) quad[i + 1]).append(')');
            }
            status("Quad otoritatif dari STB: " + qs + " @ " + cw + "x" + ch
                    + " (kanonik, input " + w + "x" + h + ")");
            BoardDetector.OccMetrics mW =
                    BoardDetector.occupancyMetrics(canon, AgentSettings.logicalCorners(quad, true));
            BoardDetector.OccMetrics mB =
                    BoardDetector.occupancyMetrics(canon, AgentSettings.logicalCorners(quad, false));
            char[] exp = BoardDetector.expectedOccupancy(ref);
            int scoreW = BoardDetector.occupancyMatch(mW.occ, ref);
            int scoreB = BoardDetector.occupancyMatch(mB.occ, ref);
            boolean whiteBottom = scoreW > scoreB;
            int match = Math.max(scoreW, scoreB);
            status("Orientasi dari okupansi 64 petak: Putih bawah=" + scoreW
                    + "/64, Hitam bawah=" + scoreB + "/64 → "
                    + (whiteBottom ? "Putih bawah" : "Hitam bawah") + " (" + match + "/64)");
            if (match != 64) {
                BoardDetector.OccMetrics m = whiteBottom ? mW : mB;
                status("Auto-kalibrasi: FEN tidak cocok dengan quad otoritatif (okupansi "
                        + match + "/64, beda: " + formatDiff(m.occ, exp, 12) + "); minta FEN otoritatif");
                emitDiagnostic("kalibrasi-gagal", frame, w, h, quadNorm, fen, false);
                toast(ctx.getApplicationContext(), "Auto-kalibrasi: FEN tidak cocok ("
                        + match + "/64) — detail di log STB");
                return false;
            }
            BoardDetector.OccMetrics m = whiteBottom ? mW : mB;
            float[] logical = AgentSettings.logicalCorners(quad, whiteBottom);
            BoardDetector.Signature sig = BoardDetector.frameSignature(canon, logical);
            AgentSettings.setScreenCorners(ctx, quad, cw, ch);
            AgentSettings.setWhiteBottom(ctx, whiteBottom);
            AgentSettings.setInitialFen(ctx, fen);
            synchronized (c.lock) {
                c.whiteBottom = whiteBottom;
                c.lastOcc = m.occ.clone();
                c.lastSig = sig;
                c.resetStable();
                c.state = ref;
                c.awaitingBoard = false;
                c.awaitingSince = 0;
            }
            c.autoCalRequest = false;
            String s = c.pendingSide;
            c.pendingSide = null;
            if (!"w".equals(s) && !"b".equals(s)) {
                synchronized (c.lock) { s = String.valueOf(c.state.turn); }
            }
            c.agentSide = s;
            c.sendHello();
            status("Auto-kalibrasi OK (" + (whiteBottom ? "Putih bawah" : "Hitam bawah")
                    + ", okupansi 64/64)");
            emitDiagnostic("kalibrasi-OK", frame, w, h, quadNorm, fen, true);
            toast(ctx.getApplicationContext(), "Auto-kalibrasi OK ("
                    + (whiteBottom ? "Putih bawah" : "Hitam bawah") + ")");
            return true;
        } catch (Throwable t) {
            status("Auto-kalibrasi gagal: " + t.getMessage());
            toast(ctx.getApplicationContext(), "Auto-kalibrasi gagal: " + t.getMessage());
            return false;
        } finally {
            if (canon != frame) canon.release();
        }
    }

    /** Beda okupansi tepat per petak, dengan metrik mentah saat disertakan. */
    private static String formatDiff(char[] obs, char[] exp, int max) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (int i = 0; i < 64 && n < max; i++) {
            if (obs[i] != exp[i]) {
                if (sb.length() > 0) sb.append(' ');
                sb.append("abcdefgh".charAt(i % 8)).append(8 - i / 8)
                        .append(':').append(obs[i]).append('/').append(exp[i]);
                n++;
            }
        }
        return sb.length() > 0 ? sb.toString() : "none";
    }

    /** Kirim satu baris diagnostik tanpa memicu self-heal berulang di bridge. */
    private static void diagLine(String s) {
        if (s.length() > 700) s = s.substring(0, 700) + "...";
        status("[DIAG] " + s);
    }

    /**
     * Diagnostik lengkap satu paket (dipicu otomatis saat gagal / sukses, atau
     * lewat perintah WS `diag` dari STB) agar seluruh sebab kesalahan terbukti
     * dari angka, tanpa install ulang APK.
     */
    private static void emitDiagnostic(String tag, Mat frame, int w, int h,
                                       float[] quadNorm, String fen, boolean force) {
        AgentController c = instance;
        if (c == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - c.lastDiagAt < 3000) return;
        c.lastDiagAt = now;
        try {
            byte[] jpg = previewJpegBytes();
            int[] canon = AgentSettings.canonicalSize(w, h);
            int cw = canon == null ? w : canon[0], ch = canon == null ? h : canon[1];
            String qn = quadNorm == null ? AgentSettings.normalizedQuadString(
                    AgentSettings.screenCorners(c.app),
                    AgentSettings.captureWidth(c.app), AgentSettings.captureHeight(c.app))
                    : joinQuad(quadNorm);
            diagLine(tag + " app=" + APP_VERSION
                    + " full=" + w + "x" + h + " canon=" + cw + "x" + ch
                    + " preview=" + (ScreenCaptureService.lastFrame == null ? "null"
                        : ScreenCaptureService.lastFrame.getWidth() + "x"
                          + ScreenCaptureService.lastFrame.getHeight())
                    + " captureFull=" + ScreenCaptureService.lastFrameFullW + "x"
                    + ScreenCaptureService.lastFrameFullH
                    + " jpg=" + (jpg == null ? 0 : jpg.length) + "B"
                    + " source=" + ScreenCaptureService.captureSource()
                    + " fen=" + fen + " whiteBottom=" + c.whiteBottom
                    + " quadNorm=" + qn);
            ChessRules ref = ChessRules.fromFen(fen);
            char[] exp = BoardDetector.expectedOccupancy(ref);

            // Pipeline 1: byte JPEG persis yang di-upload ke STB (last_frame.jpg).
            if (jpg != null && quadNorm != null) {
                android.graphics.Bitmap dec = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                if (dec != null) {
                    Mat jm = bitmapToRgba(dec);
                    try {
                        diagPipeline("STB-jpeg-exact", tag, jm, quadNorm, exp);
                    } finally { jm.release(); dec.recycle(); }
                }
            }
            // Pipeline 2: frame kanonik (sama dengan yang dipakai processFrame).
            Mat cm = canonicalMat(frame, w, h);
            if (cm != null && quadNorm != null) {
                try {
                    diagPipeline("canon-resize", tag, cm, quadNorm, exp);
                    // Pipeline 3: jalur lama frame penuh (pembanding akar masalah).
                    if (w != cw || h != ch) diagPipeline("legacy-full", tag, frame, quadNorm, exp);
                } finally {
                    if (cm != frame) cm.release();
                }
            }
        } catch (Throwable t) {
            diagLine(tag + " error=" + t.getMessage());
        }
    }

    private static int matchOcc(char[] obs, char[] exp) {
        int n = 0;
        for (int i = 0; i < 64; i++) if (obs[i] == exp[i]) n++;
        return n;
    }

    private static String formatDiffWithMetrics(BoardDetector.OccMetrics m, char[] exp, int max) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (int i = 0; i < 64 && n < max; i++) {
            if (m.occ[i] != exp[i]) {
                if (sb.length() > 0) sb.append(' ');
                sb.append("abcdefgh".charAt(i % 8)).append(8 - i / 8)
                        .append(':').append(m.occ[i]).append('/').append(exp[i])
                        .append("(d=").append(String.format(java.util.Locale.US, "%.3f", m.dark[i]))
                        .append(",b=").append(String.format(java.util.Locale.US, "%.3f", m.bright[i]))
                        .append(",bg=").append((int) m.bg[i])
                        .append(",r=").append(String.format(java.util.Locale.US, "%.1f", m.red[i]))
                        .append(')');
                n++;
            }
        }
        return sb.length() > 0 ? sb.toString() : "none";
    }

    private static void diagPipeline(String name, String tag, Mat im,
                                     float[] quadNorm, char[] exp) {
        float[] q = AgentSettings.scaleNormalizedQuad(quadNorm, im.width(), im.height());
        if (q == null) return;
        BoardDetector.OccMetrics mW =
                BoardDetector.occupancyMetrics(im, AgentSettings.logicalCorners(q, true));
        BoardDetector.OccMetrics mB =
                BoardDetector.occupancyMetrics(im, AgentSettings.logicalCorners(q, false));
        int sW = matchOcc(mW.occ, exp), sB = matchOcc(mB.occ, exp);
        boolean whiteBottom = sW > sB;
        BoardDetector.OccMetrics m = whiteBottom ? mW : mB;
        diagLine(tag + " " + name + " " + im.width() + "x" + im.height()
                + " Wbawah=" + sW + "/64 Bbawah=" + sB + "/64 best=" + Math.max(sW, sB)
                + "/64 orient=" + (whiteBottom ? "W" : "B")
                + " diff=" + formatDiffWithMetrics(m, exp, 8));
    }

    private static String joinQuad(float[] q) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < q.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.US, "%.6f", q[i]));
        }
        return sb.toString();
    }

    /** Byte JPEG q72 yang SAMA PERSIS dengan yang di-upload ke STB (POST /frame). */
    private static byte[] previewJpegBytes() {
        return previewJpegBytes(ScreenCaptureService.lastFrame);
    }

    private static byte[] previewJpegBytes(android.graphics.Bitmap bmp) {
        if (bmp == null) return null;
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, bos);
            byte[] jpg = bos.toByteArray();
            bos.close();
            return jpg;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Frame kanonik identik dengan yang dikirim ke STB (preview JPEG q72),
     * di-decode ulang agar piksel yang diklasifikasikan APK = piksel yang
     * diklasifikasikan STB (cv2.imread pada last_frame.jpg).
     */
    private static Mat previewMatForCalibration() {
        return previewMatForCalibration(ScreenCaptureService.lastFrame);
    }

    private static Mat previewMatForCalibration(android.graphics.Bitmap bmp) {
        byte[] jpg = previewJpegBytes(bmp);
        if (jpg == null) return null;
        android.graphics.Bitmap dec = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (dec == null) return null;
        Mat m = bitmapToRgba(dec);
        dec.recycle();
        return m;
    }

    public static String currentFen() {
        AgentController c = instance;
        if (c == null) return ChessRules.start().toFen();
        synchronized (c.lock) { return c.state.toFen(); }
    }

    private void connect() {
        if (!running) return;
        try {
            Request req = new Request.Builder().url(stbUrl).build();
            ws = client.newWebSocket(req, new WebSocketListener() {
                @Override
                public void onOpen(WebSocket webSocket, okhttp3.Response response) {
                    if (!running) { webSocket.close(1000, "stop"); return; }
                    status("Terhubung ke STB " + stbUrl);
                    sendHello();
                    send("get_fen", "fen", currentFen());
                }

                @Override
                public void onMessage(WebSocket webSocket, String text) {
                    handleMessage(text);
                }

                @Override
                public void onMessage(WebSocket webSocket, ByteString bytes) { }

                @Override
                public void onFailure(WebSocket webSocket, Throwable t, okhttp3.Response response) {
                    if (!running) return;
                    status("WS putus: " + t.getMessage() + " (retry 2 dtk)");
                    scheduleReconnect();
                }

                @Override
                public void onClosed(WebSocket webSocket, int code, String reason) {
                    if (!running) return;
                    status("WS ditutup (retry 2 dtk)");
                    scheduleReconnect();
                }
            });
        } catch (Throwable t) {
            status("WS error: " + t.getMessage());
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        reconnectHandler.postDelayed(this::connect, 2000);
    }

    private void send(String type, String... kv) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put(kv[i], kv[i + 1]);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    /** Kirim klaim yang membawa `seq` frame pembuktinya, setelah frame itu di-upload. */
    private void sendAfterFrame(long seq, android.graphics.Bitmap bmp,
                                String type, String... kv) {
        final String json;
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put(kv[i], kv[i + 1]);
            o.put("seq", seq);
            json = o.toString();
        } catch (Exception ignored) { return; }
        Runnable claim = () -> sendRaw(json);
        if (bmp != null) uploadDebugFrame(app, bmp, seq, claim);
        else claim.run();
    }

    /** Hitung kestabilan kandidat hanya antar previewSeq BERBEDA (screenshot asli). */
    private void resetStable() {
        stableCandidate = null;
        stableCount = 0;
        stableSeq = -1;
    }

    private int noteStable(String candidate, long seq) {
        if (seq == stableSeq) return stableCount;
        stableSeq = seq;
        if (candidate.equals(stableCandidate)) stableCount++;
        else { stableCandidate = candidate; stableCount = 1; }
        return stableCount;
    }

    private void sendRaw(String json) {
        WebSocket w = ws;
        if (w != null) w.send(json);
    }

    private void handleMessage(String text) {
        try {
            JSONObject o = new JSONObject(text);
            String type = o.optString("type", "");
            switch (type) {
                case "play": {
                    String uci = o.optString("uci", "");
                    // Bridge dapat mengirim play yang sama 2x saat beberapa hello
                    // berdekatan (replay). Gestur kedua membatalkan drag pertama
                    // → fallback tap-tap pada bidak yang sudah berpindah.
                    synchronized (lock) {
                        if (awaitingBoard && pendingPlayMove != null
                                && pendingPlayMove.uci().equalsIgnoreCase(uci)) {
                            status("Play " + uci.toUpperCase()
                                    + " diabaikan (gestur sudah berjalan)");
                            break;
                        }
                    }
                    executePlay(uci);
                    break;
                }
                case "resync":
                case "fen": {
                    String fen = o.optString("fen", "");
                    String rs = o.optString("side", "");
                    if ("w".equals(rs) || "b".equals(rs)) {
                        pendingSide = rs;
                        setAgentSide(rs);
                    }
                    // Balasan "fen" atas get_fen bisa tiba TERLAMBAT (setelah
                    // resync/played/opponent_move lebih baru) dan menimpa state
                    // dengan FEN basi → loop mengulang langkah lama. Hanya
                    // "resync" yang otoritatif mengganti state.
                    if (!fen.isEmpty() && type.equals("resync")) {
                        try {
                            ChessRules.fromFen(fen); // validasi
                            pendingFen = fen;
                            if (!AgentSettings.hasCalibration(app)) AgentSettings.setInitialFen(app, fen);
                            synchronized (lock) {
                                if (state.toFen().equals(fen)) {
                                    // FEN sama: cukup segarkan baseline agar noise lama
                                    // tidak memicu desync berulang setelah bridge restart.
                                    refreshBaseline();
                                } else {
                                    state = ChessRules.fromFen(fen);
                                    awaitingBoard = false;
                                    awaitingSince = 0;
                                    pendingPlayMove = null;
                                    playRetryStage = 0;
                                    refreshBaseline();
                                    status("Resync FEN dari STB: " + fen);
                                }
                            }
                        } catch (Exception ignored) { }
                    }
                    break;
                }
                case "calibrate": {
                    float[] nq = AgentSettings.parseNormalizedQuad(o.optString("quad", ""));
                    if (nq == null) {
                        status("Auto-kalibrasi: quad otoritatif dari STB tidak tersedia");
                        break;
                    }
                    pendingQuad = nq;
                    String fen = o.optString("fen", "");
                    if (!fen.isEmpty()) pendingFen = fen;
                    String s = o.optString("side", "");
                    if ("w".equals(s) || "b".equals(s)) {
                        pendingSide = s;
                        setAgentSide(s);
                    }
                    String vs = o.optString("viewSide", "");
                    if ("w".equals(vs) || "b".equals(vs)) {
                        // STB sudah membuktikan orientasi + FEN dari papan fisik
                        // 64/64 → terapkan langsung (tanpa gate 64/64 lokal yang
                        // rapuh pada satu petak borderline).
                        applyAuthoritativeOrientation(app, vs,
                                fen.isEmpty() ? null : fen, nq);
                    } else {
                        autoCalRequest = true;
                    }
                    break;
                }
                case "side": {
                    String s = o.optString("side", "");
                    pendingSide = s;
                    setAgentSide(s);
                    String vs = o.optString("viewSide", "");
                    if ("w".equals(vs) || "b".equals(vs)) {
                        applyAuthoritativeOrientation(app, vs, null, null);
                    }
                    break;
                }
                case "viewSide": {
                    sendHello();
                    break;
                }
                case "error": {
                    status("Engine: " + o.optString("message", ""));
                    break;
                }
                case "snapshot": {
                    android.graphics.Bitmap bmp = ScreenCaptureService.lastFrame;
                    if (bmp != null) uploadDebugFrame(app, bmp);
                    else status("Snapshot: belum ada frame");
                    break;
                }
                case "diag": {
                    Mat m = previewMatForCalibration();
                    try {
                        emitDiagnostic("permintaan-STB", m,
                                m == null ? 0 : m.width(), m == null ? 0 : m.height(),
                                pendingQuad != null ? pendingQuad : authoritativeQuad(app),
                                pendingFen != null ? pendingFen : currentFen(), true);
                    } finally {
                        if (m != null) m.release();
                    }
                    break;
                }
                default:
                    status("Perintah tak dikenal: " + type);
            }
        } catch (Exception e) {
            status("Pesan invalid: " + e.getMessage());
        }
    }

    private void executePlay(String uci) {
        ChessRules.Move move;
        synchronized (lock) { move = state.parseUci(uci); }
        if (move == null) {
            status("Ditolak: " + uci + " bukan langkah legal");
            send("error", "message", "illegal move: " + uci);
            return;
        }
        if (AgentSettings.screenCorners(app) == null) {
            status("Kalibrasi belum ada; tidak bisa eksekusi " + uci);
            send("error", "message", "not calibrated");
            return;
        }
        if (!AgentAccessibilityService.isEnabled()) {
            status("Aksesibilitas belum aktif; aktifkan di Setelan → Aksesibilitas");
            send("error", "message", "accessibility disabled");
            return;
        }
        // Warna bidak yang agen gerakkan = bukti paling pasti sisi agen
        // (bisa Putih atau Hitam, terlepas dari orientasi papan di layar).
        char piece;
        synchronized (lock) { piece = state.board[move.from]; }
        if (piece != ChessRules.EMPTY) setAgentSide(ChessRules.isWhite(piece) ? "w" : "b");
        pendingPlayMove = move;
        playRetryStage = 0;
        awaitingBoard = true;
        awaitingSince = System.currentTimeMillis();
        resetStable();
        motionStable = 0;
        performPlayGesture(move, this.whiteBottom, false);
    }

    /** Kirim gestur untuk langkah yang masih menunggu verifikasi visual. */
    private void performPlayGesture(ChessRules.Move move, boolean whiteBottom, boolean tapMode) {
        float[] from = AgentSettings.squareCenterInDisplay(app, move.from, whiteBottom);
        float[] to = AgentSettings.squareCenterInDisplay(app, move.to, whiteBottom);
        if (from == null || to == null) return;
        boolean ok = tapMode
                ? AgentAccessibilityService.performTapMove(from[0], from[1], to[0], to[1])
                : AgentAccessibilityService.performDrag(from[0], from[1], to[0], to[1]);
        status("Eksekusi " + move.uci().toUpperCase() + " " + (int) from[0] + "," + (int) from[1]
                + " → " + (int) to[0] + "," + (int) to[1]
                + (whiteBottom ? " [Putih bawah]" : " [Hitam bawah]")
                + (tapMode ? " [tap-tap]" : " [drag]")
                + (ok ? " (gestur OK)" : " (gestur GAGAL)"));
    }

    private static boolean sameBoard(char[] a, char[] b) {
        for (int i = 0; i < 64; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** Minta FEN otoritatif dari STB bila papan tak bisa dijelaskan satu langkah legal. */
    private void requestAuthoritativeFen() {
        long now = System.currentTimeMillis();
        if (now - lastFenCheckAt < 8000) return;
        lastFenCheckAt = now;
        sendRaw("{\"type\":\"get_fen\"}");
    }

    /**
     * Arbiter deterministik berbasis okupansi 64 petak ('.'/'W'/'B'):
     * terima HANYA bila tepat satu langkah legal dari `base` menghasilkan okupansi
     * YANG SAMA PERSIS dengan frame (64/64). Rokade/en-passant/promosi otomatis
     * tercakup lewat apply(m). Tidak ada ambang rapuh, skor, atau tebakan:
     * ambigu/tak cocok → null → minta FEN otoritatif, baseline tidak diserap.
     */
    private static ChessRules.Move uniqueMoveFromOccupancy(ChessRules base, char[] obs) {
        java.util.List<ChessRules.Move> cands = new java.util.ArrayList<>();
        for (ChessRules.Move m : base.legalMoves()) {
            ChessRules nx = base.copy();
            nx.apply(m);
            if (BoardDetector.occupancyEquals(BoardDetector.expectedOccupancy(nx), obs)) {
                cands.add(m);
            }
        }
        if (cands.size() == 1) return cands.get(0);
        // Promosi: okupansi warna identik untuk q/r/b/n (bentuk tak terbaca).
        // Default queen hanya bila SEMUA kandidat promosi asal->tujuan sama.
        if (cands.size() > 1) {
            boolean promoOnly = true;
            int from = -1, to = -1;
            ChessRules.Move queen = null;
            for (ChessRules.Move m : cands) {
                if (m.promo == ChessRules.EMPTY) { promoOnly = false; break; }
                if (from < 0) { from = m.from; to = m.to; }
                else if (m.from != from || m.to != to) { promoOnly = false; break; }
                char p = Character.toLowerCase((char) m.promo);
                if (p == 'q') queen = m;
            }
            if (promoOnly && queen != null) return queen;
        }
        return null;
    }

    /**
     * Satu-satunya piksel yang diklasifikasikan APK = byte JPEG q72 dari
     * ScreenCaptureService.lastFrame yang SAMA PERSIS dengan yang di-upload ke
     * STB (/frame → last_frame.jpg). Frame Mat mentah dari HardwareBuffer
     * aksesibilitas memiliki kanal R/B terbalik terhadap JPEG hasil encode;
     * mengklasifikasikannya menghasilkan 59/64 sementara STB membaca 64/64.
     */
    private void processFrame(Mat rgba, int w, int h) {
        // Tangkap pasangan (bitmap, previewSeq) SEKALIGUS: dua sumber frame
        // (MediaProjection & a11y) bisa memperbarui lastFrame dari thread lain.
        final android.graphics.Bitmap bmp = ScreenCaptureService.lastFrame;
        final long seq = ScreenCaptureService.previewSeq;
        Mat frame = previewMatForCalibration(bmp);
        if (frame == null) return;
        try {
            processCanonicalFrame(frame, seq, bmp);
        } finally {
            frame.release();
        }
    }

    private void processCanonicalFrame(Mat frame, long frameSeq,
                                       android.graphics.Bitmap frameBmp) {
        Mat rgba = frame;
        int w = frame.width(), h = frame.height();
        // Kalibrasi HANYA dari quad otoritatif STB, tanpa deteksi sudut lokal.
        // Gagal (frame transien) → coba lagi tiap 1,5 dtk sampai bukti 64/64.
        float[] calQuad = pendingQuad != null ? pendingQuad : authoritativeQuad(app);
        if (autoCalRequest && !autoCalBusy && calQuad != null) {
            long now = System.currentTimeMillis();
            if (now - lastAutoTry >= 1500) {
                lastAutoTry = now;
                autoCalBusy = true;
                try {
                    autoCalibrate(app, rgba, w, h,
                            pendingFen != null ? pendingFen : AgentSettings.initialFen(app),
                            calQuad);
                } finally {
                    autoCalBusy = false;
                }
            }
        }
        float[] screen = AgentSettings.screenCorners(app);
        if (screen == null || screen.length != 8) return;
        int cw = AgentSettings.captureWidth(app), ch = AgentSettings.captureHeight(app);
        // Quad tersimpan harus dalam ruang kanonik yang sama; bila tidak, tunggu
        // calibrate dari STB (tidak pernah menebak/skalakan kalibrasi basi).
        if (cw != w || ch != h) return;

        float[] logical = AgentSettings.logicalCorners(screen, whiteBottom);
        BoardDetector.Signature sig = BoardDetector.frameSignature(rgba, logical);
        char[] occ = BoardDetector.occupancy(rgba, logical);
        synchronized (lock) {
            BoardDetector.Signature base = lastSig;
            BoardDetector.Signature prev = prevSig;
            prevSig = sig;
            if (base == null || base.w != sig.w || base.h != sig.h) {
                lastSig = sig;
                lastOcc = occ;
                return;
            }
            float[] motionArr = prev != null && prev.w == sig.w && prev.h == sig.h
                    ? BoardDetector.signatureDiff(prev, sig) : new float[64];
            float motion = 0;
            for (float v : motionArr) motion = Math.max(motion, v);

            if (awaitingBoard) {
                // Watchdog verifikasi gestur: bila highlight/animasi membuat
                // motion selalu >0,02, cabang lama return diam tanpa batas
                // (tak ada status/get_fen/desync) → Mi 17 menunggu FEN selamanya.
                // Setelah 12 dtk tanpa bukti, akui gagal dan minta FEN otoritatif.
                if (awaitingSince > 0
                        && System.currentTimeMillis() - awaitingSince > AWAIT_BOARD_TIMEOUT_MS) {
                    String uci = pendingPlayMove != null ? pendingPlayMove.uci() : "";
                    awaitingBoard = false;
                    awaitingSince = 0;
                    pendingPlayMove = null;
                    playRetryStage = 0;
                    resetStable();
                    motionStable = 0;
                    lastSig = sig;
                    lastOcc = occ;
                    status("Verifikasi " + uci.toUpperCase() + " timeout "
                            + (AWAIT_BOARD_TIMEOUT_MS / 1000) + " dtk; minta resync FEN dari STB");
                    send("desync", "observed", uci);
                    lastFenCheckAt = 0;
                    requestAuthoritativeFen();
                    return;
                }
                // Bukti 64/64 (langkah kita + opsional balasan legal) dievaluasi
                // tiap frame, TANPA menunggu motion < 0.02: highlight/check pada
                // papan iQOO membuat motion berdenyut >0,02 sehingga guard lama
                // menahan konfirmasi 12–15 dtk padahal okupansi sudah 64/64.
                // Dua frame berurutan dengan bukti identik tetap diperlukan agar
                // frame animasi tak terkonfirmasi sebagai langkah final.
                ChessRules.Move mv = pendingPlayMove;
                float[] chg = BoardDetector.signatureDiff(base, sig);
                float chgMax = 0;
                for (float v : chg) chgMax = Math.max(chgMax, v);
                // Gerbang awal: petak asal & tujuan berubah (overlay hanya ~0.08).
                boolean placed = mv != null && chgMax >= 0.15f
                        && chg[mv.from] > 0.12f && chg[mv.to] > 0.12f;
                // Bukti okupansi 64/64 langsung: signatureDiff bisa kecil saat
                // bidak sewarna berpindah, sehingga drag yang SUKSES sempat
                // dianggap gagal lalu diikuti tap-tap pada bidak yang sudah pindah.
                ChessRules.Move occMove = mv != null
                        ? uniqueMoveFromOccupancy(state, occ) : null;
                boolean occConfirms = occMove != null && occMove.uci().equals(mv.uci());
                char fromColor = mv != null
                        ? BoardDetector.occupancyOf(state.board[mv.from]) : '.';
                boolean originVacated = mv != null && fromColor != '.'
                        && occ[mv.from] != fromColor;
                boolean originIntact = mv != null && fromColor != '.'
                        && occ[mv.from] == fromColor;
                if (placed || occConfirms || originVacated) {
                    ChessRules after = state.copy();
                    after.apply(mv);
                    char[] expAfter = BoardDetector.expectedOccupancy(after);
                    boolean noReply = BoardDetector.occupancyEquals(occ, expAfter);
                    ChessRules.Move om = noReply ? null
                            : uniqueMoveFromOccupancy(after, occ);
                    if (noReply || om != null) {
                        String proof = mv.uci() + (om != null ? "/" + om.uci() : "");
                        if (noteStable(proof, frameSeq) >= 2) {
                            char mover = ChessRules.EMPTY;
                            if (om != null) {
                                mover = after.board[om.from];
                                after.apply(om);
                            }
                            state = after;
                            awaitingBoard = false;
                            awaitingSince = 0;
                            pendingPlayMove = null;
                            playRetryStage = 0;
                            lastSig = sig;
                            lastOcc = occ;
                            resetStable();
                            motionStable = 0;
                            sendAfterFrame(frameSeq, frameBmp, "played", "uci", mv.uci(),
                                    "fen", state.toFen(), "ok", "true");
                            status("Papan sesuai: " + mv.uci().toUpperCase()
                                    + " (okupansi 64/64)");
                            if (om != null) {
                                if (mover != ChessRules.EMPTY)
                                    setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                                sendAfterFrame(frameSeq, frameBmp, "opponent_move",
                                        "uci", om.uci(), "fen",
                                        state.toFen(), "confidence", "1.00");
                                status("Terdeteksi langkah lawan: "
                                        + om.uci().toUpperCase() + " (frame verifikasi, 64/64)");
                            }
                        }
                        return;
                    }
                }
                // Retry / gagal gestur tetap butuh animasi benar-benar diam
                // (v1.0.43 memangkas ini ke 2/3 frame → badai get_fen/resync).
                if (motion < 0.02f) motionStable++;
                else motionStable = 0;
                // Petak asal sudah kosong = drag jalan, frame belum membuktikan
                // okupansi 64/64 final (animasi/highlight). Tunggu lebih lama,
                // JANGAN tap-tap pada bidak yang baru pindah.
                int need = originVacated ? 14 : (playRetryStage == 1 ? 8 : 4);
                if (motionStable >= need) {
                    // Fallback tap-tap HANYA bila bidak masih di petak asal dan
                    // tujuan kosong (bukti deterministik drag benar-benar gagal).
                    // Orientasi sudah dipastikan dari warna bidak saat kalibrasi;
                    // membalik orientasi saat retry justru memicu 'played' palsu.
                    if (mv != null && playRetryStage == 0
                            && originIntact && occ[mv.to] != fromColor) {
                        playRetryStage = 1;
                        status("Drag " + mv.uci().toUpperCase() + " tak menempel; coba tap-tap");
                        performPlayGesture(mv, whiteBottom, true);
                        motionStable = 0;
                        return;
                    }
                    awaitingBoard = false;
                    awaitingSince = 0;
                    pendingPlayMove = null;
                    playRetryStage = 0;
                    lastSig = sig;
                    lastOcc = occ;
                    resetStable();
                    motionStable = 0;
                    status("Gestur gagal mengubah papan; minta resync FEN dari STB");
                    send("desync", "observed", mv != null ? mv.uci() : "");
                    return;
                }
                return;
            }

            // Arbiter okupansi penuh 64 petak: cocokkan langsung dengan state otoritatif.
            int match = BoardDetector.occupancyMatch(occ, state);
            if (match == 64) {
                learnChessPackage(app, match);
                // Papan sinkron; serap highlight/overlay ke baseline.
                // Heartbeat get_fen menjaga sinkronisasi bila ada langkah terlewat.
                if (System.currentTimeMillis() - lastFenCheckAt > 45000) {
                    requestAuthoritativeFen();
                }
                lastSig = sig;
                lastOcc = occ;
                resetStable();
                return;
            }

            ChessRules.Move chosen = uniqueMoveFromOccupancy(state, occ);
            if (chosen != null) {
                String uci = chosen.uci();
                // Dua screenshot previewSeq BERBEDA harus membuktikan okupansi
                // & uci yang sama sebelum melapor. v1.0.62 memakai stableCount>=1
                // → gajah c8→g4 yang sempat diam di f5 (juga legal c8f5) terkirim
                // sebagai c8f5, lalu bridge butuh 8–18 dtk self-heal/resync untuk
                // memulihkannya. Karena processCanonicalFrame jalan sekali per
                // screenshot baru (~0,3–0,8 dtk), ini +1 periode screenshot saja;
                // frame pembuktinya di-upload ke STB dengan X-Frame-Seq = frameSeq
                // sebelum klaim dikirim, jadi bridge tak butuh snapshot settling.
                if (noteStable(uci, frameSeq) >= 2) {
                    char mover;
                    synchronized (lock) {
                        mover = state.board[chosen.from];
                        state.apply(chosen);
                    }
                    if (mover != ChessRules.EMPTY)
                        setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                    lastSig = sig;
                    lastOcc = occ;
                    resetStable();
                    status("Terdeteksi langkah lawan: " + chosen.uci().toUpperCase()
                            + " (okupansi deterministik, 64/64)");
                    sendAfterFrame(frameSeq, frameBmp, "opponent_move",
                            "uci", chosen.uci(), "fen", currentFen(),
                            "confidence", "1.00");
                }
            } else {
                // Ambigu / tak cocok tepat satu langkah legal: JANGAN menebak dan
                // JANGAN menelan perubahan ke baseline. Minta FEN otoritatif dari STB
                // (cooldown 8 dtk); resync akan menyetel ulang state + baseline.
                resetStable();
                long now = System.currentTimeMillis();
                if (now - lastStatusAt > 2500) {
                    lastStatusAt = now;
                    status("Okupansi papan tak cocok satu langkah legal (cocok "
                            + match + "/64) → minta FEN otoritatif");
                }
                requestAuthoritativeFen();
            }
        }
    }
}
