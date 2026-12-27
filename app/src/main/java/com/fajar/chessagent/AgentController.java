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

/**
 * Orkestrator di HP: baca papan → cocokkan dengan legal move → kirim ke STB
 * → terima perintah `play` → eksekusi drag lewat AccessibilityService.
 *
 * Protokol WebSocket (JSON, satu baris per pesan):
 *   HP -> STB : hello / opponent_move / played / status / desync
 *   STB -> HP : play / resync / calibrate
 */
public final class AgentController {
    private static final float MIN_CONFIDENCE = 0.55f;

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
    private volatile String stbUrl;
    private volatile boolean whiteBottom = true;
    private volatile String agentSide = "b"; // sisi yang dimainkan pengguna/agen (bisa w atau b)
    private volatile BoardDetector.Prototypes protos;
    private volatile BoardDetector.Signature lastSig; // baseline visual untuk deteksi perubahan langkah
    private volatile BoardDetector.Signature prevSig; // frame sebelumnya (deteksi animasi)
    private volatile String stableCandidate = null;
    private volatile int stableCount = 0;
    private volatile String pendingFen = null;   // FEN terbaru dari STB untuk auto-kalibrasi
    private volatile String pendingSide = null;  // sisi eksplisit dari STB untuk kalibrasi
    private volatile ChessRules.Move pendingPlayMove = null; // langkah yang menunggu verifikasi visual
    private volatile int playRetryStage = 0; // 0=drag, 1=tap-tap, 2=orientasi dibalik
    private volatile boolean autoCalRequest = false;
    private volatile boolean autoCalBusy = false;
    private final Object lock = new Object();
    private ChessRules state = ChessRules.start();
    private long lastStatusAt = 0;
    private long lastFenCheckAt = 0;
    private long lastAutoTry = 0;
    private float[] autoCandidate = null;
    private int autoStable = 0;

    private AgentController(Context ctx, String url, boolean whiteBottom) {
        this.app = ctx.getApplicationContext();
        this.stbUrl = url;
        this.whiteBottom = whiteBottom;
        this.agentSide = whiteBottom ? "w" : "b";
    }

    /** Setel ulang baseline visual dari frame terakhir (dipakai saat resync FEN). */
    private void refreshBaseline() {
        android.graphics.Bitmap bmp = ScreenCaptureService.lastFrame;
        float[] screen = AgentSettings.screenCorners(app);
        if (bmp == null || screen == null || screen.length != 8) return;
        Mat rgba = bitmapToRgba(bmp);
        try {
            float[] logical = AgentSettings.logicalCorners(screen, whiteBottom);
            int cw = AgentSettings.captureWidth(app), ch = AgentSettings.captureHeight(app);
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (cw > 0 && ch > 0 && (cw != w || ch != h)) {
                for (int i = 0; i < 8; i += 2) {
                    logical[i] = logical[i] * w / cw;
                    logical[i + 1] = logical[i + 1] * h / ch;
                }
            }
            lastSig = BoardDetector.frameSignature(rgba, logical);
            prevSig = null;
            stableCandidate = null;
            stableCount = 0;
        } catch (Throwable ignored) { } finally { rgba.release(); }
    }

    /** Kirim identitas lengkap ke STB: FEN, sisi agen, dan orientasi papan (warna di bawah). */
    private void sendHello() {
        send("hello", "fen", currentFen(), "side", agentSide,
                "viewSide", whiteBottom ? "w" : "b");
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
            c.send("status", "message", s);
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
    }

    public static synchronized void stop() {
        AgentController c = instance;
        if (c == null) return;
        c.running = false;
        c.reconnectHandler.removeCallbacksAndMessages(null);
        if (c.ws != null) c.ws.close(1000, "stop");
        c.ws = null;
        OverlayController.hide();
        AgentAccessibilityService.stopCaptureLoop();
        ScreenCaptureService.resetCaptureSource();
        instance = null;
        status("Agen dihentikan");
    }

    public static boolean isRunning() {
        return instance != null && instance.running;
    }

    /** Frame baru dari ScreenCaptureService (dipanggil di thread frame khusus). */
    public static void onFrame(Mat rgba, int w, int h) {
        AgentController c = instance;
        if (c != null && c.running) c.processFrame(rgba, w, h);
    }

    /** Kalibrasi ulang dari frame statis + FEN posisi saat frame itu diambil. */
    public static synchronized boolean calibrate(Context ctx, Mat frame, int w, int h, String fen) {
        AgentController c = instance;
        if (c == null) return false;
        float[] screen = AgentSettings.screenCorners(ctx);
        if (screen == null || screen.length != 8) return false;
        float[] logical = AgentSettings.logicalCorners(screen, c.whiteBottom);
        int cw = AgentSettings.captureWidth(ctx), ch = AgentSettings.captureHeight(ctx);
        if (cw > 0 && ch > 0 && (cw != w || ch != h)) {
            for (int i = 0; i < 8; i += 2) {
                logical[i] = logical[i] * w / cw;
                logical[i + 1] = logical[i + 1] * h / ch;
            }
        }
        try {
            BoardDetector.Prototypes p = BoardDetector.learn(frame, logical, fen);
            BoardDetector.Signature sig = BoardDetector.frameSignature(frame, logical);
            synchronized (c.lock) {
                c.protos = p;
                c.lastSig = sig;
                c.stableCandidate = null;
                c.stableCount = 0;
                c.state = ChessRules.fromFen(fen);
                c.awaitingBoard = false;
            }
            c.sendHello();
            status("Kalibrasi OK (" + fen + ")");
            return true;
        } catch (Throwable t) {
            status("Kalibrasi gagal: " + t.getMessage());
            return false;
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

    /** Buka app catur otomatis, tunggu tampil, lalu auto-kalibrasi dari frame segar. */
    public static void requestAutoCalibrate() {
        AgentController c = instance;
        if (c == null) { status("Agen belum jalan"); return; }
        if (c.autoCalBusy) return;
        c.autoCalBusy = true;
        c.autoCalRequest = false;
        c.lastAutoTry = 0;
        boolean opened = bringChessAppToFront(c.app);
        toast(c.app, opened
                ? "Membuka app catur… kalibrasi otomatis dalam 3 detik"
                : "Buka app catur manual — kalibrasi dalam 3 detik");
        status("Auto-kalibrasi diminta; tunjukkan papan catur di layar...");
        MAIN.postDelayed(() -> {
            ScreenCaptureService.requestFreshPreview();
            MAIN.postDelayed(() -> {
                try {
                    android.graphics.Bitmap bmp = ScreenCaptureService.lastFrame;
                    if (bmp == null) {
                        status("Auto-kalibrasi: belum ada frame tangkap layar");
                        toast(c.app, "Belum ada frame tangkap layar — aktifkan tangkap layar dulu");
                        return;
                    }
                    uploadDebugFrame(c.app, bmp);
                    Mat m = bitmapToRgba(bmp);
                    try {
                        autoCalibrate(c.app, m, bmp.getWidth(), bmp.getHeight(),
                                c.pendingFen != null ? c.pendingFen : AgentSettings.initialFen(c.app));
                    } finally { m.release(); }
                } catch (Throwable t) {
                    status("Auto-kalibrasi error: " + t.getMessage());
                    toast(c.app, "Auto-kalibrasi error: " + t.getMessage());
                } finally {
                    c.autoCalBusy = false;
                }
            }, 1200);
        }, 2200);
    }

    /** Kirim frame terakhir ke STB (POST /frame) untuk diagnostik visual deteksi papan. */
    private static void uploadDebugFrame(Context ctx, android.graphics.Bitmap bmp) {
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
            okhttp3.Request req = new okhttp3.Request.Builder().url(httpUrl).post(body).build();
            c.client.newCall(req).enqueue(new okhttp3.Callback() {
                @Override public void onFailure(okhttp3.Call call, java.io.IOException e) { }
                @Override public void onResponse(okhttp3.Call call, okhttp3.Response resp) {
                    resp.close();
                }
            });
        } catch (Throwable ignored) { }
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
     * Auto-kalibrasi: deteksi 4 sudut papan dari frame, pilih orientasi & pelajari
     * prototipe bidak berdasarkan FEN yang diketahui (dari STB / FEN awal).
     */
    public static synchronized boolean autoCalibrate(Context ctx, Mat frame, int w, int h, String fen) {
        AgentController c = instance;
        if (c == null) return false;
        c.autoCalRequest = false; // percobaan sekali jalan; background tetap mencoba berkala
        float[] quad = BoardDetector.findBoardCorners(frame);
        if (quad == null) {
            status("Auto-kalibrasi: papan tidak terdeteksi (pakai kalibrasi manual 4 sudut)");
            toast(ctx.getApplicationContext(), "Auto-kalibrasi: papan tidak terdeteksi");
            return false;
        }
        StringBuilder qs = new StringBuilder();
        for (int i = 0; i < 8; i += 2) {
            if (qs.length() > 0) qs.append(' ');
            qs.append('(').append((int) quad[i]).append(',').append((int) quad[i + 1]).append(')');
        }
        status("Papan terdeteksi: " + qs + " @ " + w + "x" + h);
        try {
            float[] logicalW = AgentSettings.logicalCorners(quad, true);
            float[] logicalB = AgentSettings.logicalCorners(quad, false);
            BoardDetector.Prototypes pW = BoardDetector.learn(frame, logicalW, fen);
            BoardDetector.Prototypes pB = BoardDetector.learn(frame, logicalB, fen);
            // Kualitas leave-one-out invarian terhadap rotasi 180°, jadi tidak bisa
            // menentukan orientasi. Pakai terangnya bidak di 2 baris atas vs bawah.
            double[] bright = new double[2];
            boolean wb = BoardDetector.detectWhiteBottom(frame, quad, bright);
            BoardDetector.Prototypes best = wb ? pW : pB;
            status("Orientasi warna: atas=" + String.format("%.3f", bright[0])
                    + " bawah=" + String.format("%.3f", bright[1])
                    + " → " + (wb ? "Putih bawah" : "Hitam bawah"));
            // Deteksi perubahan langkah tidak bergantung template, jadi FEN yang sedikit
            // berbeda (mis. STB belum sinkron satu langkah) tetap boleh dikalibrasi.
            if (best.quality > 0.25f) {
                status("Auto-kalibrasi: FEN tidak cocok dengan papan (q=" + String.format("%.3f", best.quality)
                        + "); cek FEN / kalibrasi manual");
                toast(ctx.getApplicationContext(), "Auto-kalibrasi: FEN tidak cocok (q="
                        + String.format("%.3f", best.quality) + ")");
                return false;
            }
            BoardDetector.Signature sig = BoardDetector.frameSignature(frame, wb ? logicalW : logicalB);
            AgentSettings.setScreenCorners(ctx, quad, w, h);
            AgentSettings.setWhiteBottom(ctx, wb);
            AgentSettings.setInitialFen(ctx, fen);
            synchronized (c.lock) {
                c.whiteBottom = wb;
                c.protos = best;
                c.lastSig = sig;
                c.stableCandidate = null;
                c.stableCount = 0;
                c.state = ChessRules.fromFen(fen);
                c.awaitingBoard = false;
            }
            c.autoCalRequest = false;
            c.autoStable = 0;
            c.autoCandidate = null;
            // Orientasi papan (atas/bawah) BUKAN sisi yang dimainkan agen.
            // Sisi diambil dari konfigurasi eksplisit STB, atau dari giliran FEN
            // saat kalibrasi; bukti final selalu warna bidak yang digerakkan
            // agen (executePlay) / lawan (opponent_move).
            String s = c.pendingSide;
            c.pendingSide = null;
            if (!"w".equals(s) && !"b".equals(s)) {
                synchronized (c.lock) { s = String.valueOf(c.state.turn); }
            }
            c.agentSide = s;
            c.sendHello();
            status("Auto-kalibrasi OK (" + (wb ? "Putih bawah" : "Hitam bawah")
                    + ", q=" + String.format("%.3f", best.quality) + ")");
            toast(ctx.getApplicationContext(), "Auto-kalibrasi OK ("
                    + (wb ? "Putih bawah" : "Hitam bawah") + ")");
            return true;
        } catch (Throwable t) {
            status("Auto-kalibrasi gagal: " + t.getMessage());
            toast(ctx.getApplicationContext(), "Auto-kalibrasi gagal: " + t.getMessage());
            return false;
        }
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
                    sendRaw("{\"type\":\"get_fen\"}");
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
                    executePlay(uci);
                    break;
                }
                case "resync":
                case "fen": {
                    String fen = o.optString("fen", "");
                    if (!fen.isEmpty()) {
                        try {
                            ChessRules.fromFen(fen); // validasi
                            pendingFen = fen;
                            if (!AgentSettings.hasCalibration(app)) AgentSettings.setInitialFen(app, fen);
                            synchronized (lock) {
                                if (state.toFen().equals(fen)) {
                                    // FEN sama: cukup segarkan baseline agar noise lama
                                    // tidak memicu desync berulang setelah bridge restart.
                                    if (type.equals("resync")) refreshBaseline();
                                } else {
                                    state = ChessRules.fromFen(fen);
                                    awaitingBoard = false;
                                    pendingPlayMove = null;
                                    playRetryStage = 0;
                                    refreshBaseline();
                                    if (type.equals("resync"))
                                        status("Resync FEN dari STB: " + fen);
                                }
                            }
                        } catch (Exception ignored) { }
                    }
                    break;
                }
                case "calibrate": {
                    String fen = o.optString("fen", "");
                    if (!fen.isEmpty()) pendingFen = fen;
                    String s = o.optString("side", "");
                    if ("w".equals(s) || "b".equals(s)) {
                        pendingSide = s;
                        setAgentSide(s);
                    }
                    autoCalRequest = true;
                    break;
                }
                case "side": {
                    String s = o.optString("side", "");
                    pendingSide = s;
                    setAgentSide(s);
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
        stableCount = 0;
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

    private static boolean sameQuad(float[] a, float[] b) {
        for (int i = 0; i < 8; i++) if (Math.abs(a[i] - b[i]) > 18f) return false;
        return true;
    }

    /**
     * Pilih langkah dengan perubahan visual terkuat pada pasangan asal+tujuan.
     * Dipakai saat beberapa kandidat berbagi petak asal (mis. kuda yang ditarik
     * pada frame yang sama dengan langkah kita): terima hanya bila skornya kuat
     * dan jelas mengungguli runner-up, jadi tidak menebak.
     */
    private static ChessRules.Move bestMove(java.util.List<ChessRules.Move> c, float[] d) {
        if (c == null || c.isEmpty()) return null;
        ChessRules.Move best = null;
        float bestScore = 0, second = 0;
        for (ChessRules.Move m : c) {
            float sc = d[m.from] + d[m.to];
            if (sc > bestScore) {
                second = bestScore;
                bestScore = sc;
                best = m;
            } else if (sc > second) second = sc;
        }
        if (best == null || bestScore < 0.28f) return null;
        if (second > 0 && bestScore < second * 1.35f) return null;
        return best;
    }

    /** Jumlah petak yang beda antara hasil baca visual 64 petak dan posisi internal. */
    private static int placementDiff(char[] obs, char[] expected) {
        int n = 0;
        for (int i = 0; i < 64; i++) if (obs[i] != expected[i]) n++;
        return n;
    }

    /** Bobot ketidakcocokan: petak salah + jarak prototipe (makin kecil makin cocok). */
    private static float obsScore(BoardDetector.Observation obs, char[] expected) {
        float s = 0;
        for (int i = 0; i < 64; i++) {
            if (obs.board[i] != expected[i]) s += 1f + Math.min(obs.distances[i], 0.2f) * 5f;
        }
        return s;
    }

    /** Minta FEN otoritatif dari STB (dipakai bila observasi tak cocok / jaga-jaga). */
    private void requestAuthoritativeFen() {
        lastFenCheckAt = System.currentTimeMillis();
        sendRaw("{\"type\":\"get_fen\"}");
    }

    /**
     * Baca seluruh 64 petak memakai prototipe hasil kalibrasi, lalu cocokkan ke
     * posisi internal atau tepat satu langkah legal berikutnya. Mengembalikan:
     *   0 = posisi sesuai (tak ada langkah lawan),
     *   1 = tepat satu langkah lawan (ditaruh di outMove[0]),
     *   2 = tak cocok / ambigu → jangan menebak, minta resync,
     *  -1 = prototipe tak tersedia.
     */
    private int reconcileObservation(Mat rgba, float[] logical, ChessRules.Move[] outMove) {
        BoardDetector.Prototypes p = protos;
        if (p == null) return -1;
        BoardDetector.Observation obs;
        try {
            obs = BoardDetector.detect(rgba, logical, p);
        } catch (Throwable t) {
            return -1;
        }
        ChessRules cur;
        synchronized (lock) { cur = state.copy(); }
        int curDiff = placementDiff(obs.board, cur.board);
        if (curDiff <= 1) return 0; // toleransi 1 petak terhadap noise prototipe

        ChessRules.Move best = null;
        int bestDiff = 99;
        float bestScore = Float.MAX_VALUE;
        for (ChessRules.Move m : cur.legalMoves()) {
            ChessRules nx = cur.copy();
            nx.apply(m);
            int d = placementDiff(obs.board, nx.board);
            if (d > 2) continue; // izinkan ≤2 salah klasifikasi prototipe
            float sc = obsScore(obs, nx.board);
            if (d < bestDiff || (d == bestDiff && sc < bestScore)) {
                bestDiff = d;
                bestScore = sc;
                best = m;
            }
        }
        if (best != null && bestDiff + 2 < curDiff) {
            outMove[0] = best;
            return 1;
        }
        return 2;
    }

    private void processFrame(Mat rgba, int w, int h) {
        // Auto-kalibrasi saat belum ada kalibrasi (atau diminta tombol/STB).
        boolean needAuto = autoCalRequest || !AgentSettings.hasCalibration(app);
        if (needAuto && !autoCalBusy) {
            long now = System.currentTimeMillis();
            if (autoCalRequest || now - lastAutoTry > 1200) {
                lastAutoTry = now;
                autoCalBusy = true;
                try {
                    if (autoCalRequest) {
                        autoCalibrate(app, rgba, w, h,
                                pendingFen != null ? pendingFen : AgentSettings.initialFen(app));
                    } else {
                        float[] q = BoardDetector.findBoardCorners(rgba);
                        if (q == null) {
                            autoCandidate = null;
                            autoStable = 0;
                        } else if (autoCandidate != null && sameQuad(q, autoCandidate)) {
                            autoStable++;
                            if (autoStable >= 2) {
                                autoCalibrate(app, rgba, w, h,
                                        pendingFen != null ? pendingFen : AgentSettings.initialFen(app));
                            }
                        } else {
                            autoCandidate = q;
                            autoStable = 1;
                        }
                    }
                } finally {
                    autoCalBusy = false;
                }
            }
        }
        float[] screen = AgentSettings.screenCorners(app);
        if (screen == null || screen.length != 8) return;

        float[] logical = AgentSettings.logicalCorners(screen, whiteBottom);
        int cw = AgentSettings.captureWidth(app), ch = AgentSettings.captureHeight(app);
        if (cw > 0 && ch > 0 && (cw != w || ch != h)) {
            for (int i = 0; i < 8; i += 2) {
                logical[i] = logical[i] * w / cw;
                logical[i + 1] = logical[i + 1] * h / ch;
            }
        }

        BoardDetector.Signature sig = BoardDetector.frameSignature(rgba, logical);
        synchronized (lock) {
            BoardDetector.Signature base = lastSig;
            BoardDetector.Signature prev = prevSig;
            prevSig = sig;
            if (base == null || base.w != sig.w || base.h != sig.h) {
                lastSig = sig;
                return;
            }
            float[] motionArr = prev != null && prev.w == sig.w && prev.h == sig.h
                    ? BoardDetector.signatureDiff(prev, sig) : new float[64];
            float motion = 0;
            for (float v : motionArr) motion = Math.max(motion, v);

            if (awaitingBoard) {
                // Tunggu animasi berhenti, lalu verifikasi visual bahwa petak asal DAN
                // tujuan benar-benar berubah. Jangan pernah mengklaim "played" hanya karena
                // dispatchGesture mengembalikan true.
                if (motion < 0.02f) {
                    stableCount++;
                    int need = playRetryStage == 1 ? 8 : 4; // tap-tap punya jeda 260ms
                    if (stableCount >= need) {
                        ChessRules.Move mv = pendingPlayMove;
                        float[] chg = BoardDetector.signatureDiff(base, sig);
                        float chgMax = 0;
                        for (float v : chg) chgMax = Math.max(chgMax, v);
                        // Ambang ketat: overlay/toast hanya mengubah ~0.08, bidak asli >0.15.
                        boolean placed = mv != null && chgMax >= 0.15f
                                && chg[mv.from] > 0.12f && chg[mv.to] > 0.12f;
                        if (placed) {
                            synchronized (lock) { state.apply(mv); }
                            awaitingBoard = false;
                            pendingPlayMove = null;
                            playRetryStage = 0;
                            lastSig = sig;
                            stableCandidate = null;
                            stableCount = 0;
                            send("played", "uci", mv.uci(), "fen", currentFen(), "ok", "true");
                            status("Papan sesuai: " + mv.uci().toUpperCase()
                                    + " (gestur terverifikasi)");
                            // Balasan lawan bisa sudah ikut masuk ke frame verifikasi ini
                            // (capture ~1 fps). Baca seluruh papan dengan prototipe kalibrasi
                            // dan terima HANYA bila cocok tepat satu langkah legal; jika
                            // tak cocok, minta FEN otoritatif dari STB (tanpa menebak).
                            ChessRules.Move[] obsOut = new ChessRules.Move[1];
                            int rec = reconcileObservation(rgba, logical, obsOut);
                            if (rec == 1) {
                                ChessRules.Move om = obsOut[0];
                                char mover;
                                synchronized (lock) {
                                    mover = state.board[om.from];
                                    state.apply(om);
                                }
                                if (mover != ChessRules.EMPTY)
                                    setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                                send("opponent_move", "uci", om.uci(), "fen", currentFen(),
                                        "confidence", "0.95");
                                status("Terdeteksi langkah lawan: "
                                        + om.uci().toUpperCase() + " (frame verifikasi)");
                            } else if (rec == 2) {
                                status("Papan verifikasi tak cocok satu langkah legal; minta resync FEN");
                                requestAuthoritativeFen();
                            } else {
                                requestAuthoritativeFen();
                            }
                            return;
                        }
                        // Orientasi sudah dipastikan dari warna bidak saat kalibrasi;
                        // membalik orientasi saat retry justru memicu 'played' palsu.
                        if (mv != null && playRetryStage == 0) {
                            playRetryStage = 1;
                            status("Drag " + mv.uci().toUpperCase() + " tak menempel; coba tap-tap");
                            performPlayGesture(mv, whiteBottom, true);
                            stableCount = 0;
                            return;
                        }
                        awaitingBoard = false;
                        pendingPlayMove = null;
                        playRetryStage = 0;
                        lastSig = sig;
                        stableCandidate = null;
                        stableCount = 0;
                        status("Gestur gagal mengubah papan; minta resync FEN dari STB");
                        send("desync", "observed", mv != null ? mv.uci() : "");
                        return;
                    }
                } else stableCount = 0;
                return;
            }

            // Evaluasi terhadap baseline setiap frame. Jangan bergantung pada
            // motion < 0.025: overlay/toast bergoyang ~0.08 antar-frame sehingga
            // pada capture ~1 fps kondisi itu tak pernah tercapai dan balasan lawan
            // tak pernah terdeteksi (v1.0.22).
            float[] diff = BoardDetector.signatureDiff(base, sig);
            float maxDiff = 0;
            int changed = 0;
            for (float v : diff) {
                maxDiff = Math.max(maxDiff, v);
                if (v >= 0.075f) changed++;
            }
            if (maxDiff < 0.05f) {
                // Papan stabil dan tidak berubah: perbarui baseline perlahan.
                // Heartbeat get_fen menyelamatkan kasus balasan lawan yang terlewat
                // (mis. langsung terserap ke baseline saat gestur diverifikasi).
                if (System.currentTimeMillis() - lastFenCheckAt > 45000) {
                    requestAuthoritativeFen();
                }
                lastSig = sig;
                stableCandidate = null;
                stableCount = 0;
                return;
            }

            // Verifikasi penuh memakai prototipe kalibrasi: baca 64 petak dan
            // cocokkan ke posisi internal / tepat satu langkah legal. Signature diff
            // hanya gerbang perubahan; pemilihan langkah tidak lagi menebak skor.
            ChessRules.Move[] obsOut = new ChessRules.Move[1];
            int rec = reconcileObservation(rgba, logical, obsOut);
            ChessRules.Move chosen = rec == 1 ? obsOut[0] : null;

            // Overlay/menu agen atau toast sering menutupi satu baris papan (~6 petak
            // berubah tipis, diff ~0.08). Serap ke baseline HANYA bila bacaan penuh
            // tidak menunjukkan langkah legal.
            if (changed > 4 && maxDiff < 0.15f && chosen == null) {
                lastSig = sig;
                stableCandidate = null;
                stableCount = 0;
                return;
            }

            if (rec == 0) {
                // Papan visual sesuai state meski diff naik ( overlay/highlight ):
                // serap ke baseline tanpa mengirim langkah palsu.
                lastSig = sig;
                stableCandidate = null;
                stableCount = 0;
                return;
            }

            if (rec == -1) {
                // Fallback bila prototipe belum ada: jalur lama berbasis signature.
                float thresh = 0.065f;
                java.util.List<ChessRules.Move> matches = new java.util.ArrayList<>();
                for (ChessRules.Move m : state.legalMoves()) {
                    if (diff[m.from] < thresh || diff[m.to] < thresh) continue;
                    int extra = 0;
                    for (int sq = 0; sq < 64; sq++) {
                        if (sq == m.from || sq == m.to) continue;
                        if (diff[sq] >= 0.06f) extra++;
                    }
                    if (extra <= 4) matches.add(m);
                }
                chosen = matches.size() == 1 ? matches.get(0) : bestMove(matches, diff);
            }

            if (chosen != null) {
                String uci = chosen.uci();
                if (uci.equals(stableCandidate)) stableCount++;
                else { stableCandidate = uci; stableCount = 1; }
                if (stableCount >= 2) {
                    ChessRules.Move m = chosen;
                    char mover;
                    synchronized (lock) {
                        mover = state.board[m.from];
                        state.apply(m);
                    }
                    if (mover != ChessRules.EMPTY)
                        setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                    lastSig = sig;
                    stableCandidate = null;
                    stableCount = 0;
                    status("Terdeteksi langkah lawan: " + m.uci().toUpperCase()
                            + (rec == 1 ? " (baca penuh 64 petak)"
                                        : " (diff " + String.format("%.2f", maxDiff) + ")"));
                    send("opponent_move", "uci", m.uci(), "fen", currentFen(),
                            "confidence", rec == 1 ? "0.95" : "0.90");
                }
            } else {
                stableCandidate = null;
                stableCount = 0;
                long now = System.currentTimeMillis();
                if (now - lastStatusAt > 2500) {
                    lastStatusAt = now;
                    if (rec == 2) {
                        status("Papan tak cocok state / satu langkah legal (diff="
                                + String.format("%.2f", maxDiff) + ") → minta resync FEN");
                    } else {
                        status("Perubahan papan tak cocok legal move (diff="
                                + String.format("%.2f", maxDiff) + ") → kemungkinan desync");
                    }
                    send("desync", "expected", currentFen());
                }
            }
        }
    }
}
