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
    private volatile BoardDetector.Signature lastSig; // baseline visual untuk deteksi perubahan langkah
    private volatile char[] lastOcc; // okupansi ('.'/'W'/'B') pada baseline
    private volatile BoardDetector.Signature prevSig; // frame sebelumnya (deteksi animasi)
    private volatile String stableCandidate = null;
    private volatile int stableCount = 0;
    private volatile String pendingFen = null;   // FEN terbaru dari STB untuk auto-kalibrasi
    private volatile String pendingSide = null;  // sisi eksplisit dari STB untuk kalibrasi
    private volatile float[] pendingQuad = null; // quad otoritatif ter-normalisasi dari STB
    private volatile ChessRules.Move pendingPlayMove = null; // langkah yang menunggu verifikasi visual
    private volatile int playRetryStage = 0; // 0=drag, 1=tap-tap, 2=orientasi dibalik
    private volatile boolean autoCalRequest = false;
    private volatile boolean autoCalBusy = false;
    private long lastAutoTry = 0;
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
            lastOcc = BoardDetector.occupancy(rgba, logical);
            prevSig = null;
            stableCandidate = null;
            stableCount = 0;
        } catch (Throwable ignored) { } finally { rgba.release(); }
    }

    /** Kirim identitas lengkap ke STB: FEN, sisi agen, dan orientasi papan (warna di bawah). */
    private void sendHello() {
        send("hello", "fen", currentFen(), "side", agentSide,
                "viewSide", whiteBottom ? "w" : "b",
                "calibrated", String.valueOf(AgentSettings.hasCalibration(app)));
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

    /** Kalibrasi manual dari 4 sudut + FEN: bukti eksak 64/64 pada satu orientasi. */
    public static synchronized boolean calibrate(Context ctx, Mat frame, int w, int h, String fen) {
        AgentController c = instance;
        if (c == null) return false;
        float[] screen = AgentSettings.screenCorners(ctx);
        if (screen == null || screen.length != 8) return false;
        float[] quad = screen;
        int cw = AgentSettings.captureWidth(ctx), ch = AgentSettings.captureHeight(ctx);
        if (cw > 0 && ch > 0 && (cw != w || ch != h)) {
            quad = new float[8];
            for (int i = 0; i < 8; i += 2) {
                quad[i] = screen[i] * w / cw;
                quad[i + 1] = screen[i + 1] * h / ch;
            }
        }
        try {
            ChessRules ref = ChessRules.fromFen(fen);
            char[] occW = BoardDetector.occupancy(frame, AgentSettings.logicalCorners(quad, true));
            char[] occB = BoardDetector.occupancy(frame, AgentSettings.logicalCorners(quad, false));
            int scoreW = BoardDetector.occupancyMatch(occW, ref);
            int scoreB = BoardDetector.occupancyMatch(occB, ref);
            boolean whiteBottom = scoreW > scoreB;
            int match = Math.max(scoreW, scoreB);
            if (match != 64) {
                status("Kalibrasi ditolak: okupansi papan vs FEN " + match
                        + "/64 (dibutuhkan eksak 64/64)");
                return false;
            }
            char[] occ = whiteBottom ? occW : occB;
            float[] logical = AgentSettings.logicalCorners(quad, whiteBottom);
            BoardDetector.Signature sig = BoardDetector.frameSignature(frame, logical);
            AgentSettings.setWhiteBottom(ctx, whiteBottom);
            synchronized (c.lock) {
                c.whiteBottom = whiteBottom;
                c.lastOcc = occ;
                c.lastSig = sig;
                c.stableCandidate = null;
                c.stableCount = 0;
                c.state = ref;
                c.awaitingBoard = false;
            }
            c.sendHello();
            status("Kalibrasi OK (okupansi 64/64, "
                    + (whiteBottom ? "Putih bawah" : "Hitam bawah") + ", " + fen + ")");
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
        c.autoCalRequest = true;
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
                    if (c.pendingQuad == null) {
                        status("Auto-kalibrasi: quad otoritatif dari STB belum diterima");
                        return;
                    }
                    uploadDebugFrame(c.app, bmp);
                    Mat m = bitmapToRgba(bmp);
                    try {
                        autoCalibrate(c.app, m, bmp.getWidth(), bmp.getHeight(),
                                c.pendingFen != null ? c.pendingFen : AgentSettings.initialFen(c.app),
                                c.pendingQuad);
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

    /** Parse quad ter-normalisasi [0..1] dari STB; null bila invalid. */
    static float[] parseNormalizedQuad(String s) {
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
     * Kalibrasi dari SATU sumber kebenaran geometri: quad otoritatif dari STB.
     * Tidak ada deteksi sudut/heuristik di perangkat; satu warp + bukti eksak
     * 64/64 untuk salah satu orientasi, selain itu ditolak dengan skor nyata.
     */
    public static synchronized boolean autoCalibrate(Context ctx, Mat frame, int w, int h,
                                                     String fen, float[] quadNorm) {
        AgentController c = instance;
        if (c == null) return false;
        float[] quad = AgentSettings.scaleNormalizedQuad(quadNorm, w, h);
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
        status("Quad otoritatif dari STB: " + qs + " @ " + w + "x" + h);
        try {
            char[] occW = BoardDetector.occupancy(frame, AgentSettings.logicalCorners(quad, true));
            char[] occB = BoardDetector.occupancy(frame, AgentSettings.logicalCorners(quad, false));
            int scoreW = BoardDetector.occupancyMatch(occW, ref);
            int scoreB = BoardDetector.occupancyMatch(occB, ref);
            boolean whiteBottom = scoreW > scoreB;
            int match = Math.max(scoreW, scoreB);
            status("Orientasi dari okupansi 64 petak: Putih bawah=" + scoreW
                    + "/64, Hitam bawah=" + scoreB + "/64 → "
                    + (whiteBottom ? "Putih bawah" : "Hitam bawah") + " (" + match + "/64)");
            if (match != 64) {
                status("Auto-kalibrasi: FEN tidak cocok dengan quad otoritatif (okupansi "
                        + match + "/64); minta FEN otoritatif");
                toast(ctx.getApplicationContext(), "Auto-kalibrasi: FEN tidak cocok ("
                        + match + "/64)");
                return false;
            }
            char[] occ = whiteBottom ? occW : occB;
            float[] logical = AgentSettings.logicalCorners(quad, whiteBottom);
            BoardDetector.Signature sig = BoardDetector.frameSignature(frame, logical);
            AgentSettings.setScreenCorners(ctx, quad, w, h);
            AgentSettings.setWhiteBottom(ctx, whiteBottom);
            AgentSettings.setInitialFen(ctx, fen);
            synchronized (c.lock) {
                c.whiteBottom = whiteBottom;
                c.lastOcc = occ;
                c.lastSig = sig;
                c.stableCandidate = null;
                c.stableCount = 0;
                c.state = ref;
                c.awaitingBoard = false;
            }
            c.autoCalRequest = false;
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
            status("Auto-kalibrasi OK (" + (whiteBottom ? "Putih bawah" : "Hitam bawah")
                    + ", okupansi " + match + "/64)");
            toast(ctx.getApplicationContext(), "Auto-kalibrasi OK ("
                    + (whiteBottom ? "Putih bawah" : "Hitam bawah") + ")");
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
                    String rs = o.optString("side", "");
                    if ("w".equals(rs) || "b".equals(rs)) {
                        pendingSide = rs;
                        setAgentSide(rs);
                    }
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
                    float[] nq = parseNormalizedQuad(o.optString("quad", ""));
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
        return cands.size() == 1 ? cands.get(0) : null;
    }

    private void processFrame(Mat rgba, int w, int h) {
        // Kalibrasi HANYA dari quad otoritatif STB, tanpa deteksi sudut lokal.
        // Gagal (frame transien) → coba lagi tiap 1,5 dtk sampai bukti 64/64.
        if (autoCalRequest && !autoCalBusy && pendingQuad != null) {
            long now = System.currentTimeMillis();
            if (now - lastAutoTry >= 1500) {
                lastAutoTry = now;
                autoCalBusy = true;
                try {
                    autoCalibrate(app, rgba, w, h,
                            pendingFen != null ? pendingFen : AgentSettings.initialFen(app),
                            pendingQuad);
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
                // Tunggu animasi berhenti, lalu verifikasi okupansi 64 petak:
                // langkah kita + (bila sudah masuk) balasan lawan dalam frame yang sama.
                if (motion < 0.02f) {
                    stableCount++;
                    int need = playRetryStage == 1 ? 8 : 4; // tap-tap punya jeda 260ms
                    if (stableCount >= need) {
                        ChessRules.Move mv = pendingPlayMove;
                        float[] chg = BoardDetector.signatureDiff(base, sig);
                        float chgMax = 0;
                        for (float v : chg) chgMax = Math.max(chgMax, v);
                        // Gerbang awal: petak asal & tujuan berubah (overlay hanya ~0.08).
                        boolean placed = mv != null && chgMax >= 0.15f
                                && chg[mv.from] > 0.12f && chg[mv.to] > 0.12f;
                        if (placed) {
                            ChessRules after = state.copy();
                            after.apply(mv);
                            char[] expAfter = BoardDetector.expectedOccupancy(after);
                            boolean noReply = BoardDetector.occupancyEquals(occ, expAfter);
                            ChessRules.Move om = noReply ? null
                                    : uniqueMoveFromOccupancy(after, occ);
                            if (noReply || om != null) {
                                char mover = ChessRules.EMPTY;
                                if (om != null) {
                                    mover = after.board[om.from];
                                    after.apply(om);
                                }
                                state = after;
                                awaitingBoard = false;
                                pendingPlayMove = null;
                                playRetryStage = 0;
                                lastSig = sig;
                                lastOcc = occ;
                                stableCandidate = null;
                                stableCount = 0;
                                send("played", "uci", mv.uci(), "fen", state.toFen(), "ok", "true");
                                status("Papan sesuai: " + mv.uci().toUpperCase()
                                        + " (okupansi 64/64)");
                                if (om != null) {
                                    if (mover != ChessRules.EMPTY)
                                        setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                                    send("opponent_move", "uci", om.uci(), "fen",
                                            state.toFen(), "confidence", "1.00");
                                    status("Terdeteksi langkah lawan: "
                                            + om.uci().toUpperCase() + " (frame verifikasi, 64/64)");
                                }
                            } else {
                                // 2 ply dalam satu frame tak bisa dijelaskan secara unik:
                                // jangan serap baseline / jangan tebak; minta FEN otoritatif.
                                awaitingBoard = false;
                                pendingPlayMove = null;
                                playRetryStage = 0;
                                stableCandidate = null;
                                stableCount = 0;
                                status("Verifikasi tak cocok satu langkah/balasan legal (okupansi "
                                        + BoardDetector.occupancyMatch(occ, after) + "/64) → minta FEN");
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
                        lastOcc = occ;
                        stableCandidate = null;
                        stableCount = 0;
                        status("Gestur gagal mengubah papan; minta resync FEN dari STB");
                        send("desync", "observed", mv != null ? mv.uci() : "");
                        return;
                    }
                } else stableCount = 0;
                return;
            }

            // Arbiter okupansi penuh 64 petak: cocokkan langsung dengan state otoritatif.
            int match = BoardDetector.occupancyMatch(occ, state);
            if (match == 64) {
                // Papan sinkron; serap highlight/overlay ke baseline.
                // Heartbeat get_fen menjaga sinkronisasi bila ada langkah terlewat.
                if (System.currentTimeMillis() - lastFenCheckAt > 45000) {
                    requestAuthoritativeFen();
                }
                lastSig = sig;
                lastOcc = occ;
                stableCandidate = null;
                stableCount = 0;
                return;
            }

            ChessRules.Move chosen = uniqueMoveFromOccupancy(state, occ);
            if (chosen != null) {
                String uci = chosen.uci();
                if (uci.equals(stableCandidate)) stableCount++;
                else { stableCandidate = uci; stableCount = 1; }
                if (stableCount >= 2) {
                    char mover;
                    synchronized (lock) {
                        mover = state.board[chosen.from];
                        state.apply(chosen);
                    }
                    if (mover != ChessRules.EMPTY)
                        setAgentSide(ChessRules.isWhite(mover) ? "b" : "w");
                    lastSig = sig;
                    lastOcc = occ;
                    stableCandidate = null;
                    stableCount = 0;
                    status("Terdeteksi langkah lawan: " + chosen.uci().toUpperCase()
                            + " (okupansi deterministik, 64/64)");
                    send("opponent_move", "uci", chosen.uci(), "fen", currentFen(),
                            "confidence", "1.00");
                }
            } else {
                // Ambigu / tak cocok tepat satu langkah legal: JANGAN menebak dan
                // JANGAN menelan perubahan ke baseline. Minta FEN otoritatif dari STB
                // (cooldown 8 dtk); resync akan menyetel ulang state + baseline.
                stableCandidate = null;
                stableCount = 0;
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
