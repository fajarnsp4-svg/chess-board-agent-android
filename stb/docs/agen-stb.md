# Agen STB (bridge otoritas FEN :8765)

Host: **Armbian STB `arm-64`, `192.168.50.106`**, Python 3 stdlib + `board_occ.py` (numpy/cv2 bila tersedia). Direktori aktif: `/root/opencode/chess-agent/` (salinan sinkron di repo `stb/`). Log: `bridge.log`, `engine_loop.log`. State: `bridge_state.json`, frame terakhir: `last_frame.jpg`, cache host Mi 17: `.cdp_direct_host`.

## Auto-start systemd

| Unit | Isi | File repo |
| --- | --- | --- |
| `chess-bridge.service` | `python3 -u bridge.py --external`, `Restart=always` (`RestartSec=2`), `KillMode=process`, log ke `bridge.log` | `stb/chess-bridge.service` |
| `chess-engine.service` | `Requires=chess-bridge.service`, `After=network-online.target chess-bridge.service`, `python3 -u mi17_engine_loop.py --direct auto --bridge http://127.0.0.1:8765`, `Restart=always` (`RestartSec=3`), log ke `engine_loop.log`; **tanpa ADB / `adb-auto`** | `stb/chess-engine.service` |

Keduanya `enabled` (hidup saat boot). `sh -c 'exec … >> log 2>&1'` dipakai karena systemd 237 belum mendukung `StandardOutput=append:`.

**Gate agen:** `GET /state` mengembalikan `"agent": self.arena is not None` (ditambah `"clients": 1/0`). Engine loop hanya menyentuh **CDP WS langsung** ke Mi 17 saat `agent:true`; saat iQOO Start ditekan (`hello` arena), loop langsung aktif tanpa start manual; saat agen putus, loop tidur agar tidak mengganggu Mi 17. Tidak ada `adb-auto` / `adb forward` / `.adb_target`.

```sh
systemctl status chess-bridge.service chess-engine.service
systemctl restart chess-bridge.service chess-engine.service
journalctl -u chess-bridge.service -u chess-engine.service -n 40 --no-pager
curl -s http://127.0.0.1:8765/state
```

## Otoritas FEN (`bridge.py`)

- `_load_state()` memulihkan `fen`, `side`, `viewSide`, dan `fen_history` (maks `HISTORY_MAX = 60`) dari `bridge_state.json` — mencegah deadlock setelah restart.
- `authoritative_fen(claimed, source, obs)` mengumpulkan **semua kandidat** yang dibuktikan frame baru (`claimed`/state/posisi awal/riwayat) dengan:
  - `obs` = okupansi 64 petak dari `last_frame.jpg` (`board_occ.classify_occ`), diuji pada orientasi `b` (`obs`) dan `w` (`obs[::-1]`);
  - `collect()` = **tepat satu transisi legal 1–2 ply** dari basis yang cocok 64/64;
  - terima **hanya** bila tepat satu FEN unik `variants`, kalau tidak → `None` (tahan FEN, minta `resync`).
- `mismatch_persists(obs)` mensyaratkan okupansi salah yang **sama** pada ≥2 frame dalam jendela 12 dtk (status agen datang tiap ~4,5 dtk; jendela 3 dtk dulu selalu reset streak → resync tak pernah jalan).
- `HIGHLIGHT_MAX_BAD = 2`, `fen_tolerant_ok()` / `tolerant_hold()`: bila mismatch menetap dan ≤2 petak bedanya hanya `• ↔ W/B` (highlight skak/last-move), **tahan FEN otoritatif terakhir** + `resync` highlight-tolerant untuk menyegarkan baseline agen. Tidak menebak langkah baru dari piksel rusak (kasus nyata: raja Putih di `d2` skak → `d2` terbaca kosong, tepi highlight di `d3` memunculkan bidak hitam palsu → 62/64).
- **HOLD (v1.0.56+ / 20:02)**: `tolerant_hold` punya batas usia `TOLERANT_HOLD_MAX_S = 6.0` dtk untuk pola bad-square yang sama, dan `DESYNC` untuk gestur yang sama ≥`DESYNC_RETRY_LIMIT = 2` kali dalam `DESYNC_WINDOW_S = 30.0` dtk tanpa bukti 64/64 memicu HOLD. Saat `hold=True`: `authoritative_fen()` berhenti mengeluarkan FEN basi, `request_resync()` (juga dipakai `desync` & `get_fen`, bukan resync buta) menolak mengirim resync, dan `GET /state` menyertakan `"hold": true, "hold_reason": ...` agar `mi17_engine_loop.py` **pause tanpa retry `play`**. HOLD otomatis lepas begitu ada **bukti fisik 64/64 baru** (`_clear_hold()` di `authoritative_fen()`), mis. saat partai baru dimulai. Ini mengakhiri deadlock kasus 19:50: ratu putih `g3` lenyap setelah drag `g3g6` (63/64 `g3:./W`, ratu hitam masih di `g6`) yang sebelumnya ditafsirkan sebagai highlight selamanya.
- **Toleransi 1 warna-flip pada klaim agen (20:33)**: `single_color_flip()` menerima klaim `opponent_move`/`played` yang cocok **63/64** dengan frame fisik bila satu-satunya beda adalah warna bidak terbalik (`a7:W/B`, overlay highlight/animasi yang berulang 20:21/20:24/20:31). 63 petak lain tetap 100% cocok dengan FEN deterministik agen → deteksi lawan tak lagi mandek ~44 dtk menunggu frame berikutnya.
- **`resync-gate` self-heal (20:27)**: sebelum menahan `request_resync()` karena FEN state tak cocok 64/64, bridge mencoba membuktikan posisi fisik terbaru dari frame yang sama (`authoritative_fen(None, "resync-gate", obs=obs)`). Ini memulihkan state tertinggal 1 langkah walau agen sudah berhenti mengirim `status` mismatch.
- **Catatan gerbang pion 2 frame (20:19–20:29, DICABUT)**: menahan semua langkah pion sampai frame ke-2 terbukti lambat karena agen diam setelah `opponent_move` (frame ke-2 baru tiba ~30–44 dtk kemudian, `e4e5` mandek 40 dtk). Akar double-push mid-animasi (`E2E3` 20:09) harus diselesaikan di agen iQOO (2 frame stabil sebelum `opponent_move`), bukan di bridge.
- **HOLD ambiguitas turn**: bila okupansi yang sama menghasilkan ≥2 kandidat yang bertentangan (mis. turn `b` dari state yang diracuni `e2e3` vs turn `w` dari `posisi awal + e2e4,g8f6`), bridge tidak menebak dan menandai HOLD setelah >`TOLERANT_HOLD_MAX_S`, menghentikan loop `resync ditahan` selamanya.
- `request_resync()`: **ditahan** bila FEN state tidak cocok 64/64 dengan frame terakhir (kecuali highlight-tolerant masih dalam batas usia), agar tidak mengunci agen ke FEN basi.
- `calibrate_msg()` memakai `board_geom.QUAD_N` ternormalisasi (0..1); `calibrate_sent_socket` memastikan `calibrate` tidak banjir, dan **dilewati** bila agen sudah `calibrated=true`, quad & orientasi otoritatif, serta FEN dibuktikan 64/64 (cukup `resync` — menghindari auto-kalibrasi ~14 dtk tiap reconnect yang membuat frame tertinggal). `replay_sent` + `last_play_ts` memastikan `play` di-`hello` dikirim sekali per posisi **dan hanya bila bestmove berusia < 20 dtk** (bestmove partai lama tak terulang di partai baru).

### Penajaman akhir 2026-12-28 (commit `c6dfd67` → `9f7e1f3`)

- **`hello` menahan FEN 1-ply basi**: bila `claimed` dan `state` sepakat (mis. sama-sama posisi awal) namun frame hanya membuktikan tepat 1 langkah legal dari baseline itu (papan sisa partai lama, kasus b2b3 22:45:51), baseline dipertahankan + minta snapshot; FEN basi tidak terdorong ke iQOO/Mi 17.
- **`opponent_move` menerima klaim agen 64/64 = `prev + uci`**: agen hanya mengirim `opponent_move` setelah okupansi deterministik 64/64. Bila cache `last_frame.jpg` STB tertinggal 1 frame sehingga `authoritative_fen()` mengembalikan `prev`, klaim agen yang cocok placement/giliran/rokade dengan `prev + uci` legal diterima (kasus `b2b3` 22:42:20 & `e2e4` 22:51:21). Bila klaim tidak cocok, tetap minta frame baru dan tolak bila tak terbukti — tidak ada penebakan dari `uci` saja.
- **Setup Mi 17 (`mi17_engine_loop.py`)**: `cmd_setup` dilewati hanya bila `playerSide` cocok **dan** FEN WebView sama dengan FEN bridge atau tepat 1 langkah CPU di depannya; kalau WebView masih memegang partai lama, langsung reset. Delay 12 dtk pembuka CPU hanya saat agen Putih (`webview_side == "b"`).

## Klasifier `board_occ.py`

- `DARK_DELTA = 48`, ambang kanal B `-40` / tepi Laplacian `> 20`, `START_FEN` standar.
- `classify_occ()` menghasilkan 64 char `'.'/'W'/'B'`; `fen_matches()`, `expected_occupancy()`, pencarian transisi legal unik memakai aturan catur (`python-chess` bila terpasang, fallback `ChessRules` monitor).
- Frame animasi (60–63/64, mis. `a7:W/B` + bidak meluncur `d4:W/., d2:./W`) sengaja ditolak sebagai transient; frame bersih 64/64 berikutnya diterima (`lawan: ... conf 1.00`).

## Mode & opsi CLI

```sh
python3 -u bridge.py --external          # mode aktif: play dari POST /play / engine loop
python3 -u bridge.py --sf /path/stockfish --threads 1 --hash 32 --movetime 2000
python3 -u bridge.py --adb <target> --sf-remote /data/local/tmp/stockfish   # opsi legacy, TIDAK dipakai jalur aktif
```

WS juga menerima `role=engine` (`?role=engine`) untuk bestmove eksternal. Detail endpoint & pesan ada di `arsitektur.md`.

## Yang perlu diwaspadai saat mengubah bridge

- Jangan memindahkan otoritas FEN ke klaim `hello`/`played` tanpa verifikasi 64/64; pengecualian sempit hanya `opponent_move` yang deterministik 64/64 dari agen **dan** tepat = `prev + uci` legal.
- Jangan mengisi `moveHistory` WebView Mi 17 dengan state duplikat (lihat `agen-mi17.md`).
- Jangan mematikan proses dengan `pkill -f 'python3 -u /root/opencode/chess-agent/bridge.py'` — pola itu cocok dengan shell sendiri → exit 143; pakai PID dari `systemctl status` atau `systemctl restart`.
