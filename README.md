# Chess Board Agent (Android, non-root)

APK agen catur **tanpa root** yang membaca papan dari layar app catur lain, membuktikan langkah lawan dari okupansi fisik 64 petak, lalu mengeksekusi langkah balasan lewat gestur aksesibilitas. Bekerja bersama **STB agent bridge** dan **Mi 17** yang menjalankan `com.fajar.catur` (WebView + Stockfish 19 Full).

Versi: **1.0.63** (`versionCode 64`), `arm64-v8a`, `minSdk 26`, `targetSdk 33`.
Rilis & APK: https://github.com/fajarnsp4-svg/chess-board-agent-android/releases

> `main` dan `master` adalah satu jalur yang sama. Tag `archive/stale-main-68af686` menyimpan rilis v1.0.61 yang dibangun dari source lama (basis v1.0.42, `versionCode 45`) dan tidak dipakai.

> Dokumentasi lengkap seluruh sistem: [`stb/docs/README.md`](stb/docs/README.md) (salinan identik di `/root/opencode/chess-agent/docs/`).

## Arsitektur

```text
[iQOO: app catur + APK agen]                 [STB: stb/bridge.py :8765]              [Mi 17 192.168.50.218: com.fajar.catur]
  MediaProjection → frame                      otoritas FEN + quad + viewSide           WebView + Stockfish 19
  OpenCV kanal B+R → okupansi 64/64 --ws-->    bukti transisi legal 1 ply   <--WS CDP langsung (:9239, modul KSU)-->  playerSide / cpuSide
  AccessibilityService (drag)      <--play--   POST /play dari mi17_engine_loop.py -->  bestmove
```

- **iQOO (non-root)**: agen memetakan 4 sudut papan (quad otoritatif dari STB) ke grid 8×8, membaca okupansi deterministik 64/64 memakai kanal B + Laplacian dengan konfirmasi kanal R (identik dengan `BoardDetector.occFromBlue`), lalu mencocokkan papan teramati ke **satu langkah legal** dari FEN. Rokade, en passant, dan promosi terwakili otomatis; tidak bergantung pada OCR atau animasi.
- **STB**: satu sumber kebenaran FEN, geometri (`quad`), dan orientasi (`viewSide`). FEN otoritatif hanya berubah lewat bukti okupansi fisik 64/64, dipersistenkan ke `bridge_state.json`. Sejak v1.0.63, **settling ada di APK** (2 screenshot `previewSeq` berbeda okupansi identik), dan APK meng-upload frame pembuktinya lewat `POST /frame` dengan header `X-Frame-Seq` sebelum mengirim `played`/`opponent_move` membawa `seq` yang sama; STB memverifikasi langsung dari cache frame itu tanpa round-trip `snapshot` maupun gerbang settling tambahan. `calibrate` dikirim hanya bila agen belum terkalibrasi / quad atau orientasi basi / FEN tak terbukti 64/64; bila ditahan saat `hello` karena FEN disk belum 64/64, calibrate dikirim sekali segera setelah `resync` membuktikan 64/64 dan `POST /play` ditahan sampai saat itu. Mismatch menetap ≤2 petak akibat highlight ditahan sebagai HOLD highlight-tolerant; state otoritatif tidak ditebak dari frame <64/64.
- **Mi 17**: `stb/mi17_engine_loop.py` menyinkronkan FEN dari iQOO ke WebView lewat WS CDP langsung, menjalankan Stockfish 19 Full, lalu meneruskan `bestmove` ke bridge sebagai `POST /play`. `com.fajar.catur` wajib tepat satu instance foreground (`onPause()` mematikan Stockfish); sinkron FEN tidak pernah mengisi `moveHistory` dengan state palsu, dan fase pembukaan dihitung dari `fullmove_number` lewat `window.__fenPly` yang dipinjamkan hanya selama `sfPlan()`.

## Pemakaian (v1.0.63)

1. **Install / over-install APK** dari rilis GitHub (tanda tangan tetap → izin tetap tersimpan). Atau build via **Actions → Build Agent APK** → unduh artifact `chess-board-agent-arm64-apk`.
2. Di STB, bridge + engine loop berjalan otomatis lewat systemd (`stb/chess-bridge.service`, `stb/chess-engine.service`, `Restart=always`, aktif saat boot):
   ```sh
   systemctl status chess-bridge.service chess-engine.service
   ```
   Engine loop tidur (`GET /state` → `"agent": false` atau `"hold": true`) selama agen iQOO belum terhubung. Begitu tombol **「Start agen」** di iQOO ditekan (WS `hello` → `"agent": true`), loop langsung aktif. Untuk menjalankan manual: `cd /root/opencode/chess-agent && python3 -u bridge.py --external` lalu `python3 -u mi17_engine_loop.py --direct auto --bridge http://127.0.0.1:8765`. Bridge juga mendukung Stockfish lokal (`--sf /path/stockfish --threads 1 --hash 32 --movetime 2000`) serta `ws://.../ws?role=engine` untuk bestmove eksternal.
3. Di APK agen:
   - **1. Beri izin (Aksesibilitas + Overlay)**, isi alamat STB (`ws://192.168.50.106:8765/ws`) dan sisi agen bila perlu.
   - **2. Aktifkan tangkap layar** (MediaProjection). Ini tidak langsung menjalankan agen.
   - Tekan **「Start agen」** di overlay mengambang: Start sekaligus memicu auto-kalibrasi instan memakai quad + FEN + `viewSide` otoritatif dari STB, dan paket app catur dipelajari otomatis.
   - Overlay **「Start agen」/「Stop agen」** tetap tampil setelah Stop; **「×」** menyembunyikan overlay (tampilkan kembali lewat centang **「Tombol mengambang (overlay)」** di MainActivity).
4. Buka app catur di iQOO dan biarkan di layar. Agen mendeteksi langkah lawan → STB/mi17_engine_loop menghitung balasan → agen men-drag bidak.

## Protokol WebSocket (`/ws`, JSON)

| Arah | Pesan | Isi |
| --- | --- | --- |
| HP → STB | `hello` | `role`, `fen`, `side`, `calibrated`, `quad`, `viewSide` |
| HP → STB | `get_fen` | minta FEN otoritatif |
| HP → STB | `opponent_move` | `uci`, `fen` (sesudah langkah lawan), `confidence`, `seq` (v1.0.63: `previewSeq` frame pembuktinya) |
| HP → STB | `played` / `status` / `error` / `desync` | bukti eksekusi & diagnostik; `played` juga membawa `seq`; `desync` memicu `resync` |
| STB → HP | `play` | `uci` langkah yang harus dijalankan agen (replay sekali saat hello, hanya pada reconnect terkalibrasi & bestmove < 20 dtk) |
| STB → HP | `resync` / `fen` / `side` | FEN otoritatif paksa & sisi agen |
| STB → HP | `calibrate` | `quad`, `fen`, `side`, `viewSide` otoritatif (bila agen belum terkalibrasi / quad atau orientasi basi) |
| STB → HP | `snapshot` / `diag` | minta upload ulang `lastFrame` cache (frame basi / diagnostik), bukan settling |

HTTP di port yang sama: `GET /state`, `POST /play` `{"uci":"e2e4"}`, `POST /side`, `POST /fen`, serta `POST /frame` (byte JPEG q72 + header `X-Frame-Seq` dari APK v1.0.63).

## Opsi engine = APK `com.fajar.catur` di Mi 17 (WS CDP langsung)

Modul KernelSU Next **`mi17_cdp_direct`** (`/data/adb/modules/mi17_cdp_direct/`) menjalankan biner statis `bin/cdp_direct` tanpa log yang mendengar TCP `:9239` dan meneruskan WS ke `@webview_devtools_remote_<pid>` milik `com.fajar.catur` (di-resolve ulang per koneksi dari `/proc/net/unix` + `/proc/<pid>/cmdline`). Kontrol daemon lewat `ctl.sh` (`start|stop|restart|status|boot|autostart-on|autostart-off|toggle`), WebUI modul, atau tombol Action; endpoint kontrol `/__ctl/ping`, `/__ctl/fg`, `/__ctl/act_count`, `/__ctl/launch`. STB menemukan host lewat `MI17_CDP_HOST` → cache `.cdp_direct_host` → Tailscale `100.102.251.34` → LAN `192.168.50.218` → ARP MAC `ba:fc:09:00:7a:8b`. CDP WS tidak terenkripsi → LAN/Tailscale saja.

`stb/mi17_webview_bridge.py` (stdlib Python) memakai WS CDP ke halaman `appassets.androidplatform.net/assets/index.html`. Fungsi utama: `discover_direct_host`, `cmd_state`, `cmd_setup`, `cmd_set_fen`, `cmd_cpu_move`, `cmd_feed`, `cmd_view_side`, `ctl_fg`/`ctl_act_count`/`ctl_launch`.

Pemetaan sisi: `playerSide` = sisi lawan yang langkahnya terdeteksi di iQOO, `cpuSide` = sisi agen iQOO / Stockfish yang membalas. Bila agen iQOO main Hitam, `playerSide=w`, `cpuSide=b`.

```sh
python3 stb/mi17_webview_bridge.py --direct auto state
python3 stb/mi17_webview_bridge.py --direct auto setup --side w
python3 stb/mi17_webview_bridge.py --direct auto feed e7e5
```

`cmd_setup()` dilewati bila `playerSide` cocok **dan** FEN WebView sama dengan FEN bridge / tepat 1 langkah CPU di depannya; delay 12 dtk pembuka CPU hanya saat agen Putih. `cmd_set_fen()` membatalkan pencarian lama (`gameToken++`, `sfCancel()`, `stopPonderTicker()`) agar tidak ada balasan basi menimpa FEN baru. `ensure_foreground()` memakai `/__ctl/launch` (`FLAG_ACTIVITY_REORDER_TO_FRONT` + `--windowingMode 1`).

## Build & pengujian

CI GitHub Actions (`.github/workflows/build-apk.yml`) pada push `main`/`master`:
- `gradle testDebugUnitTest` — regresi aturan catur: perft start (20/400/8902), Kiwipete (48/2039), en passant/promosi (14/191/2812), rokade UCI, Fool's Mate, klasifikasi warna highlight.
- `gradle assembleDebug` — APK arm64-v8a dengan OpenCV 4.9 + OkHttp, ditandatangani `debug-keystore.p12` yang dikomit agar identitas tanda tangan stabil antar rilis (`6a6c63d3225a837726e20f912475db95e58d6e909c0ab8d7ae2dc0a05d8b11cb`), lalu diunggah sebagai artifact `chess-board-agent-arm64-apk`.

## Riwayat rilis

| Versi | Perubahan |
| --- | --- |
| v1.0.56 | Watchdog `takeScreenshot` independen (`shotSeq`, 2,2 dtk) + watchdog `awaitingBoard` 12 dtk |
| v1.0.57–v1.0.59 | Konfirmasi kanal R pada klasifikasi bidak hitam, final `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90` → highlight skak tak membalik warna bidak |
| v1.0.60 | Auto-kalibrasi instan saat `Start agen` (tanpa delay 3,4 dtk) |
| v1.0.61 (arsip) | Drag 650→200 ms; rilis ini keliru dibangun dari basis v1.0.42 (`versionCode 45`), bukan kelanjutan v1.0.60 → diarsipkan di `archive/stale-main-68af686` |
| v1.0.62 | Por dari v1.0.61 hanya durasi drag 200 ms ke jalur v1.0.60; klasifier warna APK & STB menerima bidak Hitam pada highlight hangat lewat skor `deltaB + 0.75*deltaR < -65` (akar `d8:W/B` → STALL 10:13) |
| STB (`3c0326c`, `3643a52`) | Gerbang settling 2 frame identik untuk `opponent_move` (digantikan v1.0.63); replay `play` saat hello hanya pada reconnect terkalibrasi |
| v1.0.63 + STB | Settling dipindah ke APK: `stableSeq`/`noteStable()` mewajibkan 2 screenshot `previewSeq` berbeda okupansi identik (`stableCount >= 2`), menghilangkan `c8f5` frame perantara gajah `c8→g4`. Frame pembuktinya di-upload `POST /frame` dengan `X-Frame-Seq` sebelum klaim `seq` dikirim; STB menghapus `_opponent_settled()`/`note_frame()`, memakai `wait_frame_seq()` + `X-Frame-Seq` dan mem-pruning `tolerant_destination_flip()` bila basis beda >5 petak. `DET → lawan:` di log bridge 0 dtk (0,6–0,9 dtk dari `phone_t` HP), 0 `DITOLAK settling` |
| STB (`86d1def`, `4bc7c01`) | Perbaiki `UnboundLocalError` `collect()`; hapus konfirmasi pasca-lawan 2–3 frame |
| STB (ketahanan state) | Isolasi state uji (`CHESS_BRIDGE_STATE`/`FRAME`/`READ_ONLY`), gerbang `fen_proven` 64/64 untuk `calibrate` & sinkron Mi 17, `handle_json` tahan exception, `queued_play` lintas disconnect, deteksi `STALL` tanpa play buta |
| STB (`d02abf2`, kalibrasi tertunda) | `calibrate` yang ditahan saat `hello` dikirim sekali pasca-resync 64/64; `POST /play` `held:true` sampai calibrate terkirim (akar `not calibrated` → 3 retry gagal setelah over-install APK) |

Rincian troubleshooting & riwayat akar bug: [`stb/docs/operasional.md`](stb/docs/operasional.md).

## Batasan

- **Waktu berpikir Stockfish**: plafon 5 dtk (`MAX_THINK_MS`) dengan early-stop saat 3 kedalaman stabil (≥ `minD`, ≥ `minThinkMs`, spread ≤ 4 cp); ponder 10 dtk (`MAX_PONDER_MS`, 5 dtk di pembukaan).
- **Foreground Mi 17**: `MainActivity.onPause()` menghentikan Stockfish; `com.fajar.catur` harus tepat satu instance foreground saat partai berjalan.
- **Klasifier (v1.0.62)**: `'B'` bila `deltaB < -40` **dan** (`deltaR < 0` atau `deltaB < -90` atau `deltaB + 0.75*deltaR < -65`); rumus yang sama dipakai APK (`BoardDetector.occFromBlue`) dan STB (`board_occ.occupancy_detail`).
- **Promosi**: agen melakukan drag ke petak tujuan; dialog pilihan bidak belum dipilih otomatis.
- **Anti-otomasi / FLAG_SECURE**: app yang memblokir tangkap layar atau mengabaikan gesture aksesibilitas tidak bisa dikontrol.
- **Satu sumber kebenaran**: FEN otoritatif dipegang STB dari bukti fisik 64/64; bila keluar sinkron, `desync` → `resync` otomatis.

## Struktur

| Path | Isi |
| --- | --- |
| `app/src/main/java/com/fajar/chessagent/MainActivity.java` | izin, alamat STB, status |
| `.../ScreenCaptureService.java` | MediaProjection + ImageReader → frame OpenCV |
| `.../BoardDetector.java` | quad → warp 8×8, klasifikasi kanal B + Laplacian |
| `.../ChessRules.java` | FEN, legal moves, perft, UCI (murni Java) |
| `.../AgentController.java` | state machine deteksi + WebSocket + kalibrasi otoritatif + eksekusi |
| `.../AgentAccessibilityService.java` | `dispatchGesture` tap/drag + loop screenshot a11y dengan watchdog independen |
| `.../AgentSettings.java`, `OverlayController.java` | preferensi & overlay persisten Start/Stop |
| `app/src/test/.../BoardDetectorMathTest.java`, `.../ChessRulesTest.java` | tes matematika warp/klasifikasi, perft & UCI |
| `stb/bridge.py`, `stb/board_geom.py`, `stb/board_occ.py` | agent bridge WebSocket + otoritas FEN/quad + okupansi 64/64 |
| `stb/diag.py`, `stb/test_end_to_end.py`, `stb/verify_calibration.py` | diagnostik & verifikasi kalibrasi |
| `stb/mi17_webview_bridge.py`, `stb/mi17_engine_loop.py` | klien WS CDP + loop otomatis iQOO ↔ STB ↔ Mi 17 |
| `stb/cdp_direct.c`, `stb/module/` | forwarder TCP→DevTools tanpa log + paket modul KernelSU `mi17_cdp_direct` |
| `stb/chess-bridge.service`, `stb/chess-engine.service` | unit systemd auto-start bridge + engine loop |
| `stb/README.md`, `stb/docs/*.md` | dokumentasi terpusat (iQOO, STB, Mi 17, runbook, pengembangan) |
