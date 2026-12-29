# Agen iQOO (gestur + pembaca papan, non-root)

Perangkat: **iQOO `192.168.50.84`**, non-root, tanpa ADB, tidak diakses langsung dari STB. Pembaruan APK di-over-install dari rilis GitHub. App catur yang dipantau: `com.splendapps.checkmate` (dipelajari otomatis dari `match >= 60` + `AgentAccessibilityService.lastForegroundPackage()`).

## Identitas rilis

| Field | Nilai |
| --- | --- |
| Aplikasi | `com.fajar.chessagent`, `arm64-v8a`, `minSdk 26`, `targetSdk 33` |
| Versi | **1.0.64** (`versionCode 65`), `APP_VERSION` di `AgentController.java` sinkron dengan `app/build.gradle` |
| Tanda tangan (SHA256) | `6A:6C:63:D3:22:5A:83:77:26:E2:0F:91:24:75:DB:95:E5:8D:6E:90:9C:0A:B8:D7:AE:2D:C0:A0:5D:8B:11:CB` |
| Over-install | Kunci tetap `debug-keystore.p12`; izin Accessibility/Overlay/MediaProjection tersimpan |
| Rilis | https://github.com/fajarnsp4-svg/chess-board-agent-android/releases/tag/v1.0.64 |
| APK lokal | `/root/tmp/opencode/chess-v1063-apk/chess-board-agent-arm64-apk/app-arm64-v8a-debug.apk` |

Rilis v1.0.61 (`68af686`) dibangun dari tag v1.0.60 yang menunjuk ke basis lama v1.0.42 (`versionCode 45`), bukan kelanjutan v1.0.60; satu-satunya perubahan sah di rilis itu (drag 650→200 ms) dipindahkan ke jalur ini.

## Izin & UI

- **Aksesibilitas** (`AgentAccessibilityService`): `dispatchGesture` tap/drag, `takeScreenshot(DEFAULT_DISPLAY)`, dan pembelajaran package foreground.
- **Overlay** (`OverlayController`): tombol persisten **「Start agen」/「Stop agen」** + **「×」** untuk menyembunyikan overlay (`AgentSettings.overlayVisible`, persistensi; tampilkan lagi lewat checkbox di `MainActivity`).
- **Tangkap layar** (`ScreenCaptureService`, MediaProjection FGS tipe `mediaProjection`): mengaktifkan tangkap layar tidak langsung menjalankan agen; Start agen dipicu dari overlay.
- **Start agen** = `startAgent()` + `requestAutoCalibrate()`: kalibrasi otomatis dari `quad` + FEN + `viewSide` otoritatif STB tanpa kalibrasi 4 sudut manual.

## Pipeline frame & deteksi

1. `ScreenCaptureService.onScreenshotFrame()` (sumber utama: `Accessibility.takeScreenshot`, 1080×2358) atau listener `ImageReader` (MediaProjection) → menyimpan `lastFrame` (downscale maks 900 px, JPEG q72).
2. `AgentController.processFrame()` menangkap pasangan `(lastFrame, previewSeq)` sekaligus, lalu `previewMatForCalibration(bmp)` mendekode byte JPEG q72 dari bitmap itu — byte yang SAMA PERSIS di-upload ke STB (`POST /frame` + `X-Frame-Seq` → `last_frame.jpg`), sehingga piksel yang diklasifikasikan APK identik dengan STB.
3. `BoardDetector` (OpenCV 4.9): warp quad → grid 8×8 → klasifikasi okupansi `'.'/'W'/'B'` memakai **kanal B + Laplacian** (ambang `B -40`, `edge > 20`, `DARK_DELTA = 48` di `board_occ.py`) dengan **konfirmasi kanal R + skor hangat** (`DARK_R_CONFIRM = 0`, `DARK_B_OVERRIDE = -90`, `DARK_WARM_R_WEIGHT = 0.75`, `DARK_WARM_SCORE = -65`, v1.0.62): `'B'` bila `deltaB < -40` **dan** (`deltaR < 0` **atau** `deltaB < -90` **atau** `deltaB + 0.75*deltaR < -65`). Highlight hangat (kuning/merah pada petak skak atau last-move) menekan B pada bidak putih hingga < -40 dengan `deltaR >= +16`; bidak hitam asli ber-`deltaR < 0` (pion `d6/e5/c7` -16/-17, raja `e8` di skak Bb5+ -3 dengan `B=-120`). Skor gabungan menangkap bidak hitam pada highlight last-move yang lembut (`d8` B=-79.8, R=+0.8 → -79.2) sambil menolak bidak putih ber-highlight hangat (B=-80, R=+40 → -50); override `B < -90` mencakup bidak hitam sangat gelap pada highlight merah kuat. `[DIAG]` mencatat `r=` dan bridge mencatat `B=,R=,E=` pada baris mismatch. Rumus ini identik dengan `board_occ.occupancy_detail` di STB.
4. `processCanonicalFrame()`:
   - `autoCalibrate` memakai quad otoritatif + orientasi dari skor okupansi 64 petak (`whiteBottom` vs `blackBottom`).
   - `awaitingBoard` (setelah `play`): membutuhkan **2 screenshot `previewSeq` berbeda** dengan bukti `64/64` identik (`noteStable(proof, frameSeq) >= 2`; langkah sendiri ± balasan legal), atau fallback tap-tap bila drag tak menempel, atau `desync` bila gagal.
   - Di luar `awaitingBoard`: `uniqueMoveFromOccupancy(state, occ)` menerima **hanya** bila tepat satu langkah legal menghasilkan okupansi yang sama persis; `noteStable(uci, frameSeq)` mewajibkan **2 screenshot `previewSeq` berbeda** (`stableCount >= 2`, `stableSeq` mencegah hitungan ganda pada bitmap cache MediaProjection) sebelum mengirim `opponent_move`. Ini menghilangkan frame perantara `c8f5` pada drag gajah `c8→g4` (v1.0.62 `stableCount >= 1` mengirimnya, memicu self-heal 8–18 dtk). Klaim `played`/`opponent_move` dibawa oleh `sendAfterFrame(seq, bmp, ...)`: `POST /frame` dengan `X-Frame-Seq = seq` selesai lebih dulu, baru WS `{"seq": seq}` dikirim. Ambigu/tak cocok → `requestAuthoritativeFen()` (cooldown 8 dtk), baseline tidak diserap.
5. Eksekusi `play`: validasi legalitas + kalibrasi + aksesibilitas → `performPlayGesture()` (`dispatchGesture` drag; fallback tap-tap) → status `Eksekusi ... (gestur OK/GAGAL)`.

## Watchdog

| Watchdog | Lokasi | Perilaku |
| --- | --- | --- |
| `shotSeq` + `SHOT_TIMEOUT_MS = 2200` | `AgentAccessibilityService.java` | Dijadwalkan independen di `shotHandler` saat screenshot dikirim. Bila callback `takeScreenshot()` tidak kembali dalam 2,2 dtk (transisi UI / awal partai baru pada OriginOS/Android 14), loop diulang otomatis; callback terlambat diabaikan (`seq != shotSeq`), `stopCaptureLoop()` menaikkan `shotSeq`. |
| `AWAIT_BOARD_TIMEOUT_MS = 12000` | `AgentController.java` | Bila `awaitingBoard` tak membuktikan papan dalam 12 dtk, kirim `status` + `desync` + reset `lastFenCheckAt` & `get_fen` → STB balas `resync`. |

## Riwayat rilis

| Versi | Perubahan |
| --- | --- |
| v1.0.52 | Cegah false-negative drag → tap-ulang; `gameToken++`/`sfCancel()`/`stopPonderTicker()` + `cpu_reply_uci()` + backoff; replay `play` sekali per posisi |
| v1.0.53 | `Start agen` = start + auto-kalibrasi; overlay satu tombol Start/Stop; paket catur dipelajari otomatis |
| v1.0.54 | Bridge kirim `calibrate` sekali per koneksi WS arena baru; agen fallback ke quad otoritatif |
| v1.0.55 | Overlay tombol **「×」** tersembunyi persisten; recovery highlight-tolerant; `foreground_ok` via `mCurrentFocus`; `moveHistory` dari `fullmove_number` |
| v1.0.56 | Watchdog `takeScreenshot` independen (`shotSeq`, 2,2 dtk) + watchdog `awaitingBoard` 12 dtk; dokumentasi terpusat |
| v1.0.57 | Konfirmasi kanal R (`DARK_R_CONFIRM = -18`) pada klasifikasi bidak hitam di `BoardDetector.occFromBlue` & `board_occ.occupancy_detail`; metrik `B/R/E` di `[DIAG]` & log mismatch |
| v1.0.58 | `DARK_R_CONFIRM = -12`: ambang disesuaikan agar pion hitam asli (`deltaR -16/-17`) tetap terbaca; unit test `occFromBlueDarkRConfirmKeepsRealBlackPawns` |
| v1.0.59 | `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90`: `'B'` bila `deltaB < -40` dan (`deltaR < 0` atau `deltaB < -90`); raja Hitam di highlight skak merah (`B=-120,R=-3`) tetap terbaca; unit test `occFromBlueDarkRZeroAndDeepBKeepBlackKingUnderCheckHighlight` |
| v1.0.60 | `requestAutoCalibrate()` tanpa delay 3,4 dtk saat `Start agen`: kalibrasi dari frame segar (<1 dtk) atau frame berikutnya lewat `processCanonicalFrame()` (`lastAutoTry=0`), memakai quad + FEN + orientasi otoritatif STB |
| v1.0.61 (arsip) | Percepat drag 650→200 ms, tetapi source diambil dari tag v1.0.60 yang menunjuk ke basis v1.0.42 → jalur ini ditinggalkan (`archive/stale-main-68af686`) |
| v1.0.62 | Lanjut dari v1.0.60 + drag 200 ms; klasifier warna APK & STB ditambah skor `deltaB + 0.75*deltaR < -65` agar bidak Hitam pada highlight last-move hangat tak terbaca Putih (`d8:W/B` → STALL); unit test `occFromBlueSoftWarmHighlightKeepsBlackRook` |
| v1.0.63 | Settling 2 screenshot asli (`previewSeq` berbeda, `stableSeq`/`noteStable`) dipindah dari STB ke APK untuk menolak frame perantara `c8f5` (gajah `c8→g4`); `processFrame()` mengunci pasangan `(bitmap, previewSeq)`; `sendAfterFrame()` meng-upload byte JPEG pembuktinya lewat `POST /frame` + `X-Frame-Seq` sebelum WS `played`/`opponent_move` dengan `seq` yang sama |
| v1.0.64 | Default promosi lawan `q` hanya untuk kasus ambiguitas promosi murni (semua kandidat legal 1-ply promosi asal→tujuan sama, beda `q/r/b/n`, okupansi identik) di bridge + APK; mencegah HOLD/stop saat promosi lawan terdeteksi dari okupansi |

Build APK lewat GitHub Actions (`.github/workflows/build-apk.yml`). Setiap rilis baru menyinkronkan `APP_VERSION`, `versionName`/`versionCode`, README, dan dokumentasi sebelum membuat release dengan sertifikat yang sama.
