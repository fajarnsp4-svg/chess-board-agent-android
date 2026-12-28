# Runbook operasional & riwayat akar bug

## Menjalankan / menghentikan partai

1. Pastikan kedua service aktif: `systemctl status chess-bridge.service chess-engine.service`.
2. Di iQOO: izin Accessibility + Overlay + tangkap layar sudah aktif → tekan **「Start agen」** di overlay (Start + auto-kalibrasi otomatis). Tunggu status `Auto-kalibrasi OK` / `Orientasi otoritatif dari STB`.
3. Buka app catur di iQOO dan mulai partai baru; biarkan `com.fajar.catur` di Mi 17 tetap foreground (1 instance).
4. Cek `curl -s localhost:8765/state` → `agent:true`, `clients:1`, `fen` berubah tiap langkah; `tail -f engine_loop.log` menunjukkan `CPU (giliran agen) -> play ...` tiap ~6–8 dtk.
5. Stop agen: tombol **「Stop agen」** di overlay (overlay tetap tampil; **「×」** hanya menyembunyikan overlay). Engine loop otomatis tidur (`agent:false`).

> **Jangan ganggu partai berjalan**: hindari `am start`/UI automation yang menarik fokus, jangan change/relaunch overlay atau `com.fajar.catur` saat ada yang menonton, jangan kirim input UI ke TV.

## Log & artinya

| Log | Isi penting |
| --- | --- |
| `bridge.log` | `hello: FEN otoritatif`, `hello: FEN 1-ply ... ditahan`, `-> resync`, `-> calibrate`, `lawan: <uci> conf 1.00`, `opponent_move <uci> diterima dari klaim agen 64/64`, `lawan <uci> DITOLAK`, `played <uci>`, `-> play`, `resync ditahan`, `status ... phone_t=<ms HP>` |
| `engine_loop.log` | `agen iQOO terhubung/putus; loop tidur`, `setup sisi agen=...`, `WebView sudah sesuai playerSide=...`, `sinkron FEN`, `CPU (giliran agen) -> play`, `bestmove ... tak sah`, `HOLD dari bridge`, `STOP: gestur ... gagal 3 kali` |
| `journalctl -u chess-*.service` | start/restart systemd; `engine_loop.log` mencatat `mode=direct WS <host>` |
| `su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh status'` | `running:1`, `clients:1`, `devtools:webview_devtools_remote_<pid>`, `fg` harus `com.fajar.catur` saat partai (bukan `ai.opencode.mobilecode`); `autostart` = toggle auto-start modul |

`phone_t` pada `status` adalah epoch ms dari HP iQOO — berguna mengukur jeda nyata di sisi agen (bukan jam STB).

## Tabel troubleshooting

| Gejala | Penyebab terverifikasi | Tindakan / status perbaikan |
| --- | --- | --- |
| Mi 17 "diam" ~40+ dtk setelah mulai partai baru | **v1.0.55**: watchdog `takeScreenshot` di dalam `shotTask` → callback mandek mengunci loop frame (`phone_t` 42,0 dtk di 19:24:11→19:24:53); bridge menahan FEN dengan benar | **v1.0.56** watchdog independen 2,2 dtk + `shotSeq` → over-install APK di iQOO |
| Agen verifikasi gestur diam tanpa status | `awaitingBoard` tak punya timeout saat `motion > 0,02` terus | **v1.0.56** watchdog 12 dtk → `desync` + `get_fen`/`resync` |
| WebView `gameOver: true` padahal partai jalan ("Remis pengulangan 3x") | `cmd_set_fen` mengisi `moveHistory` dengan state duplikat → `rebuildSeenPositions()` false remis | **sudah diperbaiki**: `moveHistory=[]`, `__fenPly` wrapper hanya di `sfPlan()` |
| CPU mikir ~4 dtk lalu berhenti / stuck 62–64 | Floating/freeform window → `topResumedActivity` menyesatkan → `onPause()` `sfCancel()`; `cmd_set_fen` mengosongkan `moveHistory` → selalu `opening:true` | **sudah diperbaiki**: `--windowingMode 1`, `foreground_ok` via `mCurrentFocus`, `__fenPly` |
| Mismatch 62/64 persisten (mis. `d3:B/.`, `d2:./W`) | Highlight skak merusak ≤2 petak | **sudah diperbaiki**: `tolerant_hold()` tahan FEN + `resync` highlight-tolerant, tidak menebak |
| `HOLD: okupansi toleran e2:B/.,f2:./W ...` setelah raja Putih digerakkan tangan ke petak highlight (00:49:55 → 00:50:03, Mi 17 diam) | Highlight hangat menekan kanal B pada bidak putih hingga < -40 → salah kelas `'B'`; v1.0.56 hanya memakai B+edge | **v1.0.59**: konfirmasi `deltaR < 0` + override `deltaB < -90` di `BoardDetector.occFromBlue` & `board_occ.occupancy_detail` → over-install APK di iQOO; log mismatch kini memuat `B=,R=,E=` |
| Partai macet 01:22:46–01:23:49 (`d6:./B(B=-50,R=-16,E=19)`, state 61/64, `resync ditahan`, agen `C4D5` lalu putus, `clients: 0`) | Regresi v1.0.57: `DARK_R_CONFIRM = -18` terlalu ketat, menolak pion hitam asli ber-`deltaR -16/-17` (`d6/e5/c7`); STB v1.0.57 vs APK v1.0.56 tak sinkron → `0 kandidat FEN` | **v1.0.59**: `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90` di kedua klasifier; 0 perubahan pada frame nyata 64/64 dan 0 false-negative tambahan pada log ≥60/64 |
| Partai kalah timeout 01:38:31–01:40+ (`e8:W/B(B=-120,R=-3,E=42)`, `b5:W/.`, `f1:./W`, state 61/64; `opponent_move f1b5` tak pernah dikirim) | Regresi v1.0.58: `-12` menolak raja Hitam `e8` di highlight skak merah Bb5+ (R naik ke -3) → STB & APK sama-sama tak bisa membuktikan `f1b5` | **v1.0.59**: `deltaR < 0` (semua bidak hitam nyata R<0) + override `deltaB < -90` → `f1b5` terbaca 64/64; over-install APK di iQOO |
| Frame 60–63/64 sesaat (`a7:W/B`, bidak meluncur) | Animasi belum selesai | Ditolak sengaja (`0 kandidat FEN`, `resync ditahan`); tunggu frame 64/64 |
| `hold:true` di `/state`, log `HOLD: okupansi toleran ...` / `gestur ... gagal 2 kali` / `kandidat FEN ambigu ...` | Bidak benar-benar hilang (19:50 ratu putih g3 lenyap saat drag Qxg6, 63/64 `g3:./W`), DESYNC berulang, atau kandidat turn bertentangan → bridge berhenti memaksa FEN basi, engine loop pause | **Tidak perlu restart service**: mulai **partai baru** di iQOO (bukti 64/64 baru melepaskan HOLD otomatis). Jangan tekan Start ulang pada posisi lama yang sudah rusak |
| Pion lawan 2 kotak di iQOO tapi 1 kotak di Mi 17 (`e4:W/., e3:./W` 60–62/64, `0 kandidat FEN`) | Frame mid-animasi double-push terbaca di petak tengah (`e2e3`), lalu menghasilkan 2 kandidat turn (`b` vs `w`) → deadlock | HOLD ambiguitas + `resync-gate` self-heal + reconnect `hello` memulihkan posisi fisik. Gerbang 2-frame pion di STB **sudah dicabut (20:29)** karena memperlambat semua langkah pion ~30–44 dtk; perbaikan akar ada di agen iQOO (2 frame stabil sebelum `opponent_move`) |
| Langkah lawan (pion/ratu/gajah) mandek ~44 dtk, log `0 kandidat FEN` dengan `a7:W/B` | Satu petak warna bidak terbalik pada frame overlay → `claimed 63/64` ditolak, agen diam sampai watchdog | **sudah diperbaiki (20:33)**: `single_color_flip()` menerima 1 warna-flip pada klaim agen bila 63 petak lain cocok 100%; `resync-gate` memulihkan state bila agen sudah diam |
| `clients:0`, `agent:false` | Agen iQOO Stop / WS putus | Normal: engine loop tidur; tekan Start agen (atau cek `WS putus` + jaringan) |
| `cdp_direct` / WS Mi 17 mati | Modul `mi17_cdp_direct` di HP dimatikan, `autostart=0`, atau IP berubah | Buka WebUI modul **Mi 17 CDP Direct Bridge** (atau tombol Action) → **Start** / aktifkan **Auto-start**; alternatif `su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh start'` (atau `autostart-on`). Cek `curl -s -H 'Host: 127.0.0.1:9239' http://192.168.50.218:9239/__ctl/ping`, lalu `systemctl restart chess-engine.service`. Discovery otomatis lewat `MI17_CDP_HOST` → cache `.cdp_direct_host` → Tailscale `100.102.251.34` → LAN `192.168.50.218` → ARP MAC `ba:fc:09:00:7a:8b`. **Tidak ada fallback ADB**; daemon/WebUI tanpa log |
| Setup awal Mi 17 berantakan / bestmove lama ter-post (`bestmove ... tak sah`, `replay play` usang) | WebView masih memegang FEN partai sebelumnya dengan `playerSide` sama, atau replay `hello` tanpa batas umur | **sudah diperbaiki (22:40)**: `cmd_setup` dilewati hanya bila FEN WebView sama / tepat 1 langkah CPU di depan; replay `hello` dibatasi `<20 dtk`; delay maks 12 dtk hanya saat agen Putih |
| Saat agen Putih, papan Mi 17 setup awal kebalik (Hitam bawah) + delay ~12 dtk baru balik normal | `resetGame()` WebView menyetel `viewSide = playerSide` (= `b` saat agen Putih), lalu loop menunggu pembuka CPU 12 dtk penuh karena `moveCount` di `caturGames` masih partai lama | **sudah diperbaiki (`f6da700`, `362fb91`, `8e6cbbc`)**: `cmd_setup(cl, webview_side, view_side)` langsung menerapkan orientasi otoritatif STB; pembuka CPU terdeteksi dari `cpu_reply_uci()` dengan sisi CPU = `side` + `lastRecordedUci`, selesai ~1 dtk setelah Stockfish jalan; jeda tunggu juga langsung dibatalkan bila `side`/`fen`/`agent`/`hold` berubah (kasus perpindahan Putih→Hitam 1 dtk setelah hello, dulu menunggu 12 dtk penuh sebelum setup ulang) |
| Langkah lawan pertama/awal hilang (`lawan: <uci>` tapi FEN tak berubah, atau `lawan <uci> DITOLAK`) | iQOO reconnect → auto-kalibrasi ~14 dtk membuat `last_frame.jpg` STB tertinggal 1 frame; `authoritative_fen` memilih `state (64/64)` pralangkah; atau `hello` mendorong FEN 1-ply sisa partai lama | **sudah diperbaiki (22:55)**: `opponent_move` menerima klaim agen deterministik 64/64 yang tepat = `prev + uci` legal; `hello` menahan FEN 1-ply basi saat `claimed` & `state` sepakat; `calibrate` dilewati bila agen sudah terkalibrasi & FEN terbukti 64/64 |
| Bridge/engine mati mendadak | Proses ikut mati bersama shell peluncur (dulu) | **sudah diperbaiki**: systemd `Restart=always` aktif saat boot & saat iQOO Start |
| False-negative drag → tap-ulang / gestur 3x gagal | Race `cmd_set_fen()`→`restoreLive()` `setTimeout(cpuMove, 300)` & replay ganda | **v1.0.52**: `gameToken++`, `sfCancel`, `cpu_reply_uci`, backoff, replay sekali per posisi |

## Riwayat akar bug (ringkas, kronologis)

- **v1.0.52** — False-negative drag & race `restoreLive()`/`cmd_set_fen`; solusi: `gameToken++`, `sfCancel()`, `stopPonderTicker()`, `cpu_reply_uci()`, backoff, replay sekali.
- **v1.0.53** — Start agen = start + auto-kalibrasi; overlay satu tombol; paket catur otomatis.
- **v1.0.54** — `calibrate` sekali per koneksi WS arena baru; fallback quad otoritatif.
- **v1.0.55** — Overlay bisa ditutup (`×`); recovery highlight-tolerant; `foreground_ok` via `mCurrentFocus`; `moveHistory` dari `fullmove_number` (di STB kemudian dikoreksi ke `__fenPly`).
- **systemd + STB (commit `7f6cc61`, `3e72bb6`)** — Auto-start bridge/engine + gate `agent`; akar false remis 3x; `--windowingMode 1` fullscreen.
- **v1.0.56 (commit `89f0ff5`)** — Watchdog `takeScreenshot` independen + `awaitingBoard` 12 dtk; dokumentasi terpusat `docs/`.
- **Jalur final WS CDP langsung (commit `c680d46`, `89c048d`, `eb79a04`)** — modul KSU `mi17_cdp_direct` `:9239` → `@webview_devtools_remote_<pid>`, penghapusan total ADB/`adb-auto`/`adb forward` dari jalur catur, penghapusan log daemon & panel log WebUI.
- **Setup & sinkron final 2026-12-28 (commit `c6dfd67`, `9bf4f27`, `2a4fbb4`, `9f7e1f3`)** — delay 12 dtk hanya agen Putih; setup Mi 17 dilewati hanya bila FEN cocok / 1 langkah CPU; replay bestmove `<20 dtk`; `calibrate` tidak dipaksa pada koneksi baru yang sudah otoritatif; klaim agen 64/64 = `prev + uci` diterima saat frame STB basi; `hello` menahan FEN 1-ply basi.
- **v1.0.57 (2026-12-29)** — Konfirmasi kanal R (`DARK_R_CONFIRM = -18`) pada klasifikasi bidak hitam di iQOO (`BoardDetector.occFromBlue`) & STB (`board_occ.occupancy_detail`) agar highlight hangat tak mengubah bidak putih jadi `'B'`; metrik `B/R/E` pada `[DIAG]` & log mismatch.
- **v1.0.58 (2026-12-29)** — `DARK_R_CONFIRM = -12`: perbaiki regresi v1.0.57 yang menolak pion hitam nyata (`deltaR -16/-17` di `d6/e5/c7`) sehingga STB & APK sinkron kembali; unit test `occFromBlueDarkRConfirmKeepsRealBlackPawns`.
- **v1.0.59 (2026-12-29)** — `DARK_R_CONFIRM = 0` + `DARK_B_OVERRIDE = -90`: perbaiki regresi v1.0.58 yang menolak raja Hitam `e8` di highlight skak merah (`B=-120,R=-3`, `f1b5`/Bb5+ → kalah timeout); `'B'` bila `deltaB < -40` dan (`deltaR < 0` atau `deltaB < -90`), highlight hangat pada bidak putih (`deltaR >= +16`, `deltaB >= -88`) tetap ditolak; unit test `occFromBlueDarkRZeroAndDeepBKeepBlackKingUnderCheckHighlight`.
- **Pembersihan setup reconnect (2026-12-29, STB saja, APK v1.0.59 tak berubah)** — `mi17_engine_loop.py`: lewati `resetGame()` bila `playerSide` WebView sudah sesuai (cukup `cmd_set_fen`), gerbang ulang FEN bridge + WebView sebelum menjalankan Stockfish, dan kembalikan WebView ke FEN bridge bila bestmove terlanjur dimainkan dari FEN basi; `bridge.py`: `replay play` saat hello hanya bila okupansi fisik 64/64 sesuai FEN state. Menutup kasus `01:47:50 bestmove d8d5 tak sah` dan `01:48:02 replay play e7e5` pada papan yang masih `e2e4` (62/64 → kalibrasi ulang).
- **Gerbang settling + replay start (2026-12-29, STB `3c0326c`, `3643a52`)** — `opponent_move` hanya diterima dari 2 frame identik / snapshot konfirmasi (tolak frame tengah drag `d7d6` → `d7d5`); `replay play` saat hello hanya pada reconnect terkalibrasi & quad/orientasi otoritatif (tak menggerakkan papan pada Start agen baru).
- **v1.0.60 (2026-12-29)** — Hilangkan delay 3,4 dtk (`2200+1200 ms`) sebelum auto-kalibrasi saat `Start agen`: `requestAutoCalibrate()` langsung minta frame segar & kalibrasi dari frame <1 dtk, atau `processCanonicalFrame()` mengambil frame berikutnya segera (`lastAutoTry=0`) memakai quad otoritatif STB; orientasi otoritatif dari STB tetap diprioritaskan.

## Verifikasi cepat setelah perubahan

```sh
systemctl --no-pager is-active chess-bridge.service chess-engine.service
curl -s http://127.0.0.1:8765/state
cd /root/opencode/chess-agent && python3 -m py_compile bridge.py mi17_webview_bridge.py mi17_engine_loop.py
cd /root/tmp/opencode/chess-board-agent-android && python3 -m py_compile stb/*.py && git status --short
```
