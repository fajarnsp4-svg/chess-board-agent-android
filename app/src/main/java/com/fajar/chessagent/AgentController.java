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
    private volatile BoardDetector.Prototypes protos;
    private final Object lock = new Object();
    private ChessRules state = ChessRules.start();
    private long lastStatusAt = 0;

    private AgentController(Context ctx, String url, boolean whiteBottom) {
        this.app = ctx.getApplicationContext();
        this.stbUrl = url;
        this.whiteBottom = whiteBottom;
    }

    public static void setStatusListener(StatusListener l) {
        statusListener = l;
    }

    public static void status(String s) {
        final String msg = "[" + java.text.SimpleDateFormat.getInstance().format(new java.util.Date()) + "] " + s;
        MAIN.post(() -> {
            StatusListener l = statusListener;
            if (l != null) l.onStatus(msg);
        });
    }

    public static synchronized void start(Context ctx, String url, boolean whiteBottom) {
        if (instance != null) instance.stop();
        AgentSettings.setStbUrl(ctx, url);
        AgentSettings.setWhiteBottom(ctx, whiteBottom);
        instance = new AgentController(ctx, url, whiteBottom);
        instance.running = true;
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
            synchronized (c.lock) {
                c.protos = p;
                c.state = ChessRules.fromFen(fen);
                c.awaitingBoard = false;
            }
            c.send("hello", "fen", c.state.toFen(), "side", c.whiteBottom ? "w" : "b");
            status("Kalibrasi OK (" + fen + ")");
            return true;
        } catch (Throwable t) {
            status("Kalibrasi gagal: " + t.getMessage());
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
                    sendRaw("{\"type\":\"hello\",\"fen\":\"" + currentFen() + "\","
                            + "\"side\":\"" + (whiteBottom ? "w" : "b") + "\"}");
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
                case "resync": {
                    String fen = o.optString("fen", "");
                    if (!fen.isEmpty()) {
                        synchronized (lock) {
                            state = ChessRules.fromFen(fen);
                            awaitingBoard = false;
                        }
                        status("Resync FEN dari STB: " + fen);
                    }
                    break;
                }
                case "calibrate": {
                    Intent i = new Intent(app, CalibrationActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(i);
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
        float[] from, to;
        synchronized (lock) {
            move = state.parseUci(uci);
            if (move == null) {
                status("Ditolak: " + uci + " bukan langkah legal");
                send("error", "message", "illegal move: " + uci);
                return;
            }
            from = AgentSettings.squareCenterInDisplay(app, move.from, whiteBottom);
            to = AgentSettings.squareCenterInDisplay(app, move.to, whiteBottom);
            state.apply(move);
            awaitingBoard = true;
        }
        if (from == null || to == null) {
            status("Kalibrasi belum ada; tidak bisa eksekusi " + uci);
            return;
        }
        if (!AgentAccessibilityService.isEnabled()) {
            status("Aksesibilitas belum aktif; aktifkan di Setelan → Aksesibilitas");
            send("error", "message", "accessibility disabled");
            return;
        }
        // Promosi: app catur umumnya membuka dialog; default gestur drag ke petak tujuan
        // (jika butuh pilihan menteri, sesuaikan lewat overlay/kalibrasi app target).
        boolean ok = AgentAccessibilityService.performDrag(from[0], from[1], to[0], to[1]);
        status("Eksekusi " + uci.toUpperCase() + " " + (int) from[0] + "," + (int) from[1]
                + " → " + (int) to[0] + "," + (int) to[1] + (ok ? " (gestur OK)" : " (gestur GAGAL)"));
        send("played", "uci", uci, "fen", currentFen(), "ok", String.valueOf(ok));
    }

    private static boolean sameBoard(char[] a, char[] b) {
        for (int i = 0; i < 64; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private void processFrame(Mat rgba, int w, int h) {
        BoardDetector.Prototypes p = protos;
        float[] screen = AgentSettings.screenCorners(app);
        if (p == null || screen == null || screen.length != 8) return;

        float[] logical = AgentSettings.logicalCorners(screen, whiteBottom);
        int cw = AgentSettings.captureWidth(app), ch = AgentSettings.captureHeight(app);
        if (cw > 0 && ch > 0 && (cw != w || ch != h)) {
            for (int i = 0; i < 8; i += 2) {
                logical[i] = logical[i] * w / cw;
                logical[i + 1] = logical[i + 1] * h / ch;
            }
        }

        BoardDetector.Observation obs = BoardDetector.detect(rgba, logical, p);
        synchronized (lock) {
            if (obs.confidence < MIN_CONFIDENCE) {
                long now = System.currentTimeMillis();
                if (now - lastStatusAt > 2000) {
                    lastStatusAt = now;
                    status("Keyakinan deteksi rendah: " + String.format("%.2f", obs.confidence));
                }
                return;
            }
            if (awaitingBoard) {
                if (sameBoard(obs.board, state.board)) {
                    awaitingBoard = false;
                    status("Papan cocok setelah eksekusi");
                }
                return;
            }
            if (sameBoard(obs.board, state.board)) return;

            // Cari satu-satunya langkah legal yang menghasilkan papan teramati
            java.util.List<ChessRules.Move> matches = new java.util.ArrayList<>();
            for (ChessRules.Move m : state.legalMoves()) {
                ChessRules n = state.copy();
                n.apply(m);
                if (sameBoard(n.board, obs.board)) matches.add(m);
            }
            if (matches.size() == 1) {
                ChessRules.Move m = matches.get(0);
                state.apply(m);
                awaitingBoard = true;
                String fen = state.toFen();
                status("Terdeteksi langkah lawan: " + m.uci().toUpperCase()
                        + " (conf " + String.format("%.2f", obs.confidence) + ")");
                send("opponent_move", "uci", m.uci(), "fen", fen,
                        "confidence", String.format("%.2f", obs.confidence));
            } else if (matches.size() > 1) {
                status("Papan ambigu (" + matches.size() + " kandidat), menunggu frame stabil");
            } else {
                long now = System.currentTimeMillis();
                if (now - lastStatusAt > 2000) {
                    lastStatusAt = now;
                    status("Papan tak cocok dengan legal move → kemungkinan desync");
                    send("desync", "observed", obs.boardPlacement(), "expected", state.toFen());
                }
            }
        }
    }
}
