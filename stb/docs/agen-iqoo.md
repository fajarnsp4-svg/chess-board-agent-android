# Agen iQOO (gestur + pembaca papan, non-root)

Perangkat: **iQOO `192.168.50.84`** — **tanpa ADB**, tanpa root, tidak bisa diakses langsung dari STB. Semua perubahan APK harus di-over-install manual oleh user dari rilis GitHub. App catur yang dipantau: `com.splendapps.checkmate` (dipelajari otomatis dari `match >= 60` + `AgentAccessibilityService.lastForegroundPackage()`, tanpa pilih app manual).

## Identitas rilis

| Field | Nilai |
| --- | --- |
| Aplikasi | `com.fajar.chessagent`, `arm64-v8a`, `minSdk 26`, `targetSdk 33` |
| Versi | **1.0.60** (`versionCode 62`), `APP_VERSION` di `AgentController.java` sinkron dengan `app/build.gradle` |
| Tanda tangan (SHA256) | `6A:6C:63:D3:22:5A:83:77:26:E2:0F:91:24:75:DB:95:E5:8D:6E:90:9C:0A:B8:D7:AE:2D:C0:A0:5D:8B:11:CB` |
| Over-install | Aman (kunci tetap `debug-keystore.p12`); izin Accessibility/Overlay/MediaProjection tetap tersimpan |
| Rilis | https://github.com/fajarnsp4-svg/chess-board-agent-android/releases/tag/v1.0.60 |
| APK lokal | `/tmp/opencode/apk_v1057/app-arm64-v8a-debug.apk` |

## Izin & UI

- **Aksesibilitas** (`AgentAccessibilityService`): eksekusi `dispatchGesture` tap/drag + `takeScreenshot(DEFAULT_DISPLAY)` + mempelajari package foreground.
- **Overlay** (`OverlayController`): satu tombol persisten **「Start agen」/「Stop agen」** + **「×」** untuk menyembunyikan overlay (`AgentSettings.overlayVisible`, persistensi; tampilkan lagi lewat checkbox di `MainActivity`).
- **Tangkap layar** (`ScreenCaptureService`, MediaProjection FGS tipe `mediaProjection`): mengaktifkan tangkap layar **tidak** langsung menjalankan agen; harus tekan **Start agen**.
- **Start agen** = `startAgent()` + `requestAutoCalibrate()`: kalibrasi otomatis dari `quad` + FEN + `viewSide` otoritatif STB (tanpa kalibrasi 4 sudut manual).

## Pipeline frame & deteksi

1. `ScreenCaptureService.onScreenshotFrame()` (sumber utama: `Accessibility.takeScreenshot`, 1080×2358) atau listener `ImageReader` (MediaProjection fallback) → menyimpan `lastFrame` (downscale max 900 px, JPEG q72).
2. `AgentController.previewMatForCalibration()` mendekode ulang **byte JPEG q72 yang sama persis** yang di-upload ke STB (`POST /frame` → `last_frame.jpg`), sehingga piksel yang diklasifikasikan APK identik dengan STB (Mat mentah HardwareBuffer punya kanal R/B terbalik).
3. `BoardDetector` (OpenCV 4.9): warp quad → grid 8×8 → klasifikasi okupansi `'.'/'W'/'B'` memakai **kanal B + Laplacian** (ambang `B -40`, `edge > 20`, `DARK_DELTA = 48` di `board_occ.py`) dengan **konfirmasi kanal R** (`DARK_R_CONFIRM = 0`, `DARK_B_OVERRIDE = -90`, v1.0.59): `'B'` bila `deltaB < -40` **dan** (`deltaR < 0` **atau** `deltaB < -90`). Highlight hangat (kuning/merah pada petak skak atau last-move) menekan B pada bidak putih hingga < -40 tetapi R naik (`deltaR >= +16`), sehingga v1.0.56 salah membaca raja Putih di e2 sebagai `'B'` (62/64 `e2:B/.,f2:./W` → HOLD → Mi 17 diam). Bidak hitam asli selalu ber-`deltaR < 0` (pion `d6/e5/c7` -16/-17, raja `e8` di skak Bb5+ -3 dengan `B=-120`), sehingga `R < 0` menolak false-`'B'` tanpa menolak bidak hitam; override `B < -90` mengamankan bidak hitam sangat gelap pada highlight merah kuat (putih ber-highlight maks `deltaB = -88` pada uji sintetis a=0,65). Riwayat regresi: `-18` (v1.0.57) menolak pion `d6` → partai macet 01:23:49; `-12` (v1.0.58) menolak raja `e8` → `f1b5` (Bb5+) tak terdeteksi → kalah timeout 01:38:31. `[DIAG]` turut mencatat `r=` dan bridge mencatat `B=,R=,E=` pada baris mismatch.
4. `processCanonicalFrame()`:
   - `autoCalibrate` hanya memakai quad otoritatif + orientasi dari skor okupansi 64 petak (`whiteBottom` vs `blackBottom`).
   - `awaitingBoard` (setelah `play`): butuh **2 frame bukti identik** (`stableCount >= 2`) dari `64/64` (langkah sendiri ± balasan legal), atau fallback tap-tap bila drag tak menempel, atau `desync` bila gagal.
   - Di luar `awaitingBoard`: `uniqueMoveFromOccupancy(state, occ)` → terima **hanya** bila tepat satu langkah legal menghasilkan okupansi yang sama persis; kirim `opponent_move`. Ambigu/tak cocok → `requestAuthoritativeFen()` (cooldown 8 dtk), baseline tidak diserap.
5. Eksekusi `play`: validasi legalitas + kalibrasi + aksesibilitas → `performPlayGesture()` (`dispatchGesture` drag; fallback tap-tap) → status `Eksekusi ... (gestur OK/GAGAL)`.

## Watchdog (akarnya v1.0.56)

| Watchdog | Lokasi | Perilaku |
| --- | --- | --- |
| `shotSeq` + `SHOT_TIMEOUT_MS = 2200` | `AgentAccessibilityService.java` | Watchdog dijadwalkan **independen** di `shotHandler` saat screenshot dikirim. Bila callback `takeScreenshot()` mandek >2,2 dtk (OriginOS/Android 14 saat transisi UI / mulai partai baru), loop diulang otomatis; callback terlambat diabaikan (`seq != shotSeq`), `stopCaptureLoop()` menaikkan `shotSeq`. |
| `AWAIT_BOARD_TIMEOUT_MS = 12000` | `AgentController.java` | Bila `awaitingBoard` tak membuktikan papan 12 dtk (mis. highlight membuat `motion > 0,02` terus), kirim `status` + `desync` + reset `lastFenCheckAt` & `get_fen` → STB balas `resync`. |

**Akar lama (v1.0.55 dan sebelumnya):** watchdog `shotInFlight` berada *di dalam* `shotTask`, padahal `shotTask` baru dijadwalkan ulang oleh callback `takeScreenshot()`. Saat callback mandek, watchdog tidak pernah jalan → loop frame sunyi 40+ dtk (terbukti `phone_t` 42,0 dtk pada 19:24:11→19:24:53) atau selamanya → bridge menahan FEN → Mi 17 tampak "diam". Perbaikan v1.0.56 menghilangkan ini tanpa menyentuh Stockfish.

## Riwayat rilis yang relevan

| Versi | Perubahan |
| --- | --- |
| v1.0.52 | Cegah false-negative drag → tap-ulang; `gameToken++`/`sfCancel()`/`stopPonderTicker()` + `cpu_reply_uci()` + backoff; replay `play` sekali per posisi |
| v1.0.53 | `Start agen` = start + auto-kalibrasi; overlay satu tombol Start/Stop; paket catur dipelajari otomatis |
| v1.0.54 | Bridge kirim `calibrate` sekali per koneksi WS arena baru; agen fallback ke quad otoritatif |
| v1.0.55 | Overlay tombol **「×」** tersembunyi persisten; recovery highlight-tolerant; `foreground_ok` via `mCurrentFocus`; `moveHistory` dari `fullmove_number` (later diperbaiki di STB) |
| **v1.0.56** | Watchdog `takeScreenshot` independen (`shotSeq`, 2,2 dtk) + watchdog `awaitingBoard` 12 dtk; dokumentasi terpusat |
| **v1.0.57** | Konfirmasi kanal R (`DARK_R_CONFIRM = -18`) pada klasifikasi bidak hitam di `BoardDetector.occFromBlue` & `board_occ.occupancy_detail` → highlight hangat tak lagi mengubah bidak putih jadi `'B'`; metrik `B/R/E` di `[DIAG]` & log mismatch (ambang -18 terlalu ketat untuk pion hitam `deltaR -16/-17`, digantikan v1.0.58) |
| **v1.0.58** | `DARK_R_CONFIRM = -12` di `BoardDetector.java` + `board_occ.py`: perbaiki regresi v1.0.57 yang menolak pion hitam asli (`d6/e5/c7`) → klasifier STB & APK sinkron, highlight hangat tetap ditolak; unit test regresi `occFromBlueDarkRConfirmKeepsRealBlackPawns` (ambang -12 masih terlalu ketat untuk raja Hitam di skak Bb5+, digantikan v1.0.59) |
| **v1.0.59** | `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90`: `'B'` bila `deltaB < -40` dan (`deltaR < 0` atau `deltaB < -90`) → raja Hitam `e8` di highlight skak merah (`B=-120,R=-3`) tetap `'B'`, `f1b5` (Bb5+) terbaca 64/64; unit test `occFromBlueDarkRZeroAndDeepBKeepBlackKingUnderCheckHighlight` |
| **v1.0.60** | `requestAutoCalibrate()` tanpa delay 3,4 dtk saat `Start agen`: kalibrasi langsung dari frame segar (<1 dtk) atau frame berikutnya via `processCanonicalFrame()` (`lastAutoTry=0`), memakai quad + FEN + orientasi otoritatif STB |

## Catatan pengembangan

- Jangan memakai `readimg`/OCR untuk memverifikasi papan catur — buktinya deterministik 64/64 dari klasifier yang sama dengan STB.
- Perubahan Java di-build lewat GitHub Actions (`.github/workflows/build-apk.yml`), bukan compile lokal di STB.
- Setiap rilis baru: sinkron `APP_VERSION`, `versionName`/`versionCode`, README, lalu buat release + upload APK; sertifikat harus tetap sama agar over-install aman.
