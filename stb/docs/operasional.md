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
| `bridge.log` | `hello: FEN otoritatif`, `-> resync`, `-> calibrate`, `lawan: <uci> conf 1.00`, `played <uci>`, `-> play`, `DITOLAK (frame transien)`, `resync ditahan`, `status ... phone_t=<ms HP>` |
| `engine_loop.log` | `agen iQOO terhubung/putus; loop tidur`, `sinkron FEN`, `CPU (giliran agen) -> play`, `Stockfish belum selesai dalam 90 dtk`, `game over`, `STOP: gestur ... gagal 3 kali` |
| `journalctl -u chess-*.service` | start/restart systemd; `engine_loop.log` mencatat `mode=direct WS <host>` |
| `dumpsys window \\| grep mCurrentFocus` | harus `com.fajar.catur/...MainActivity` saat partai (bukan `ai.opencode.mobilecode`) |

`phone_t` pada `status` adalah epoch ms dari HP iQOO — berguna mengukur jeda nyata di sisi agen (bukan jam STB).

## Tabel troubleshooting

| Gejala | Penyebab terverifikasi | Tindakan / status perbaikan |
| --- | --- | --- |
| Mi 17 "diam" ~40+ dtk setelah mulai partai baru | **v1.0.55**: watchdog `takeScreenshot` di dalam `shotTask` → callback mandek mengunci loop frame (`phone_t` 42,0 dtk di 19:24:11→19:24:53); bridge menahan FEN dengan benar | **v1.0.56** watchdog independen 2,2 dtk + `shotSeq` → over-install APK di iQOO |
| Agen verifikasi gestur diam tanpa status | `awaitingBoard` tak punya timeout saat `motion > 0,02` terus | **v1.0.56** watchdog 12 dtk → `desync` + `get_fen`/`resync` |
| WebView `gameOver: true` padahal partai jalan ("Remis pengulangan 3x") | `cmd_set_fen` mengisi `moveHistory` dengan state duplikat → `rebuildSeenPositions()` false remis | **sudah diperbaiki**: `moveHistory=[]`, `__fenPly` wrapper hanya di `sfPlan()` |
| CPU mikir ~4 dtk lalu berhenti / stuck 62–64 | Floating/freeform window → `topResumedActivity` menyesatkan → `onPause()` `sfCancel()`; `cmd_set_fen` mengosongkan `moveHistory` → selalu `opening:true` | **sudah diperbaiki**: `--windowingMode 1`, `foreground_ok` via `mCurrentFocus`, `__fenPly` |
| Mismatch 62/64 persisten (mis. `d3:B/.`, `d2:./W`) | Highlight skak merusak ≤2 petak | **sudah diperbaiki**: `tolerant_hold()` tahan FEN + `resync` highlight-tolerant, tidak menebak |
| Frame 60–63/64 sesaat (`a7:W/B`, bidak meluncur) | Animasi belum selesai | Ditolak sengaja (`0 kandidat FEN`, `resync ditahan`); tunggu frame 64/64 |
| `hold:true` di `/state`, log `HOLD: okupansi toleran ...` / `gestur ... gagal 2 kali` / `kandidat FEN ambigu ...` | Bidak benar-benar hilang (19:50 ratu putih g3 lenyap saat drag Qxg6, 63/64 `g3:./W`), DESYNC berulang, atau kandidat turn bertentangan → bridge berhenti memaksa FEN basi, engine loop pause | **Tidak perlu restart service**: mulai **partai baru** di iQOO (bukti 64/64 baru melepaskan HOLD otomatis). Jangan tekan Start ulang pada posisi lama yang sudah rusak |
| Pion lawan 2 kotak di iQOO tapi 1 kotak di Mi 17 (`e4:W/., e3:./W` 60–62/64, `0 kandidat FEN`) | Frame mid-animasi double-push terbaca di petak tengah (`e2e3`), lalu menghasilkan 2 kandidat turn (`b` vs `w`) → deadlock | HOLD ambiguitas + `resync-gate` self-heal + reconnect `hello` memulihkan posisi fisik. Gerbang 2-frame pion di STB **sudah dicabut (20:29)** karena memperlambat semua langkah pion ~30–44 dtk; perbaikan akar ada di agen iQOO (2 frame stabil sebelum `opponent_move`) |
| Langkah lawan (pion/ratu/gajah) mandek ~44 dtk, log `0 kandidat FEN` dengan `a7:W/B` | Satu petak warna bidak terbalik pada frame overlay → `claimed 63/64` ditolak, agen diam sampai watchdog | **sudah diperbaiki (20:33)**: `single_color_flip()` menerima 1 warna-flip pada klaim agen bila 63 petak lain cocok 100%; `resync-gate` memulihkan state bila agen sudah diam |
| `clients:0`, `agent:false` | Agen iQOO Stop / WS putus | Normal: engine loop tidur; tekan Start agen (atau cek `WS putus` + jaringan) |
| `cdp_direct` / WS Mi 17 mati | Modul `mi17_cdp_direct` di HP dimatikan atau IP berubah | Buka WebUI modul **Mi 17 CDP Direct Bridge** (atau tombol Action) → **Start**; alternatif `su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh start'`. Cek `curl -s -H 'Host: 127.0.0.1:9239' http://192.168.50.218:9239/__ctl/ping`, lalu `systemctl restart chess-engine.service`. Discovery otomatis lewat `MI17_CDP_HOST` → cache `.cdp_direct_host` → Tailscale → ARP MAC `ba:fc:09:00:7a:8b`. **Tidak ada fallback ADB** |
| Bridge/engine mati mendadak | Proses ikut mati bersama shell peluncur (dulu) | **sudah diperbaiki**: systemd `Restart=always` aktif saat boot & saat iQOO Start |
| False-negative drag → tap-ulang / gestur 3x gagal | Race `cmd_set_fen()`→`restoreLive()` `setTimeout(cpuMove, 300)` & replay ganda | **v1.0.52**: `gameToken++`, `sfCancel`, `cpu_reply_uci`, backoff, replay sekali per posisi |

## Riwayat akar bug (ringkas, kronologis)

- **v1.0.52** — False-negative drag & race `restoreLive()`/`cmd_set_fen`; solusi: `gameToken++`, `sfCancel()`, `stopPonderTicker()`, `cpu_reply_uci()`, backoff, replay sekali.
- **v1.0.53** — Start agen = start + auto-kalibrasi; overlay satu tombol; paket catur otomatis.
- **v1.0.54** — `calibrate` sekali per koneksi WS arena baru; fallback quad otoritatif.
- **v1.0.55** — Overlay bisa ditutup (`×`); recovery highlight-tolerant; `foreground_ok` via `mCurrentFocus`; `moveHistory` dari `fullmove_number` (di STB kemudian dikoreksi ke `__fenPly`).
- **systemd + STB (commit `7f6cc61`, `3e72bb6`)** — Auto-start bridge/engine + gate `agent`; akar false remis 3x; `--windowingMode 1` fullscreen.
- **v1.0.56 (commit `89f0ff5`)** — Watchdog `takeScreenshot` independen + `awaitingBoard` 12 dtk; dokumentasi terpusat `docs/`.

## Verifikasi cepat setelah perubahan

```sh
systemctl --no-pager is-active chess-bridge.service chess-engine.service
curl -s http://127.0.0.1:8765/state
cd /root/opencode/chess-agent && python3 -m py_compile bridge.py mi17_webview_bridge.py mi17_engine_loop.py
cd /tmp/opencode/chess-board-agent-android && python3 -m py_compile stb/*.py && git status --short
```
