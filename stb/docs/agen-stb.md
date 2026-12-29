# Agen STB (bridge otoritas FEN :8765)

Host: **Armbian STB `arm-64`, `192.168.50.106`**, Python 3 stdlib + `board_occ.py` (numpy/cv2 bila tersedia). Direktori aktif: `/root/opencode/chess-agent/` (salinan sinkron di repo `stb/`). Log: `bridge.log`, `engine_loop.log`. State: `bridge_state.json`, frame terakhir: `last_frame.jpg`, cache host Mi 17: `.cdp_direct_host`.

## Auto-start systemd

| Unit | Isi | File repo |
| --- | --- | --- |
| `chess-bridge.service` | `python3 -u bridge.py --external`, `Restart=always` (`RestartSec=2`), `KillMode=process`, log ke `bridge.log` | `stb/chess-bridge.service` |
| `chess-engine.service` | `Requires=chess-bridge.service`, `After=network-online.target chess-bridge.service`, `python3 -u mi17_engine_loop.py --direct auto --bridge http://127.0.0.1:8765`, `Restart=always` (`RestartSec=3`), log ke `engine_loop.log` | `stb/chess-engine.service` |

Keduanya `enabled` (hidup saat boot). `sh -c 'exec … >> log 2>&1'` dipakai karena systemd 237 belum mendukung `StandardOutput=append:`.

**Gate agen:** `GET /state` mengembalikan `"agent": self.arena is not None` (ditambah `"clients": 1/0`). Engine loop hanya menyentuh CDP WS langsung ke Mi 17 saat `agent:true`; saat iQOO Start ditekan (`hello` arena), loop langsung aktif, dan saat agen putus loop tidur.

```sh
systemctl status chess-bridge.service chess-engine.service
systemctl restart chess-bridge.service chess-engine.service
journalctl -u chess-bridge.service -u chess-engine.service -n 40 --no-pager
curl -s http://127.0.0.1:8765/state
```

## Otoritas FEN (`bridge.py`)

- `_load_state()` memulihkan `fen`, `side`, `viewSide`, dan `fen_history` (maks `HISTORY_MAX = 60`) dari `STATE_PATH` (`CHESS_BRIDGE_STATE`, default `bridge_state.json`); `FRAME_PATH` bisa dioverride lewat `CHESS_BRIDGE_FRAME`, dan `CHESS_BRIDGE_READ_ONLY=1` melarang `_save_state()` menulis disk (untuk uji terisolasi).
- **Bukti state (`fen_proven`):** state dari disk/klaim belum dipercaya sampai `frame_proves_state()` / `POST /frame` membuktikan FEN 64/64 terhadap `FRAME_PATH` (orientasi yang menang mengoreksi `viewSide`/`side`). `GET /state` menyertakan `"fen_proven"`, dan `calibrate` saat `hello` serta `cmd_setup`/`cmd_set_fen` di `mi17_engine_loop.py` ditahan bila `fen_proven:false`. `authoritative_fen()` menghitung `state_proven` dari `fen_matches(fen, obs_eff)[0] == 64` (bukan dari teks `proof`), sehingga `unique_transition` 64/64 tak memicu `STALL` palsu; setiap pembaruan `state["fen"]` langsung dipersistenkan lewat `_save_state()`.
- `authoritative_fen(claimed, source, obs)` mengumpulkan semua kandidat yang dibuktikan frame baru (`claimed`/state/posisi awal/riwayat) dengan:
  - `obs` = okupansi 64 petak dari `last_frame.jpg` (`board_occ.classify_occ`), diuji pada orientasi `b` (`obs`) dan `w` (`obs[::-1]` lewat `obs_aligned()`);
  - `collect()` = tepat satu transisi legal 1–2 ply dari basis yang cocok 64/64;
  - terima hanya bila tepat satu FEN unik di `variants`, kalau tidak → `None` (tahan FEN, minta `resync`).
- `mismatch_persists(obs)` mensyaratkan okupansi salah yang sama pada ≥2 frame dalam jendela 12 dtk (status agen datang tiap ~4,5 dtk).
- `HIGHLIGHT_MAX_BAD = 2`, `fen_tolerant_ok()` / `tolerant_hold()`: bila mismatch menetap dan ≤2 petak bedanya hanya `• ↔ W/B` (highlight skak/last-move), tahan FEN otoritatif terakhir + `resync` highlight-tolerant untuk menyegarkan baseline agen.
- **HOLD:** `tolerant_hold` membatasi usia pola bad-square yang sama ke `TOLERANT_HOLD_MAX_S = 6.0` dtk; `DESYNC` untuk gestur yang sama ≥`DESYNC_RETRY_LIMIT = 2` kali dalam `DESYNC_WINDOW_S = 30.0` dtk tanpa bukti 64/64 juga memicu HOLD. Saat `hold=True`: `authoritative_fen()` berhenti mengeluarkan FEN, `request_resync()` menahan pengiriman resync, dan `GET /state` menyertakan `"hold": true, "hold_reason": ...` agar `mi17_engine_loop.py` pause. HOLD lepas otomatis begitu ada bukti fisik 64/64 baru (`_clear_hold()` di `authoritative_fen()`), mis. saat partai baru dimulai.
- `single_color_flip()` menerima klaim `opponent_move`/`played` yang cocok 63/64 dengan frame fisik bila satu-satunya beda adalah warna bidak terbalik; 63 petak lain tetap cocok 100% dengan FEN deterministik agen.
- `resync-gate` self-heal: sebelum menahan `request_resync()` karena FEN state tak cocok 64/64, bridge mencoba membuktikan posisi fisik terbaru dari frame yang sama (`authoritative_fen(None, "resync-gate", obs=obs)`).
- HOLD ambiguitas turn: bila okupansi yang sama menghasilkan ≥2 kandidat yang bertentangan, bridge menandai HOLD setelah `TOLERANT_HOLD_MAX_S` dan menghentikan loop resync.
- `request_resync()` ditahan bila FEN state tidak cocok 64/64 dengan frame terakhir (kecuali highlight-tolerant masih dalam batas usia).
- `calibrate_msg()` memakai `board_geom.QUAD_N` ternormalisasi (0..1); `calibrate_sent_socket` mencegah banjir kalibrasi dan dilewati bila agen sudah `calibrated=true`, quad & orientasi otoritatif, serta FEN dibuktikan 64/64. `replay_sent` + `last_play_ts` membatasi `play` saat `hello` sekali per posisi dan hanya bila bestmove berusia < 20 dtk.
- **Identitas frame pembuktian (`X-Frame-Seq`, v1.0.63):** gerbang settling tidak lagi di STB. APK meng-upload frame yang diklasifikasikan lewat `POST /frame` + header `X-Frame-Seq = previewSeq` sebelum WS `played`/`opponent_move` membawa `seq` sama; `POST /frame` menyimpan `frame_seq` dan mengisi cache okupansi instan, lalu `wait_frame_seq(seq)` menunggu maks 0,35 dtk bila WS mendahului HTTP (tanpa `snapshot`). Gerbang 2 screenshot asli ada di APK (`stableSeq`/`noteStable()`). `tolerant_destination_flip()` mem-pruning basis yang beda >5 petak dari okupansi teramati.
- **Konfirmasi `play`:** `_play_confirmed()` menahan `play` ke-2 sampai `play` ke-1 terbukti 64/64 (atau 1 ply lawan, timeout 20 dtk); `POST /play` membalas `{ok, held}`.
- **Antrean `queued_play`:** bila agen terputus atau `send_text()` gagal, UCI disimpan dan di-replay saat `hello` hanya bila frame fisik 64/64 membuktikan posisi sebelum play itu dan uci legal; dibersihkan pada `POST /side` / `POST /fen`. Antrean ini aktif di `--external`; hanya replay `hello` lama yang tak aktif tanpa `engine_peer`.
- **Ketahanan WS & STALL:** `handle_json` dibungkus `try/except Exception` + `traceback.print_exc()` agar satu pesan buruk tak memutus WS arena; bila agen terhubung namun tak ada kemajuan terverifikasi >`STALL_WARN_S = 25.0` dtk, `check_stall()` mencatat `STALL` + `stalled:true` di `/state` dan mengirim maksimal satu `request_resync()` per 20 dtk (tetap gerbang 64/64/HOLD, tanpa play buta).

## Kalibrasi & setup Mi 17

- `hello` menahan FEN 1-ply basi: bila `claimed` dan `state` sepakat namun frame hanya membuktikan tepat 1 langkah legal dari baseline itu, baseline dipertahankan + minta snapshot.
- `opponent_move` menerima klaim agen 64/64 = `prev + uci`: bila cache `last_frame.jpg` tertinggal 1 frame sehingga `authoritative_fen()` mengembalikan `prev`, klaim agen yang cocok placement/giliran/rokade dengan `prev + uci` legal diterima. Klaim yang tidak cocok ditolak dan meminta frame baru.
- `mi17_engine_loop.py`: `cmd_setup` dilewati hanya bila `playerSide` cocok **dan** FEN WebView sama dengan FEN bridge atau tepat 1 langkah CPU di depannya (`cpu_reply_uci()`); delay 12 dtk pembuka CPU hanya saat agen Putih.

## Klasifier `board_occ.py`

- `DARK_DELTA = 48`, ambang kanal B `-40` / tepi Laplacian `> 20`, `START_FEN` standar.
- `classify_occ()` menghasilkan 64 char `'.'/'W'/'B'`; `fen_matches()`, `expected_occupancy()`, dan pencarian transisi legal unik memakai aturan catur (`python-chess` bila terpasang, fallback `ChessRules`).
- Frame animasi (60–63/64) ditolak sebagai transien; frame bersih 64/64 berikutnya diterima.

## Mode & opsi CLI

```sh
python3 -u bridge.py --external          # mode aktif: play dari POST /play / engine loop
python3 -u bridge.py --sf /path/stockfish --threads 1 --hash 32 --movetime 2000
```

WS juga menerima `role=engine` (`?role=engine`) untuk bestmove eksternal. Detail endpoint & pesan ada di `arsitektur.md`.

## Operasi proses

Otoritas FEN tetap di STB berdasarkan bukti 64/64; pengecualian sempit hanya `opponent_move` deterministik 64/64 dari agen yang tepat `prev + uci` legal. `moveHistory` WebView Mi 17 sengaja kosong saat sinkron FEN (lihat `agen-mi17.md`). Penghentian proses memakai PID dari `systemctl status` atau `systemctl restart`, bukan `pkill -f 'python3 -u /root/opencode/chess-agent/bridge.py'` karena pola itu cocok dengan shell peluncur.
