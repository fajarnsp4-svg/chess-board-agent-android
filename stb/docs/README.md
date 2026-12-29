# Dokumentasi sistem catur CPU-vs-CPU (iQOO ↔ STB ↔ Mi 17)

Dokumentasi teknis sistem: arsitektur, protokol, konfigurasi, operasional, dan riwayat rilis. Salinan identik tersedia di STB (`/root/opencode/chess-agent/docs/`) dan repo (`stb/docs/`).

```text
docs/
├── README.md        ← indeks & ringkasan
├── arsitektur.md    ← topologi, alur 1 langkah, matriks otoritas, protokol WS/HTTP
├── agen-iqoo.md     ← APK agen gestur v1.0.63
├── agen-stb.md      ← bridge.py :8765, systemd, otoritas FEN & recovery
├── agen-mi17.md     ← WebView + Stockfish 19 Full di Mi 17, CDP, engine loop
├── operasional.md   ← runbook, log, troubleshooting, riwayat perubahan
└── pengembangan.md  ← peta path, alur build/rilis, checklist
```

## Ringkasan komponen

| Komponen | Lokasi | Peran | Kode utama |
| --- | --- | --- | --- |
| iQOO | `192.168.50.84`, non-root, tanpa ADB | Baca okupansi papan 64/64 + eksekusi drag bidak lewat Accessibility | `com.fajar.chessagent` v1.0.63 (`app/src/main/java/com/fajar/chessagent/`) |
| STB | `192.168.50.106:8765` (Armbian) | Otoritas FEN/quad/viewSide, bukti transisi legal, recovery desync, orkestrasi | `bridge.py`, `board_occ.py`, `chess-*.service` |
| Mi 17 | WS CDP langsung `:9239` lewat modul KSU `mi17_cdp_direct` | Menjalankan `com.fajar.catur` (WebView + Stockfish 19 Full) sebagai lawan CPU | `mi17_engine_loop.py`, `mi17_webview_bridge.py`, `module/` |

## Prinsip desain

1. **Satu sumber kebenaran = bukti okupansi fisik 64/64.** Bridge tidak mengubah FEN dari frame 61–63/64. Bukti berupa okupansi deterministik yang cocok tepat satu transisi legal, atau klaim `opponent_move` agen yang deterministik 64/64 dan tepat `prev + uci` legal saat frame STB tertinggal 1 frame. Pada `hello`, bukti 1-ply yang bertentangan dengan `claimed` dan `state` yang sudah sepakat ditahan.
2. **Bukti catur berasal dari klasifikasi piksel deterministik.** Kanal B + Laplacian dengan konfirmasi kanal R dan skor highlight hangat (`deltaB + 0.75*deltaR < -65`) identik di APK (`BoardDetector.occFromBlue`) dan STB (`board_occ.py`).
3. **Settling 2 screenshot asli di APK (v1.0.63).** `stableSeq`/`noteStable()` mewajibkan 2 `previewSeq` berbeda ber-okupansi identik sebelum klaim `played`/`opponent_move`; APK meng-upload byte JPEG pembuktinya lewat `POST /frame` + `X-Frame-Seq` terlebih dulu, sehingga STB verifikasi 64/64 langsung tanpa `snapshot` settling.
4. **Satu instance `com.fajar.catur` foreground di Mi 17.** `MainActivity.onPause()` menghentikan Stockfish dan pondering.
5. **Profil mikir/ponder Stockfish tetap:** `MAX_THINK_MS = 5000`, `MAX_PONDER_MS = 10000` (5000 di pembukaan), early-stop adaptif.
6. **Jalur Mi 17 = WS CDP langsung, tanpa ADB.** Daemon `cdp_direct` dan WebUI modul berjalan tanpa log.

## Peta file aktif

| Kebutuhan | STB | Repo GitHub |
| --- | --- | --- |
| Dokumentasi lengkap | `docs/*.md` | `stb/docs/*.md` |
| Bridge otoritas FEN | `bridge.py` | `stb/bridge.py` |
| Klasifier papan | `board_occ.py`, `board_geom.py` | `stb/board_occ.py`, `stb/board_geom.py` |
| Engine loop Mi 17 | `mi17_engine_loop.py`, `mi17_webview_bridge.py` | `stb/mi17_engine_loop.py`, `stb/mi17_webview_bridge.py` |
| Modul KSU Mi 17 | `cdp_direct.c`, `module/`; deploy `/data/adb/modules/mi17_cdp_direct/` | `stb/cdp_direct.c`, `stb/module/` |
| Auto-start | `/etc/systemd/system/chess-{bridge,engine}.service` | `stb/chess-{bridge,engine}.service` |
| Sumber APK agen | — | `app/src/main/java/com/fajar/chessagent/` |
| State, cache & log | `bridge_state.json`, `last_frame.jpg`, `.cdp_direct_host`, `bridge.log`, `engine_loop.log` | (diabaikan git) |

Repo: `fajarnsp4-svg/chess-board-agent-android` (`main` = `master`), rilis APK terbaru **v1.0.63**.
