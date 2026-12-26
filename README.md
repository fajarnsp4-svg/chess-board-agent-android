# Chess Board Agent (Android, non-root)

APK agen catur **tanpa root** untuk mendeteksi papan & langkah di app catur lain (lintas app), lalu mengeksekusi langkah balasan lewat gestur aksesibilitas. Dirancang bekerja bersama **STB sebagai agent bridge** antara perangkat arena (iQOO non-root / Mi 17) dan engine (Stockfish di STB atau via ADB di Mi 17).

Versi: **1.0.2** (`versionCode 3`), `arm64-v8a`, `minSdk 26`, `targetSdk 34`.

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
4. **Buka app catur yang menampilkan papan** (biarkan tetap di layar). Kalibrasi bisa dilakukan dua cara:
   - **Otomatis**: agen mendeteksi sudut papan dari frame langsung (stabil 2 frame) dan mempelajari template memakai FEN dari STB (`get_fen`). Atau tekan tombol mengambang **「Auto-kalibrasi」** di pojok kanan atas untuk memicu sekarang. Status akan menampilkan `Auto-kalibrasi OK`.
   - **Manual 4 sudut** (paling akurat): dari app catur, tekan tombol mengambang **「Kalibrasi 4 sudut」** → tap **TL → TR → BR → BL** (atau tekan **「Auto-detect sudut」** lalu koreksi lingkaran merah) → periksa FEN yang terlihat → **「Simpan & latih template」**.
   > Tombol **「3. Kalibrasi 4 sudut papan」** di MainActivity tidak membuka kalibrasi langsung, karena saat itu yang tertangkap adalah layar agen sendiri. Gunakan tombol mengambang dari dalam app catur.
5. Agen mendeteksi langkah lawan → STB menghitung balasan → agen men-drag bidak.

Catatan sisi: orientasi (Putih/Hitam di bawah) juga dipilih otomatis saat auto-kalibrasi dengan membandingkan kualitas kecocokan kedua orientasi; tombol manual tetap bisa dipakai bila deteksi gagal.

## Protokol WebSocket (`/ws`, JSON)

| Arah | Pesan | Isi |
| --- | --- | --- |
| HP → STB | `hello` / `get_fen` | `role`, `fen`, `side` / minta FEN terkini untuk auto-kalibrasi |
| HP → STB | `opponent_move` | `uci`, `fen` (setelah langkah lawan), `confidence` |
| HP → STB | `played` / `status` / `desync` / `error` | diagnostik; `desync` memicu `resync` |
| STB → HP | `play` | `uci` langkah yang harus dijalankan agen |
| STB → HP | `resync` / `fen` | `fen` paksa / FEN untuk auto-kalibrasi |
| STB → HP | `calibrate` | picu auto-kalibrasi (opsional `fen`) |

HTTP di port sama: `GET /state`, `POST /play` dengan `{"uci":"e2e4"}`. Koneksi `ws://.../ws?role=engine` bisa dipakai perangkat/APK engine eksternal (mengirim `{"type":"bestmove","uci":"..."}`).

## Opsi lanjutan: engine = APK `com.fajar.catur` di Mi 17 (WebView + Stockfish 19 Full)

Karena `fajarnsp4-svg/chess-vs-cpu-android` berbasis WebView dan build terpasangnya ber-flag `DEBUGGABLE`, STB bisa mengendalikannya **langsung lewat Chrome DevTools Protocol (CDP)** tanpa vision dan tanpa gesture di Mi 17:

```text
[iQOO: APK agen] --opponent_move--> [STB] --CDP Runtime.evaluate--> [Mi 17: com.fajar.catur]
       ◀────────────── play <bestmove> ──────────────┘  (Stockfish 19 Full di dalam app)
```

`stb/mi17_webview_bridge.py` (stdlib Python) melakukan:
- temukan socket `webview_devtools_remote_<pid>` → `adb forward` → WS CDP ke halaman `appassets.androidplatform.net/assets/index.html`;
- `setup --side w|b`: set `#side` + `resetGame()` (papan awal + sisi);
- `feed <uci>`: panggil `doPlayerMove(m)` dengan legal move dari `engine.js`, lalu tunggu `caturGames[0].moves` mencatat balasan `mover === cpuSide` → kembalikan `bestmove` UCI;
- `state` / `serve` (JSON per baris via stdin untuk integrasi dengan `bridge.py`).

**Pemetaan sisi:** di `com.fajar.catur`, `playerSide` = sisi yang langkahnya di-*feed* (yaitu bot lawan yang terdeteksi di iQOO), `cpuSide` = sisi engine yang membalas (sisi agen iQOO). Jadi kalau agen iQOO main Putih, set `setup --side b`.

**Batasan penting dari kode app:** `MainActivity.onPause()` mengirim `stop` ke Stockfish dan `window.onAppPause()` membatalkan pencarian saat app masuk background. Jadi `com.fajar.catur` **harus tetap foreground** saat menunggu `bestmove` (bisa pakai `--launch`, atau patch app agar tidak stop saat di-daemonkan). Flag `DEBUGGABLE` juga wajib; kalau nanti pakai build release, tambahkan `setWebContentsDebuggingEnabled(true)` di `MainActivity` atau ganti ke bridge HTTP langsung di repo app tersebut.

## Build & pengujian

CI GitHub Actions (`.github/workflows/build-apk.yml`):
- `gradle testDebugUnitTest` — regresi aturan catur: perft start (20/400/8902), Kiwipete (48/2039), en passant/promosi (14/191/2812), rokade UCI, Fool's Mate.
- `gradle assembleDebug` — APK arm64-v8a dengan OpenCV 4.9 + OkHttp.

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
| `.../BoardDetector.java` | warp perspektif, fitur petak, 14 prototipe, deteksi, auto-deteksi 4 sudut |
| `.../ChessRules.java` | FEN, legal moves, perft, UCI (murni Java) |
| `.../AgentController.java` | state machine deteksi + WebSocket + eksekusi |
| `.../AgentAccessibilityService.java` | `dispatchGesture` tap/drag |
| `.../CalibrationActivity.java` | tap 4 sudut + latih template dari FEN |
| `.../AgentSettings.java`, `OverlayController.java` | preferensi & tombol mengambang |
| `stb/bridge.py` | agent bridge WebSocket + UCI + ADB (stdlib Python) |
| `stb/mi17_webview_bridge.py`, `stb/mi17_engine_loop.py` | CDP WebView + loop otomatis iQOO ↔ STB ↔ Mi 17 |
| `app/src/test/.../ChessRulesTest.java` | tes perft & UCI |
