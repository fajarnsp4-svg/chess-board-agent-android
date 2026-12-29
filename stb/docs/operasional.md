# Runbook operasional & riwayat perubahan

## Menjalankan / menghentikan partai

1. Pastikan kedua service aktif: `systemctl status chess-bridge.service chess-engine.service`.
2. Di iQOO: izin Accessibility + Overlay + tangkap layar aktif → tekan **「Start agen」** di overlay (Start + auto-kalibrasi). Status yang diharapkan: `Auto-kalibrasi OK` / `Orientasi otoritatif dari STB`.
3. Buka app catur di iQOO dan mulai partai; `com.fajar.catur` di Mi 17 tetap foreground (1 instance).
4. Cek `curl -s localhost:8765/state` → `agent:true`, `clients:1`, `fen` berubah tiap langkah; `tail -f engine_loop.log` mencatat `CPU (giliran agen) -> play ...`.
5. Stop agen: tombol **「Stop agen」** di overlay (overlay tetap tampil; **「×」** hanya menyembunyikan overlay). Engine loop tidur otomatis (`agent:false`).

## Log

| Log | Isi penting |
| --- | --- |
| `bridge.log` | `hello: FEN otoritatif`, `hello: FEN 1-ply ... ditahan`, `-> resync`, `-> calibrate`, `lawan: <uci> conf 1.00`, `opponent_move <uci> diterima dari klaim agen 64/64`, `lawan <uci> DITOLAK`, `played <uci>`, `-> play`, `resync ditahan`, `status ... phone_t=<ms HP>` |
| `engine_loop.log` | `agen iQOO terhubung/putus; loop tidur`, `setup sisi agen=...`, `WebView sudah sesuai playerSide=...`, `sinkron FEN`, `CPU (giliran agen) -> play`, `bestmove ... tak sah`, `HOLD dari bridge`, `STOP: gestur ... gagal 3 kali` |
| `journalctl -u chess-*.service` | start/restart systemd; `engine_loop.log` mencatat `mode=direct WS <host>` |
| `su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh status'` | `running:1`, `clients:1`, `devtools:webview_devtools_remote_<pid>`, `fg` = `com.fajar.catur` saat partai; `autostart` = toggle auto-start modul |

`phone_t` pada `status` adalah epoch ms dari HP iQOO (bukan jam STB), dipakai untuk mengukur jeda di sisi agen.

## Troubleshooting

| Gejala | Penyebab | Penanganan |
| --- | --- | --- |
| Loop frame iQOO sunyi >2,2 dtk saat awal partai / transisi UI | v1.0.55: watchdog `takeScreenshot` berada di dalam `shotTask`, sehingga callback yang mandek mengunci loop | v1.0.56: watchdog independen 2,2 dtk + `shotSeq`; over-install APK |
| Agen verifikasi gestur diam tanpa status | `awaitingBoard` tanpa timeout saat `motion > 0,02` terus | v1.0.56: watchdog 12 dtk → `desync` + `get_fen`/`resync` |
| WebView `gameOver: true` padahal partai berjalan ("Remis pengulangan 3x") | `cmd_set_fen` mengisi `moveHistory` dengan state duplikat → `rebuildSeenPositions()` false remis | `moveHistory=[]`, `__fenPly` wrapper hanya di `sfPlan()` |
| CPU berhenti / stuck pada 62–64 | Floating/freeform window membuat `topResumedActivity` menyesatkan → `onPause()` memanggil `sfCancel()`; `cmd_set_fen` mengosongkan `moveHistory` → selalu `opening:true` | `--windowingMode 1`, `foreground_ok` via `mCurrentFocus`, `__fenPly` |
| Mismatch 62/64 persisten (mis. `d3:B/.`, `d2:./W`) | Highlight skak mengubah ≤2 petak | `tolerant_hold()` menahan FEN + `resync` highlight-tolerant |
| `HOLD: okupansi toleran e2:B/.,f2:./W ...` | Highlight hangat menekan kanal B pada bidak putih hingga < -40 → salah kelas `'B'` | v1.0.59: konfirmasi `deltaR < 0` + override `deltaB < -90` di `BoardDetector.occFromBlue` & `board_occ.occupancy_detail`; log mismatch memuat `B=,R=,E=`; over-install APK |
| State 61/64 dengan `d6:./B(B=-50,R=-16,E=19)`, `0 kandidat FEN` | v1.0.57: `DARK_R_CONFIRM = -18` terlalu ketat, menolak pion hitam asli (`deltaR -16/-17`) | v1.0.59: `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90` di kedua klasifier |
| State 61/64 dengan `e8:W/B(B=-120,R=-3,E=42)`, `b5:W/.`, `f1:./W`, `opponent_move f1b5` tak terkirim | v1.0.58: `-12` menolak raja Hitam di highlight skak merah | v1.0.59: `deltaR < 0` + override `deltaB < -90`; over-install APK |
| Frame 60–63/64 sesaat (`a7:W/B`, bidak meluncur) | Animasi belum selesai | Ditolak (`0 kandidat FEN`, `resync ditahan`); tunggu frame 64/64 |
| `hold:true` di `/state`, log `HOLD: okupansi toleran ...` / `gestur ... gagal 2 kali` / `kandidat FEN ambigu ...` | Bidak hilang saat drag (63/64), DESYNC berulang, atau kandidat turn bertentangan → bridge menahan FEN, engine loop pause | Mulai partai baru di iQOO (bukti 64/64 baru melepaskan HOLD otomatis). Restart service tidak diperlukan |
| Pion lawan 2 kotak di iQOO tapi 1 kotak di Mi 17 (`e4:W/., e3:./W` 60–62/64) | Frame mid-animasi double-push terbaca di petak tengah (`e2e3`) → 2 kandidat turn | HOLD ambiguitas + `resync-gate` self-heal + reconnect `hello` memulihkan posisi fisik; agen mengirim `opponent_move` hanya dari 2 frame identik (settling) |
| Langkah lawan mandek, log `0 kandidat FEN` dengan `a7:W/B` | Satu petak warna bidak terbalik pada frame overlay → `claimed 63/64` ditolak | `single_color_flip()` menerima 1 warna-flip bila 63 petak lain cocok 100%; `resync-gate` memulihkan state |
| Banteng lawan sudah di `d8` di iQOO (`A8D8` 64/64) tapi Mi 17 diam, log `d8:W/B(B=-79,R=+1,E=27)` → `resync ditahan: FEN state 63/64` → `STALL` (10:13:00–10:13:30) | v1.0.59 `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90` menolak bidak Hitam di highlight last-move hangat lembut (`R=+0.8`, `B=-79.8`) sehingga terbaca `'W'`; tiga konsumen bukti (`tolerant_destination_flip`, `request_resync`, `fen_proven`) tak sepakat | v1.0.62 skor `deltaB + 0.75*deltaR < -65` di `BoardDetector.occFromBlue` & `board_occ.occupancy_detail` → 64/64 fisik, `fen_proven:true`; over-install APK v1.0.62 di iQOO. `tolerant_destination_flip()` tetap sebagai fallback bila APK lama belum diperbarui |
| `clients:0`, `agent:false` | Agen iQOO Stop / WS putus | Normal: engine loop tidur; tekan Start agen atau periksa koneksi |
| `cdp_direct` / WS Mi 17 mati | Modul `mi17_cdp_direct` dimatikan, `autostart=0`, atau IP berubah | Buka WebUI **Mi 17 CDP Direct Bridge** (atau tombol Action) → Start / aktifkan Auto-start; alternatif `su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh start'`. Cek `curl -s -H 'Host: 127.0.0.1:9239' http://192.168.50.218:9239/__ctl/ping`, lalu `systemctl restart chess-engine.service`. Discovery: `MI17_CDP_HOST` → `.cdp_direct_host` → Tailscale `100.102.251.34` → LAN `192.168.50.218` → ARP MAC `ba:fc:09:00:7a:8b` |
| Setup awal Mi 17 berantakan, `bestmove ... tak sah`, replay `play` usang | WebView masih memegang FEN partai sebelumnya dengan `playerSide` sama, atau replay `hello` tanpa batas umur | `cmd_setup` dilewati hanya bila FEN WebView sama / tepat 1 langkah CPU di depan; replay `hello` dibatasi `<20 dtk`; delay maks 12 dtk hanya saat agen Putih |
| Saat agen Putih, orientasi setup awal terbalik (Hitam bawah) + jeda ~12 dtk | `resetGame()` menyetel `viewSide = playerSide` (= `b`), lalu loop menunggu pembuka CPU 12 dtk penuh karena `moveCount` di `caturGames` masih partai lama | `cmd_setup(cl, webview_side, view_side)` langsung menerapkan orientasi otoritatif STB; pembuka CPU terdeteksi dari `cpu_reply_uci()`; tunggu dibatalkan bila `side`/`fen`/`agent`/`hold` berubah |
| Langkah lawan awal hilang (`lawan: <uci>` tapi FEN tak berubah, atau `lawan <uci> DITOLAK`) | `last_frame.jpg` STB tertinggal 1 frame; `authoritative_fen` memilih `state` pralangkah; atau `hello` mendorong FEN 1-ply sisa partai lama | `opponent_move` menerima klaim agen 64/64 = `prev + uci`; `hello` menahan FEN 1-ply basi; `calibrate` dilewati bila agen sudah terkalibrasi & FEN terbukti 64/64 |
| Bridge/engine mati mendadak | Proses ikut mati bersama shell peluncur | systemd `Restart=always` aktif saat boot dan saat iQOO Start |
| False-negative drag → tap-ulang / gestur 3x gagal | Race `cmd_set_fen()` → `restoreLive()` `setTimeout(cpuMove, 300)` & replay ganda | v1.0.52: `gameToken++`, `sfCancel`, `cpu_reply_uci`, backoff, replay sekali per posisi |
| Crash-loop `hello` iQOO → jam habis (53 `UnboundLocalError`, reconnect tiap ~2 dtk) | `collect()` melompati inisialisasi `derived` + `handle_json` tak dibungkus exception → WS putus, `play` tak pernah sampai | `86d1def` perbaiki `collect()`; `handle_json` dibungkus `try/except` + `traceback.print_exc()` agar satu pesan buruk tak memutus WS |
| Setelah over-install APK, Start agen ×3 tetap `Kalibrasi belum ada; tidak bisa eksekusi e2e4` → `error not calibrated` → `STOP: gestur ... gagal 3 kali` → `STALL` (10:44:18–10:47:17) | `hello` menahan `calibrate` karena FEN disk masih partai lama (belum 64/64); `request_resync()` berikutnya membuktikan FEN fisik & kirim `resync` saja, padahal APK baru tak punya quad lokal → tak pernah terkalibrasi | `calibrate` yang ditahan saat `hello` ditandai per soket, lalu dikirim **sekali** dari `request_resync()` tepat setelah bukti 64/64 (`calibrate_msg` dengan quad/FEN/viewSide otoritatif); `POST /play` mengembalikan `held:true` selama penanda aktif agar engine loop tak membakar 3 retry; penanda dibersihkan saat `calibrate` terkirim, orientasi berubah, `POST /calibrate`, atau agen putus |
| `state` dari disk basi → `calibrate` orientasi salah → `cmd_set_fen` Mi17 memainkan langkah ilegal | `_load_state()` memercayai disk tanpa bukti 64/64; `calibrate` hello "tanpa gate 64/64 lokal" | `fen_proven` (64/64 terhadap frame) wajib sebelum `calibrate` hello & `cmd_setup`/`cmd_set_fen`; `GET /state` memuat `fen_proven`; `CHESS_BRIDGE_STATE`/`CHESS_BRIDGE_FRAME`/`CHESS_BRIDGE_READ_ONLY=1` mengisolasi uji dari state produksi |
| `play` disimpan saat agen putus lalu hilang saat reconnect | Mode `--external` tak punya `engine_peer` → replay `hello` mati; `finally` membersihkan `pending_play` | `queued_play` bertahan lintas disconnect, di-replay hanya bila frame fisik 64/64 membuktikan posisi sebelum play & uci legal; dibersihkan pada `POST /side` dan `POST /fen` |
| Jam hidup tapi tak ada kemajuan terverifikasi (>25 dtk) | Gerbang settling/HOLD/resync berulang tanpa pembacaan jam | `STALL` di log & `GET /state` (`stalled:true`) + satu `request_resync()` ter-gerbang 64/64 tiap 20 dtk; tanpa play buta atau pelonggaran bukti papan |
| `FEN bridge belum terbukti 64/64` berulang + `STALL` saat langkah sudah 64/64 (09:44:11→09:44:44, 33 dtk) | `state_proven` di `authoritative_fen()` keliru mengecek teks `"(64/64)"` pada `proof`; `unique_transition` (`[state + e1g1]`) adalah bukti 64/64 penuh tapi tak memuat teks itu | `state_proven` dihitung langsung dari `fen_matches(fen, obs_eff)[0] == 64`; `_save_state()` dipanggil pada setiap pembaruan `state["fen"]` (sebelumnya disk tertinggal 1 ply saat restart → 09:42:32 `fen_proven:false` 66 dtk & partai reset) |
| APK rilis v1.0.61 tampak seperti source lama (kalibrasi manual, tanpa `occFromBlue`) | Tag `v1.0.42`–`v1.0.60` menunjuk ke commit `ef390dc` (basis v1.0.42) karena rilis dibuat dari default branch `main` yang tertinggal, sementara kode asli v1.0.52–v1.0.60 ada di `master` | Tag diselaraskan ke commit aslinya, `main` = `master` (v1.0.62), `68af686` diarsipkan sebagai `archive/stale-main-68af686`; build selalu dari `main` |

## Riwayat perubahan

- **v1.0.52** — False-negative drag & race `restoreLive()`/`cmd_set_fen`; solusi: `gameToken++`, `sfCancel()`, `stopPonderTicker()`, `cpu_reply_uci()`, backoff, replay sekali.
- **v1.0.53** — Start agen = start + auto-kalibrasi; overlay satu tombol; paket catur dipelajari otomatis.
- **v1.0.54** — `calibrate` sekali per koneksi WS arena baru; fallback quad otoritatif.
- **v1.0.55** — Overlay bisa ditutup (`×`); recovery highlight-tolerant; `foreground_ok` via `mCurrentFocus`; `moveHistory` dari `fullmove_number`.
- **systemd + STB (`7f6cc61`, `3e72bb6`)** — Auto-start bridge/engine + gate `agent`; koreksi false remis 3x; `--windowingMode 1` fullscreen.
- **v1.0.56 (`89f0ff5`)** — Watchdog `takeScreenshot` independen + `awaitingBoard` 12 dtk; dokumentasi terpusat `docs/`.
- **Jalur WS CDP langsung (`c680d46`, `89c048d`, `eb79a04`)** — modul KSU `mi17_cdp_direct` `:9239` → `@webview_devtools_remote_<pid>`; penghapusan ADB/`adb-auto`/`adb forward` dari jalur catur, log daemon, dan panel log WebUI.
- **Setup & sinkron STB (`c6dfd67`, `9bf4f27`, `2a4fbb4`, `9f7e1f3`)** — delay 12 dtk hanya agen Putih; `cmd_setup` dilewati bila FEN cocok / 1 langkah CPU; replay bestmove `<20 dtk`; `calibrate` tidak dipaksa pada koneksi baru yang sudah otoritatif; klaim agen 64/64 = `prev + uci` diterima saat frame STB basi; `hello` menahan FEN 1-ply basi.
- **v1.0.57** — Konfirmasi kanal R (`DARK_R_CONFIRM = -18`) pada klasifikasi bidak hitam di iQOO (`BoardDetector.occFromBlue`) & STB (`board_occ.occupancy_detail`); metrik `B/R/E` pada `[DIAG]` & log mismatch.
- **v1.0.58** — `DARK_R_CONFIRM = -12`: penyesuaian ambang agar pion hitam nyata (`deltaR -16/-17` di `d6/e5/c7`) terbaca; unit test `occFromBlueDarkRConfirmKeepsRealBlackPawns`.
- **v1.0.59** — `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90`: `'B'` bila `deltaB < -40` dan (`deltaR < 0` atau `deltaB < -90`); raja Hitam di highlight skak merah (`B=-120,R=-3`) tetap terbaca; highlight hangat pada bidak putih (`deltaR >= +16`, `deltaB >= -88`) tetap ditolak; unit test `occFromBlueDarkRZeroAndDeepBKeepBlackKingUnderCheckHighlight`.
- **Pembersihan setup reconnect (STB, `1edbcf8`, `4e53bd3`)** — `mi17_engine_loop.py`: lewati `resetGame()` bila `playerSide` WebView sudah sesuai, gerbang FEN bridge + WebView sebelum Stockfish, kembalikan WebView ke FEN bridge bila bestmove berasal dari FEN basi; `bridge.py`: `_play_confirmed()` menahan `play` ke-2 sampai `play` ke-1 terbukti 64/64, `POST /play` membalas `{ok, held}`.
- **Gerbang settling + replay start (STB, `3c0326c`, `3643a52`)** — `opponent_move` hanya diterima dari 2 frame identik / snapshot konfirmasi; `replay play` saat hello hanya pada reconnect terkalibrasi dengan quad & orientasi otoritatif.
- **v1.0.60** — Hilangkan delay 3,4 dtk (`2200+1200 ms`) sebelum auto-kalibrasi saat `Start agen`: `requestAutoCalibrate()` meminta frame segar dan mengkalibrasi dari frame <1 dtk, atau `processCanonicalFrame()` mengambil frame berikutnya segera (`lastAutoTry=0`) memakai quad + FEN + orientasi otoritatif STB.
- **v1.0.61 (arsip, `68af686`)** — Percepat drag 650→200 ms, tetapi dibangun dari tag v1.0.60 yang menunjuk ke basis lama v1.0.42 (`versionCode 45`); disimpan sebagai `archive/stale-main-68af686`, bukan jalur rilis.
- **v1.0.62** — Lanjut dari jalur asli v1.0.60 (`versionCode 63`) + drag 200 ms dari v1.0.61; **akar warna dibenahi di kedua klasifier** (`BoardDetector.occFromBlue`, `board_occ.occupancy_detail`): tambahan skor `deltaB + 0.75*deltaR < -65` (`DARK_WARM_R_WEIGHT`, `DARK_WARM_SCORE`) menerima bidak Hitam di highlight last-move hangat (`B=-79.8,R=+0.8` → `-79.2`) sambil menolak bidak Putih ber-highlight hangat (`B=-80,R=+40` → `-50`). Menghilangkan `d8:W/B` 63/64 → 64/64 fisik tanpa melonggarkan gerbang bukti; unit test `occFromBlueSoftWarmHighlightKeepsBlackRook` + regresi terisolasi `test_color_regression.py`. Tag/commit jalur diselaraskan agar `main`, `master`, dan tag v1.0.52–v1.0.60 menunjuk ke sumber aslinya.
- **Konfirmasi warna-flip di petak tujuan (STB)** — `tolerant_destination_flip()` di `bridge.py`: satu langkah legal 1-ply yang cocok 63/64 dengan tepat 1 warna-flip di tujuan (`c8d8` → `d8:W/B`, `b8d8` → `d8:W/B`) diadopsi langsung tanpa menunggu `tolerant_hold`/HOLD; bila >1 kandidat tetap ditolak.
- **Perbaikan `UnboundLocalError` `collect()` (`86d1def`)** — `derived = None` di awal loop + `if not derived: continue`, menghentikan 53 traceback pada `hello` iQOO.
- **Hapus konfirmasi pasca-lawan 2–3 frame (`4bc7c01`)** — `opponent_move` langsung memakai bukti `authoritative_fen()` pada okupansi yang sudah lolos `_opponent_settled()`; tanpa gerbang frame tambahan.
- **Kalibrasi tertunda pasca-resync (STB)** — `calibrate` yang ditahan saat `hello` (FEN disk belum 64/64) dikirim sekali dari `request_resync()` tepat setelah FEN terbukti 64/64 fisik; `POST /play` mengembalikan `held:true` selama calibrate belum terkirim; penanda dibersihkan saat calibrate/orientasi/POST `/calibrate`/disconnect. Regresi terisolasi `/tmp/opencode/test_calibrate_deadlock.py` (reproduksi 10:44:18).
- **Ketahanan state, kalibrasi & antrean play (STB)** — `CHESS_BRIDGE_STATE` / `CHESS_BRIDGE_FRAME` / `CHESS_BRIDGE_READ_ONLY=1` untuk isolasi uji; `_load_state()` dan `note_frame()` membuktikan FEN disk 64/64 terhadap frame sebelum `calibrate` hello maupun `cmd_setup`/`cmd_set_fen` Mi 17 (`GET /state` memuat `fen_proven`); `handle_json` dibungkus `try/except` agar satu pesan buruk tak memutus WS; `queued_play` memutar ulang bestmove saat reconnect hanya bila frame fisik 64/64 membuktikan posisi sebelum play; `STALL` (>25 dtk tanpa kemajuan terverifikasi) dicatat di log/`GET /state` dengan satu `request_resync` ter-gerbang 64/64, tanpa play buta.

## Verifikasi setelah perubahan

```sh
systemctl --no-pager is-active chess-bridge.service chess-engine.service
curl -s http://127.0.0.1:8765/state
cd /root/opencode/chess-agent && python3 -m py_compile bridge.py mi17_webview_bridge.py mi17_engine_loop.py
cd /root/tmp/opencode/chess-board-agent-android && python3 -m py_compile stb/*.py && git status --short
```
