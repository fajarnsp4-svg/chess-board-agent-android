# Dokumentasi terpusat — Sistem Catur CPU-vs-CPU (iQOO ↔ STB ↔ Mi 17)

Folder ini adalah **satu sumber dokumentasi** untuk seluruh sistem, sengaja dikumpulkan di STB (`/root/opencode/chess-agent/docs/`) dan dicerminkan ke repo GitHub (`stb/docs/`) agar sesi chat OpenCode lain bisa langsung memahami arsitektur, akar bug, dan cara mengembangkannya tanpa mencari ke banyak tempat.

```text
docs/
├── README.md          ← indeks ini (mulai dari sini)
├── arsitektur.md      ← topologi, alur 1 langkah, otoritas data, protokol WS/HTTP
├── agen-iqoo.md       ← APK agen gestur di iQOO (non-root, tanpa ADB) v1.0.56
├── agen-stb.md        ← bridge.py :8765 + systemd + otoritas FEN & recovery
├── agen-mi17.md       ← WebView/Stockfish 19 Full di Mi 17 + CDP + engine loop
├── operasional.md     ← runbook harian, log, troubleshooting, riwayat akar bug
└── pengembangan.md    ← panduan lanjut untuk sesi OpenCode baru + build/rilis
```

## Ringkasan 3 agen

| Agen | Lokasi | Peran | Kode utama |
| --- | --- | --- | --- |
| **iQOO** | `192.168.50.84`, tanpa ADB, non-root | Baca papan fisik (okupansi 64/64) + eksekusi drag bidak lewat Accessibility | `com.fajar.chessagent` v1.0.56 (`app/src/main/java/com/fajar/chessagent/`) |
| **STB** | `192.168.50.106:8765` (arm-64, Armbian) | Otoritas FEN/quad/viewSide, bukti transisi legal, recovery desync, orkestrasi | `bridge.py`, `board_occ.py`, `chess-*.service` |
| **Mi 17** | WS CDP langsung `:9239` via modul KSU `mi17_cdp_direct` (tanpa ADB) | Menjalankan `com.fajar.catur` (WebView + Stockfish 19 Full) sebagai lawan CPU | `mi17_engine_loop.py`, `mi17_webview_bridge.py`, `module/` |

## Prinsip yang tidak boleh dilanggar

1. **Satu sumber kebenaran = bukti okupansi fisik 64/64.** Bridge tidak pernah menebak FEN dari frame 61–63/64 (animasi / highlight skak). Bukti berupa okupansi deterministik yang cocok **tepat satu transisi legal**, atau klaim `opponent_move` agen yang deterministik 64/64 dan tepat = `prev + uci` legal bila frame STB tertinggal 1 frame; `hello` menahan bukti 1-ply basi saat claimed & state sudah sepakat.
2. **Bukti catur = okupansi piksel, bukan `readimg`/OCR.** Klasifier memakai kanal B + Laplacian yang identik di APK dan STB (`BoardDetector.occFromBlue` ↔ `board_occ.py`).
3. **Mi 17 wajib tepat satu instance `com.fajar.catur` foreground.** `MainActivity.onPause()` menghentikan Stockfish & pondering.
4. **Perilaku mikir/ponder Stockfish tidak diubah** sesuai keputusan user: plafon `MAX_THINK_MS = 5000`, ponder `MAX_PONDER_MS = 10000` (5000 di pembukaan), early-stop adaptif.
5. **Jangan ganggu partai yang sedang berjalan** saat menguji/mendeploy perubahan; APK iQOO di-over-install manual oleh user, perubahan STB bisa dilakukan tanpa menyentuh layar HP.

## Peta cepat file aktif

| Kebutuhan | STB | Repo GitHub |
| --- | --- | --- |
| Dokumentasi lengkap | `docs/*.md` | `stb/docs/*.md` |
| Bridge otoritas FEN | `bridge.py` | `stb/bridge.py` |
| Klasifier papan | `board_occ.py`, `board_geom.py` | `stb/board_occ.py`, `stb/board_geom.py` |
| Engine loop Mi 17 | `mi17_engine_loop.py`, `mi17_webview_bridge.py` | `stb/mi17_engine_loop.py`, `stb/mi17_webview_bridge.py` |
| Modul KSU Mi 17 (WS CDP langsung) | `cdp_direct.c`, `module/`; deploy di `/data/adb/modules/mi17_cdp_direct/` | `stb/cdp_direct.c`, `stb/module/` |
| Auto-start | `/etc/systemd/system/chess-{bridge,engine}.service` | `stb/chess-{bridge,engine}.service` |
| Sumber APK agen | — | `app/src/main/java/com/fajar/chessagent/` |
| State, cache & log | `bridge_state.json`, `last_frame.jpg`, `.cdp_direct_host`, `bridge.log`, `engine_loop.log` | (diabaikan git) |

Jalur Mi 17 **tanpa ADB** (`adb-auto`/`adb forward` tidak dipakai); daemon `cdp_direct` dan WebUI modul **tanpa log** agar ringan.

Repo: `fajarnsp4-svg/chess-board-agent-android` (branch `master`, baseline `9f7e1f3`), rilis APK terbaru **v1.0.56**.
