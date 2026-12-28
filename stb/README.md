# Chess Board Agent — sisi STB (deployment aktif)

Dokumentasi operasional untuk orkestrasi **CPU-vs-CPU** di STB (`192.168.50.106:8765`): agen gestur di **iQOO** (`192.168.50.84`, tanpa ADB) melawan **Stockfish 19 Full** di **Mi 17** (`com.fajar.catur`, ADB wireless + CDP). Aplikasi agen Android ada di repo `fajarnsp4-svg/chess-board-agent-android` (v1.0.56); skrip yang sama juga disimpan di `stb/` repo tersebut.

```text
[iQOO: app catur + agen v1.0.55]        [STB :8765]                     [Mi 17: com.fajar.catur]
  MediaProjection → frame       --WS-->  bridge.py (otoritas FEN)  <-->  mi17_engine_loop.py
  OpenCV kanal B + Laplacian     <--play  quad / viewSide / state        CDP :9233 → WebView + Stockfish
  AccessibilityService (drag)            bridge_state.json               POST /play (bestmove)
```

## Auto-start (systemd)

Bridge dan engine loop **hidup otomatis saat boot dan saat iQOO menekan Start agen**, tanpa start manual:

| Unit | Fungsi | File |
| --- | --- | --- |
| `chess-bridge.service` | `bridge.py --external`, `Restart=always` (2 dtk) | `stb/chess-bridge.service` |
| `chess-engine.service` | `adb-auto -force` lalu `mi17_engine_loop.py`, `Requires=chess-bridge.service`, `Restart=always` (3 dtk) | `stb/chess-engine.service` |

```sh
systemctl status chess-bridge.service chess-engine.service
systemctl restart chess-bridge.service chess-engine.service
journalctl -u chess-engine.service -n 30 --no-pager
tail -f bridge.log engine_loop.log
```

- `GET /state` mengembalikan `"agent": true` hanya bila socket arena iQOO terhubung (`hello`).
- Engine loop **tidur** saat `"agent": false` — tidak menyentuh ADB/CDP dan tidak menarik `com.fajar.catur` ke foreground saat tidak ada partai. Begitu iQOO Start (`agent: true`), loop langsung aktif (`[engine-loop] agen iQOO terhubung; engine loop aktif`).
- Log ditulis ke `bridge.log` dan `engine_loop.log` di direktori ini (via `sh -c 'exec … >> log 2>&1'`, systemd 237 belum mendukung `StandardOutput=append:`).
- `ExecStartPre=-/usr/local/bin/adb-auto -force` memulihkan ADB wireless Mi 17 (cache `.adb_target`, saat ini `192.168.50.218:38127`) tiap kali engine loop start.

## Otoritas FEN & pemulihan desync

Satu-satunya sumber kebenaran posisi adalah **frame fisik iQOO** dengan okupansi deterministik 64/64 (`board_occ.py`: kanal B + Laplacian, ambang `B -40` / `edge > 20`), divalidasi sebagai **satu transisi legal 1–2 ply** dari FEN sebelumnya. `bridge_state.json` mempersistenkan FEN, sisi, orientasi, dan riwayat agar restart systemd tidak kehilangan posisi.

- **Highlight skak / last-move** dapat meng-corrupt ≤2 petak (kasus nyata: raja Putih di `d2` skak → `d2` terbaca kosong, tepi highlight di `d3` memunculkan bidak hitam palsu → 62/64). Bila mismatch **menetap** (≥2 frame dalam 12 dtk), `fen_tolerant_ok()` / `tolerant_hold()` **menahan FEN otoritatif terakhir** hanya bila petak bedanya kompatibel dengan highlight (`• ↔ W/B`, bukan warna bidak tertukar), lalu mengirim `resync` highlight-tolerant ke agen untuk menyegarkan baseline. Bridge **tidak menebak langkah baru** dari piksel rusak.
- Frame transien animasi (mis. 61/64 saat bidak meluncur) ditolak sampai frame bersih 64/64 tiba.
- `calibrate` (quad + FEN + `viewSide`) dikirim sekali per koneksi WS arena baru, sehingga instance agen baru selalu menerima quad otoritatif walau kalibrasi sudah tersimpan di HP.

## Sinkron Mi 17 (WebView + Stockfish)

`mi17_engine_loop.py` + `mi17_webview_bridge.py`:

1. `cmd_set_fen()` menyinkronkan FEN iQOO ke `localStorage.caturLive` via CDP dan memanggil `restoreLive()`, dengan `gameToken++` + `sfCancel()` + `stopPonderTicker()` untuk mencegah bestmove basi.
2. **`moveHistory` sengaja dibiarkan `[]`** (jujur). Mengisinya dengan state duplikat memicu `restoreState()` → `rebuildSeenPositions()` menghitung hash posisi yang sama berkali-kali → false **"Remis (pengulangan 3x)"** → `gameOver = true` → Stockfish & pondering berhenti. Fase pembukaan (`sfPlan()`: `moveHistory.length < 6`) dihitung dari `fullmove_number` lewat `window.__fenPly`, yang dipinjamkan **hanya selama pemanggilan `sfPlan()`** lalu dikembalikan. `cmd_setup()` mereset `__fenPly = 0` saat partai baru.
3. `com.fajar.catur` wajib **tepat satu Activity foreground**: `MainActivity.onPause()` mengirim `stop` ke Stockfish & membatalkan pondering. `ensure_foreground()` memakai `FLAG_ACTIVITY_REORDER_TO_FRONT` (`0x00020000`) + `--windowingMode 1` (fullscreen) agar task tidak tetap berada di freeform/floating window (dalam freeform `mCurrentFocus` ada di app lain walau jendela terlihat). Bila sudah ada duplikat, dilakukan `am force-stop` sekali lalu reconnect CDP.
4. `foreground_ok()` membaca `mCurrentFocus` (bukan `topResumedActivity`) agar konsisten dengan `ensure_foreground()`.
5. Perilaku Stockfish **by design, tidak diubah**: plafon mikir `MAX_THINK_MS = 5000` dengan early-stop adaptif (`minD`, `minThinkMs`, `softMs`, konvergensi kedalaman) sehingga durasi 2–5 dtk wajar; ponder `MAX_PONDER_MS = 10000` di fase non-opening (`5000` di 6 ply pembukaan). Ticker menghapus teks status saat `!sfPonderLive()`.

## Endpoint HTTP & WebSocket (port 8765)

| Endpoint | Keterangan |
| --- | --- |
| `GET /` | health check `{"ok": true, "service": "chess-board-agent-bridge"}` |
| `GET /state` | JSON `{fen, side, viewSide, last_opponent, last_play, clients, engine, agent}` |
| `POST /frame` | unggah frame JPEG dari agen → simpan `last_frame.jpg`, jalankan deteksi |
| `POST /play` | `{"uci":"e7e5"}` → kirim `play` ke arena (dipakai `mi17_engine_loop`) |
| `POST /side`, `/calibrate`, `/fen`, `/snapshot`, `/diag` | kontrol otoritas sisi, quad, FEN, snapshot, diagnostik |
| `WS /ws` | kanal agen arena (`role=arena`) & engine opsional (`role=engine`); pesan: `hello`, `get_fen`, `opponent_move`, `played`, `status`, `error`, `desync`, `resync`, `calibrate`, `play` |

Mode engine bridge bisa juga dipakai tanpa Mi 17: `--sf /path/stockfish --threads 1 --hash 32 --movetime 2000`, atau `--adb <target> --sf-remote /data/local/tmp/stockfish`.

## Troubleshooting cepat

| Gejala | Cek / tindakan |
| --- | --- |
| iQOO Start tapi tak tersambung | `systemctl status chess-bridge.service`; `curl -s localhost:8765/state` harus `agent: true` saat Start |
| Mi 17 ADB hilang | `systemctl restart chess-engine.service` (menjalankan `adb-auto -force`), atau `/usr/local/bin/adb-auto -force` |
| CPU diam / `agent` turun | `tail -20 engine_loop.log` & `bridge.log`; pastikan `agent: true`, `clients >= 1`, WebView `gameOver: false` |
| `gameOver: true` pads padahal partai berjalan | sinkron ulang FEN (`cmd_set_fen`) — akan menulis `moveHistory: []` & memasang wrapper `__fenPly` |
| Stockfish mati di floating window | `ensure_foreground()` kini memaksa `--windowingMode 1`; cek `dumpsys window \| grep mCurrentFocus` |
| Mismatch 62/64 menetap | cek log `highlight-tolerant`; bila petak beda bukan `•↔W/B`, bridge menolak (tidak menebak) |

## Berkas

| Berkas | Peran |
| --- | --- |
| `bridge.py` | server WS/HTTP, otoritas FEN/quad/viewSide, recovery highlight-tolerant, persistensi state |
| `mi17_engine_loop.py` | loop sinkron FEN → CDP → Stockfish → `POST /play`; gate `agent`, `ensure_foreground` |
| `mi17_webview_bridge.py` | klien CDP WebView (`cmd_state`, `cmd_set_fen`, `cmd_setup`, `cmd_cpu_move`, `foreground_ok`) |
| `board_occ.py` | klasifier okupansi 64 petak (kanal B + Laplacian) & pencarian transisi legal unik |
| `diag.py`, `wire_tap.py` | diagnostik frame & tapWS |
| `test_end_to_end.py`, `verify_calibration.py`, `verify_rgb_channels.py` | skrip verifikasi manual |
| `bridge_state.json`, `last_frame.jpg`, `.adb_target` | state persisten, frame terakhir, cache target ADB |
| `chess-bridge.service`, `chess-engine.service` | unit systemd (salinan di `stb/` repo GitHub) |
