# Chess Board Agent (Android, non-root)

APK agen catur **tanpa root** untuk mendeteksi papan & langkah di app catur lain (lintas app), lalu mengeksekusi langkah balasan lewat gestur aksesibilitas. Dirancang bekerja bersama **STB sebagai agent bridge** antara perangkat arena (iQOO non-root / Mi 17) dan engine (Stockfish di STB atau via ADB di Mi 17).

Versi: **1.0.0** (`versionCode 1`), `arm64-v8a`, `minSdk 26`, `targetSdk 34`.

## Cara kerja

```text
[App catur di HP, non-root]
   |  (1) MediaProjection → frame layar
   v
[APK Chess Board Agent]
   |  (2) OpenCV: 4 sudut → warp 8x8 → classifikasi 64 petak
   |  (3) cocokkan papan teramati ke SATU langkah legal dari FEN
   |  (4) kirim JSON lewat WebSocket LAN
   v
[STB: stb/bridge.py]  ← agent bridge
   |  (5) UCI ke Stockfish (lokal di STB atau ADB ke Mi 17)
   |  (6) kirim {"type":"play","uci":"..."}
   v
[APK Chess Board Agent]
   |  (7) AccessibilityService.dispatchGesture (drag asal→tujuan)
   v
[App catur] menjalankan bidak
```

Kenapa cocok ke langkah legal (bukan sekadar diff piksel): dari FEN saat ini, bangkitkan semua legal move, terapkan satu per satu, bandingkan 64 petak hasilnya dengan papan teramati. Rokade, en passant, dan promosi otomatis terwakili; tidak perlu mengenali animasi atau highlight.

Template bidak dipelajari dari **1 frame posisi awal yang FEN-nya diketahui** (14 prototipe: kosong terang/gelap + 6 putih + 6 hitam per jenis bidak), sehingga adaptif terhadap tema papan tanpa dataset latihan.

## Izin (semua disetujui user, tanpa root)
| Izin | Fungsi |
| --- | --- |
| MediaProjection (tombol “Aktifkan tangkap layar”) | melihat layar / papan |
| AccessibilityService (`canPerformGestures`) | tap/drag bidak di app target |
| SYSTEM_ALERT_WINDOW (opsional) | tombol mengambang Kalibrasi / Stop |
| INTERNET | WebSocket ke STB di LAN (`ws://IP:8765/ws`) |
| FOREGROUND_SERVICE + `FOREGROUND_SERVICE_MEDIA_PROJECTION` | menjaga capture tetap hidup |

## Setup

1. **Build APK**: tab **Actions → Build Agent APK** → unduh artifact `chess-board-agent-arm64-apk`, install di HP (iQOO/Mi 17, non-root boleh).
2. **Jalankan bridge di STB**:
   ```sh
   python3 stb/bridge.py --sf /root/stockfish/stockfish --threads 1 --hash 32 --movetime 2000
   # atau engine di Mi 17 lewat ADB:
   python3 stb/bridge.py --adb 100.102.251.34:45405 --sf-remote /data/local/tmp/stockfish
   # atau tanpa engine (kontrol manual):
   python3 stb/bridge.py --external
   ```
3. Di APK: **1. Beri izin** (Aksesibilitas + Overlay), isi alamat STB, pilih sisi (Putih / Hitam), lalu **2. Aktifkan tangkap layar & mulai**.
4. Buka app catur, mulai partai baru, kembali ke agen, tekan **3. Kalibrasi 4 sudut papan**: tap sudut **TL → TR → BR → BL** pada frame beku, isi FEN posisi frame itu (default = posisi awal), simpan.
5. Kembali ke app catur. Agen mendeteksi langkah lawan → STB menghitung balasan → agen men-drag bidak.

Catatan sisi: pilih **Hitam** bila papan diputar 180° (hitam di bawah); kalibrasi otomatis memetakan sudut ke [a8, h8, h1, a1].

## Protokol WebSocket (`/ws`, JSON)

| Arah | Pesan | Isi |
| --- | --- | --- |
| HP → STB | `hello` | `role`, `fen`, `side` |
| HP → STB | `opponent_move` | `uci`, `fen` (setelah langkah lawan), `confidence` |
| HP → STB | `played` / `status` / `desync` / `error` | diagnostik; `desync` memicu `resync` |
| STB → HP | `play` | `uci` langkah yang harus dijalankan agen |
| STB → HP | `resync` | `fen` paksa |
| STB → HP | `calibrate` | buka ulang UI kalibrasi |

HTTP di port sama: `GET /state`, `POST /play` dengan `{"uci":"e2e4"}`. Koneksi `ws://.../ws?role=engine` bisa dipakai perangkat/APK engine eksternal (mengirim `{"type":"bestmove","uci":"..."}`).

## Build & pengujian

CI GitHub Actions (`.github/workflows/build-apk.yml`):
- `gradle testDebugUnitTest` — regresi aturan catur: perft start (20/400/8902), Kiwipete (48/2039), en passant/promosi (14/191/2812), rokade UCI, Fool's Mate.
- `gradle assembleDebug` — APK arm64-v8a dengan OpenCV 4.10 + OkHttp.

## Batasan yang perlu diketahui
- **Tema & animasi**: template dipelajari dari 1 frame; highlight langkah terakhir/efek kuat bisa menurunkan confidence (ambang `MIN_CONFIDENCE = 0.55`). Kalibrasi ulang saat tema/orientasi berubah.
- **Promosi**: agen melakukan drag ke petak tujuan; bila app target memunculkan dialog pilihan bidak, perlu penyesuaian gestur tambahan (belum otomatis memilih jenis promosi).
- **Anti-otomasi / FLAG_SECURE**: app yang memblokir tangkap layar atau mengabaikan gesture aksesibilitas tidak bisa dikontrol.
- **Satu sumber kebenaran**: FEN dipegang bersama oleh agen dan bridge; bila keduanya keluar sinkron, `desync` → `resync` dicoba otomatis, atau kalibrasi ulang manual.
- Pakai hanya untuk latihan/analisis di perangkat sendiri; pastikan sesuai aturan app/layanan yang dipakai.

## Struktur

| Path | Isi |
| --- | --- |
| `app/src/main/java/com/fajar/chessagent/MainActivity.java` | izin, koneksi STB, status |
| `.../ScreenCaptureService.java` | MediaProjection + ImageReader → frame OpenCV |
| `.../BoardDetector.java` | warp perspektif, fitur petak, 14 prototipe, deteksi |
| `.../ChessRules.java` | FEN, legal moves, perft, UCI (murni Java) |
| `.../AgentController.java` | state machine deteksi + WebSocket + eksekusi |
| `.../AgentAccessibilityService.java` | `dispatchGesture` tap/drag |
| `.../CalibrationActivity.java` | tap 4 sudut + latih template dari FEN |
| `.../Settings.java`, `OverlayController.java` | preferensi & tombol mengambang |
| `stb/bridge.py` | agent bridge WebSocket + UCI + ADB (stdlib Python) |
| `app/src/test/.../ChessRulesTest.java` | tes perft & UCI |
