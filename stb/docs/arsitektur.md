# Arsitektur & protokol

## Topologi

```text
[iQOO 192.168.50.84]                 [STB 192.168.50.106:8765]              [Mi 17 192.168.50.218]
 app catur (com.splendapps.checkmate)  bridge.py (otoritas FEN)              com.fajar.catur
 + com.fajar.chessagent v1.0.63        ├─ board_occ.py (64/64 + legal)       ├─ WebView (assets/index.html)
   ├─ MediaProjection / a11y shot --WS--> ├─ bridge_state.json              │   + Stockfish 19 Full
   ├─ POST /frame (X-Frame-Seq) --------> ├─ last_frame.jpg + frame_seq      │
   ├─ BoardDetector (kanal B+R)       <--play / resync / calibrate--+       ├─ KSU mi17_cdp_direct :9239
   └─ Accessibility dispatchGesture   <--POST /play (bestmove)------+-- mi17_engine_loop.py
                                                                    └─ mi17_webview_bridge.py
```

Satu putaran lengkap (agen iQOO memainkan Hitam, `playerSide=w`, `cpuSide=b`):

1. Bidak Putih digerakkan di app catur iQOO → `ScreenCaptureService` / `AgentAccessibilityService` mengambil frame → `BoardDetector` menghitung okupansi 64 petak `'.'/'W'/'B'`.
2. Agen mencocokkan okupansi ke tepat satu langkah legal dari FEN lokal; `noteStable(uci, previewSeq) >= 2` mensyaratkan 2 screenshot asli berbeda dengan okupansi identik (menolak frame perantara drag), lalu `sendAfterFrame()` meng-upload byte JPEG pembuktinya lewat `POST /frame` + `X-Frame-Seq = previewSeq` sebelum mengirim `opponent_move {uci, fen, confidence:"1.00", seq}`.
3. `bridge.py` mencatat `frame_seq`, memverifikasi FEN lewat `authoritative_fen()` terhadap cache okupansi dari frame yang baru di-upload (tanpa `snapshot` settling) + transisi legal 1–2 ply dari FEN otoritatif/riwayat. Bila frame STB tertinggal 1 frame dari deteksi agen, klaim `opponent_move` deterministik 64/64 yang tepat `prev + uci` legal diterima; pada `hello`, bukti 1-ply yang bertentangan dengan `claimed` & `state` yang sepakat ditahan dan meminta snapshot. Bila valid, `state.fen` diperbarui, dipersistenkan, lalu `play_for()` mengirim `opponent_move` ke engine loop (HTTP long-poll internal) dan `GET /state` berubah.
4. `mi17_engine_loop.py` membaca FEN baru → `cmd_set_fen()` menyinkronkan WebView Mi 17 lewat CDP → `cmd_cpu_move()` menjalankan Stockfish → `bestmove` dikirim lewat `POST /play {"uci":...}` ke bridge.
5. Bridge mengirim WS `play {uci}` ke agen iQOO (dengan guard `replay_sent` sekali per posisi saat `hello`).
6. Agen mengeksekusi drag lewat `dispatchGesture`, memverifikasi papan 64/64 (`awaitingBoard` + `noteStable() >= 2`), lalu `sendAfterFrame()` meng-upload frame pembuktinya (`POST /frame` + `X-Frame-Seq`) sebelum mengirim `played {uci, fen, ok:true, seq}`; bridge memverifikasi dan menyimpan FEN baru. Siklus berulang.

## Matriks otoritas

| Data | Otoritas | Catatan |
| --- | --- | --- |
| FEN posisi | STB (`bridge.py`), dari frame fisik 64/64 | Agen/hello/Mi 17 tidak menimpa tanpa bukti; `bridge_state.json` + `fen_history` (60 entri) |
| Geometri `quad` | STB (`board_geom.QUAD_N`, normalisasi 0..1) | Dikirim lewat `calibrate` pada koneksi WS arena baru bila agen belum terkalibrasi / quad atau orientasi basi / FEN tak terbukti 64/64; bila sudah otoritatif cukup `resync` |
| Orientasi `viewSide` | STB, dari bukti 64/64 (`whiteBottom ? "w" : "b"`) | Tidak diambil dari klaim `hello` (dapat basi dari SharedPreferences) |
| Sisi agen `side` | Konfigurasi STB (`POST /side` / `setup`) | Agen melaporkan sisi untuk telemetri |
| Riwayat partai Mi 17 | WebView (`moveHistory`, `seenPositions`) | Kosong saat sinkron FEN; fase pembukaan dari `window.__fenPly` |

## Protokol WebSocket `/ws` (JSON satu baris)

| Arah | Tipe | Isi / efek |
| --- | --- | --- |
| HP → STB | `hello` | `role=arena`, `fen`, `side`, `calibrated`, `quad`, `viewSide`; selalu memicu `resync`, `calibrate` hanya bila perlu (lihat matriks otoritas) |
| HP → STB | `opponent_move` | `uci`, `fen`, `confidence`, `seq` (`previewSeq` frame pembuktinya) → `wait_frame_seq(seq)` + verifikasi 64/64 (atau klaim agen = `prev + uci`) → `play_for()` |
| HP → STB | `played` | `uci`, `fen`, `ok`, `seq` → verifikasi + replay guard |
| HP → STB | `status` / `error` | telemetri (`message`, `t` = epoch ms HP) → `bridge.log` |
| HP → STB | `get_fen` | bila beda → STB balas `resync` (+ `side`) |
| HP → STB | `desync` | STB langsung balas `resync` dengan FEN otoritatif (dipakai watchdog `awaitingBoard`) |
| STB → HP | `play` | `uci` (replay sekali per posisi saat `hello`, hanya bila bestmove berusia < 20 dtk) |
| STB → HP | `resync` / `fen` / `side` | FEN otoritatif paksa, refresh baseline agen |
| STB → HP | `calibrate` | `quad`, `fen`, `side`, `viewSide` (bila agen belum terkalibrasi / quad atau orientasi basi) |
| STB → HP | `snapshot` / `diag` | minta upload ulang `lastFrame` cache (frame basi / diagnostik), bukan settling |
| Engine ↔ STB | `role=engine`, `bestmove` | opsional, alternatif `POST /play` |

## Endpoint HTTP (port 8765)

| Endpoint | Fungsi |
| --- | --- |
| `GET /` | health check `{"ok":true,"service":"chess-board-agent-bridge"}` |
| `GET /state` | `{fen, side, viewSide, fen_proven, hold, hold_reason, stalled, last_opponent, last_play, clients, engine, agent}` — `agent:true` hanya bila socket arena iQOO terhubung; gate untuk engine loop; `fen_proven` wajib 64/64 |
| `POST /frame` | upload JPEG q72 + header `X-Frame-Seq` → `last_frame.jpg`, `frame_seq`, cache okupansi instan untuk verifikasi `played`/`opponent_move` (`seq`) |
| `POST /play` | `{"uci":"e7e5"}` → kirim `play` ke arena (dipakai `mi17_engine_loop.py`) |
| `POST /side`, `/calibrate`, `/fen`, `/snapshot`, `/diag` | kontrol otoritas & diagnostik |

## Penjaga konsistensi

- Frame `match < 64` (animasi 60–63/64) ditolak; pengecualian sempit hanya 63/64 dengan tepat satu warna-flip (`single_color_flip()`), tanpa inferensi dari frame transien.
- Mismatch menetap ≤2 petak yang hanya bertukar `• ↔ W/B` (highlight skak/last-move) → `tolerant_hold()` menahan FEN otoritatif terakhir + `resync` baseline.
- `mismatch_persists()` membutuhkan okupansi salah yang sama ≥2 frame dalam jendela 12 dtk agar animasi tidak memicu resync berulang.
- `calibrate_sent_socket` & `replay_sent` (+ `last_play_ts` batas 20 dtk) mencegah banjir kalibrasi dan drag ganda saat agen reconnect; `hello` menahan FEN 1-ply basi.
- `gameToken++` + `sfCancel()` + `stopPonderTicker()` di `cmd_set_fen()` mencegah `bestmove` basi menimpa FEN baru.
