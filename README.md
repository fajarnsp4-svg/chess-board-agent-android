# Chess Board Agent (Android, non-root)

APK agen catur **tanpa root** yang membaca papan dari layar app catur lain (lintas app), membuktikan langkah lawan dari okupansi fisik 64 petak, lalu mengeksekusi langkah balasan lewat gestur aksesibilitas. Bekerja bersama **STB agent bridge** dan (untuk CPU-vs-CPU) **Mi 17** yang menjalankan `com.fajar.catur` (WebView + Stockfish 19 Full).

Versi: **1.0.56** (`versionCode 58`), `arm64-v8a`, `minSdk 26`, `targetSdk 33`.
Rilis & APK: https://github.com/fajarnsp4-svg/chess-board-agent-android/releases

> **Dokumentasi lengkap seluruh sistem (agen iQOO, agen STB, agen Mi 17, operasional & pengembangan) terkumpul di satu folder: [`stb/docs/README.md`](stb/docs/README.md)** — identik dengan `/root/opencode/chess-agent/docs/` di STB, memudahkan sesi chat OpenCode lain melanjutkan pengembangan.

## Arsitektur

```text
[iQOO: app catur + APK agen]                 [STB: stb/bridge.py :8765]              [Mi 17: com.fajar.catur]
  MediaProjection → frame                      otoritas FEN + quad + viewSide           WebView + Stockfish 19
  OpenCV kanal B → okupansi 64/64   --ws-->    bukti transisi legal 1 ply   <--CDP-->   playerSide / cpuSide
  AccessibilityService (drag)      <--play--   POST /play dari engine-loop  --UCI-->    bestmove
```

- **iQOO (non-root, tanpa ADB)**: agen mengubah 4 sudut papan (quad otoritatif dari STB) ke grid 8×8, membaca okupansi deterministik 64/64 memakai kanal B + Laplacian (identik dengan `BoardDetector.occFromBlue`), lalu mencocokkan papan teramati ke **satu langkah legal** dari FEN. Rokade, en passant, dan promosi terwakili otomatis; tidak bergantung pada OCR atau animasi.
- **STB**: satu sumber kebenaran FEN, geometri (`quad`), dan orientasi (`viewSide`). FEN otoritatif hanya berubah lewat bukti okupansi fisik 64/64, dipersistenkan ke `bridge_state.json` agar restart tidak kehilangan riwayat. `calibrate` dikirim sekali per koneksi WS arena baru sehingga instance agen baru selalu menerima quad otoritatif walau kalibrasi sudah tersimpan. Bila highlight skak/last-move meng-corrupt ≤2 petak (mismatch menetap, bukan bidak berbeda warna), bridge **menahan FEN terakhir** dan mengirim `resync` highlight-tolerant ke agen agar baseline-nya segar — tidak menebak langkah baru dari piksel rusak. Bila pola toleran yang sama menetap >6 dtk atau `DESYNC` gestur yang sama berulang ≥2 kali tanpa bukti 64/64, bridge masuk **HOLD**: berhenti memaksa FEN basi/`resync` dan menandai `/state` `hold:true` agar engine loop pause tanpa retry `play`; HOLD lepas otomatis begitu ada bukti fisik 64/64 baru (partai baru). Klaim `opponent_move` yang mengandung langkah pion wajib terbukti di 2 frame berbeda (`PAWN_CONFIRM_WINDOW_S = 12.0`) agar frame mid-animasi double-push (pion 2 kotak terbaca 1 kotak di petak tengah) tak pernah meracuni FEN bridge/WebView; jalur `played`/`self-heal`/`hello` tetap 1 frame 64/64; kandidat ambigu dengan turn bertentangan memicu HOLD, bukan `resync ditahan` selamanya.
- **Mi 17**: `stb/mi17_engine_loop.py` menyinkronkan FEN dari iQOO ke WebView lewat CDP, menjalankan Stockfish 19 Full, lalu meneruskan `bestmove` ke bridge sebagai `POST /play`. `com.fajar.catur` wajib tepat satu instance foreground (`onPause()` mematikan Stockfish); loop memakai `FLAG_ACTIVITY_REORDER_TO_FRONT` agar tidak membuat Activity/WebView duplikat. Sinkron FEN **tidak pernah mengisi `moveHistory` dengan state palsu** (itu memicu false "Remis (pengulangan 3x)" lewat `rebuildSeenPositions()`); fase pembukaan dihitung dari `fullmove_number` lewat `window.__fenPly` yang dipinjamkan hanya selama pemanggilan `sfPlan()`.

## Pemakaian (v1.0.56)

1. **Install / over-install APK** dari rilis GitHub (tanda tangan tetap → tidak perlu uninstall; izin tetap tersimpan). Atau build via **Actions → Build Agent APK** → unduh artifact `chess-board-agent-arm64-apk`.
2. Di STB, bridge + engine loop berjalan otomatis lewat systemd (`stb/chess-bridge.service`, `stb/chess-engine.service`, `Restart=always`, aktif saat boot):
   ```sh
   systemctl status chess-bridge.service chess-engine.service
   ```
   Engine loop **tidur** (`GET /state` → `"agent": false`) selama agen iQOO belum terhubung, sehingga tidak menarik `com.fajar.catur` ke foreground / mengganggu Mi 17. Begitu tombol **Start agen** di iQOO ditekan (WS `hello` → `"agent": true`), loop langsung aktif tanpa start manual; kalau proses mati, systemd menyalakan ulang dalam 2–3 dtk. `chess-engine.service` juga menjalankan `adb-auto -force` sebelum start untuk memastikan ADB wireless Mi 17 tersambung.
   Untuk menjalankan manual (debug): `cd /root/opencode/chess-agent && python3 -u bridge.py --external` lalu `python3 -u mi17_engine_loop.py --bridge http://127.0.0.1:8765`.
   Bridge juga mendukung Stockfish lokal (`--sf /path/stockfish --threads 1 --hash 32 --movetime 2000`) atau engine UCI di Mi 17 (`--adb <target> --sf-remote /data/local/tmp/stockfish`), serta `ws://.../ws?role=engine` untuk bestmove eksternal.
3. Di APK agen:
   - **1. Beri izin (Aksesibilitas + Overlay)**, isi alamat STB (`ws://192.168.50.106:8765/ws`) dan sisi agen bila perlu.
   - **2. Aktifkan tangkap layar** (MediaProjection). Ini **tidak** langsung menjalankan agen.
   - Tekan **「Start agen」** di overlay mengambang: Start sekaligus memicu auto-kalibrasi memakai quad + FEN + `viewSide` otoritatif dari STB, dan paket app catur dipelajari otomatis. Tidak ada kalibrasi 4 sudut, tombol Auto-kalibrasi terpisah, atau pemilih app catur manual.
   - Overlay **「Start agen」/「Stop agen」** tetap tampil setelah Stop; Stop hanya menghentikan agen, bukan menutup tangkap layar. Tombol **「×」** di sampingnya menyembunyikan overlay (keputusan dipersistensi, tidak muncul lagi saat `onResume`/Start); tampilkan kembali lewat centang **「Tombol mengambang (overlay)」** di MainActivity.
4. Buka app catur di iQOO dan biarkan di layar. Agen mendeteksi langkah lawan → STB/mi17_engine_loop menghitung balasan → agen men-drag bidak.

## Protokol WebSocket (`/ws`, JSON)

| Arah | Pesan | Isi |
| --- | --- | --- |
| HP → STB | `hello` | `role`, `fen`, `side`, `calibrated`, `quad`, `viewSide` |
| HP → STB | `get_fen` | minta FEN otoritatif |
| HP → STB | `opponent_move` | `uci`, `fen` (sesudah langkah lawan), `confidence` |
| HP → STB | `played` / `status` / `error` / `desync` | bukti eksekusi & diagnostik; `desync` memicu `resync` |
| STB → HP | `play` | `uci` langkah yang harus dijalankan agen (termasuk replay sekali saat hello) |
| STB → HP | `resync` / `fen` / `side` | FEN otoritatif paksa & sisi agen |
| STB → HP | `calibrate` | `quad`, `fen`, `side`, `viewSide` otoritatif (sekali per koneksi arena baru) |
| STB → HP | `snapshot` / `diag` | minta frame baru / diagnostik |

HTTP di port yang sama: `GET /state`, `POST /play` `{"uci":"e2e4"}`, `POST /side`, `POST /fen` (force only explicitly).

## Opsi engine = APK `com.fajar.catur` di Mi 17 (CDP)

`stb/mi17_webview_bridge.py` (stdlib Python) menemukan socket `webview_devtools_remote_<pid>` milik proses `com.fajar.catur` yang hidup, melakukan `adb forward`, lalu memakai WS CDP ke halaman `appassets.androidplatform.net/assets/index.html`. Fungsi utama: `cmd_state`, `cmd_setup`, `cmd_set_fen`, `cmd_cpu_move`, `cmd_feed`, `cmd_view_side`.

Pemetaan sisi: `playerSide` = sisi lawan yang langkahnya terdeteksi di iQOO, `cpuSide` = sisi agen iQOO / Stockfish yang membalas. Jadi bila agen iQOO main Hitam, `playerSide=w`, `cpuSide=b`.

CLI manual (untuk diagnostik):
```sh
python3 stb/mi17_webview_bridge.py --adb <target> state
python3 stb/mi17_webview_bridge.py --adb <target> setup --side w
python3 stb/mi17_webview_bridge.py --adb <target> feed e7e5
```
`cmd_set_fen()` membatalkan pencarian lama (`gameToken++`, `sfCancel()`, `stopPonderTicker()`) dan menonaktifkan `setTimeout(cpuMove, 300)` dari `restoreLive()` agar tidak ada balasan basi menimpa FEN baru.

## Build & pengujian

CI GitHub Actions (`.github/workflows/build-apk.yml`) pada push `master`/`main`:
- `gradle testDebugUnitTest` — regresi aturan catur: perft start (20/400/8902), Kiwipete (48/2039), en passant/promosi (14/191/2812), rokade UCI, Fool's Mate.
- `gradle assembleDebug` — APK arm64-v8a dengan OpenCV 4.9 + OkHttp, ditandatangani `debug-keystore.p12` yang dikomit agar identitas tanda tangan stabil antar rilis (`6a6c63d3225a837726e20f912475db95e58d6e909c0ab8d7ae2dc0a05d8b11cb`).
- `python3 -m py_compile stb/*.py` — cek sintaks skrip bridge.

## Batasan yang perlu diketahui

- **Waktu berpikir Stockfish**: plafon keras 5 dtk (`MAX_THINK_MS`) dengan early-stop saat 3 kedalaman berturut-turut stabil (≥ `minD`, ≥ `minThinkMs`, spread ≤ 4 cp); ponder 10 dtk (`MAX_PONDER_MS`, 5 dtk di pembukaan) dan tidak dijadwalkan ulang saat lawan standby. Ini perilaku yang disengaja di `com.fajar.catur`, bukan gangguan agen.
- **Foreground Mi 17**: `MainActivity.onPause()` menghentikan Stockfish; `com.fajar.catur` harus tetap foreground dan hanya satu instance saat partai berjalan.
- **Tema & animasi**: klasifier memakai ambang kanal B yang sama dengan APK; mismatch 1–3 petak saat animasi ditahan sebagai transient dan diselesaikan oleh frame berikutnya / self-heal 64/64.
- **Promosi**: agen melakukan drag ke petak tujuan; dialog pilihan bidak belum dipilih otomatis.
- **Anti-otomasi / FLAG_SECURE**: app yang memblokir tangkap layar atau mengabaikan gesture aksesibilitas tidak bisa dikontrol.
- **Satu sumber kebenaran**: FEN otoritatif dipegang STB dari bukti fisik 64/64; bila keluar sinkron, `desync` → `resync` otomatis.
- **Keandalan loop tangkap (v1.0.56)**: watchdog `takeScreenshot()` dijadwalkan **independen** di `shotHandler` dengan nomor generasi (`shotSeq`), sehingga callback yang mandek >2,2 dtk (OriginOS/Android 14 saat transisi UI/partai baru) tidak lagi mengunci loop frame 40+ dtk atau selamanya; callback terlambat diabaikan agar tidak ada loop ganda. Verifikasi gestur `awaitingBoard` juga punya watchdog 12 dtk → `desync` + `get_fen`/`resync`, bukan menunggu diam tanpa batas saat highlight membuat `motion > 0,02`. Ini menghilangkan jeda "Mi 17 diam" yang sebelumnya berasal dari agen iQOO, tanpa mengubah perilaku Stockfish.
- Pakai hanya untuk latihan/analisis di perangkat sendiri; pastikan sesuai aturan app/layanan yang dipakai.

## Struktur

| Path | Isi |
| --- | --- |
| `app/src/main/java/com/fajar/chessagent/MainActivity.java` | izin, alamat STB, status |
| `.../ScreenCaptureService.java` | MediaProjection + ImageReader → frame OpenCV |
| `.../BoardDetector.java` | quad → warp 8×8, klasifikasi kanal B + Laplacian, auto-deteksi |
| `.../ChessRules.java` | FEN, legal moves, perft, UCI (murni Java) |
| `.../AgentController.java` | state machine deteksi + WebSocket + kalibrasi otoritatif + eksekusi |
| `.../AgentAccessibilityService.java` | `dispatchGesture` tap/drag + loop screenshot a11y dengan watchdog independen |
| `.../AgentSettings.java`, `OverlayController.java` | preferensi & overlay persisten Start/Stop |
| `app/src/test/.../BoardDetectorMathTest.java` | tes matematika warp/klasifikasi |
| `stb/bridge.py`, `stb/board_geom.py`, `stb/board_occ.py` | agent bridge WebSocket + otoritas FEN/quad + okupansi 64/64 |
| `stb/diag.py`, `stb/test_end_to_end.py`, `stb/verify_*.py` | diagnostik & verifikasi kalibrasi |
| `stb/mi17_webview_bridge.py`, `stb/mi17_engine_loop.py` | CDP WebView + loop otomatis iQOO ↔ STB ↔ Mi 17 |
| `stb/README.md`, `stb/docs/*.md` | dokumentasi terpusat (iQOO, STB, Mi 17, runbook, pengembangan) — sinkron dengan `/root/opencode/chess-agent/docs/` |
| `stb/chess-bridge.service`, `stb/chess-engine.service` | unit systemd auto-start bridge + engine loop |
| `app/src/test/.../ChessRulesTest.java` | tes perft & UCI |
