# Chess Board Agent — sisi STB (deployment aktif)

Orkestrasi **CPU-vs-CPU**: agen gestur di **iQOO** (`192.168.50.84`, non-root, tanpa ADB) melawan **Stockfish 19 Full** di **Mi 17** (`com.fajar.catur`), dengan **STB** (`192.168.50.106:8765`) sebagai otoritas FEN/quad/viewSide.

**Dokumentasi lengkap ada di satu folder: [`docs/README.md`](docs/README.md)** — sengaja dikumpulkan agar sesi chat OpenCode lain bisa langsung memahami seluruh sistem (iQOO, STB, Mi 17, operasional, pengembangan). Salinan identik ada di repo GitHub: `stb/docs/README.md`.

```text
docs/
├── README.md          ← indeks & prinsip bersama
├── arsitektur.md      ← topologi, alur 1 langkah, matriks otoritas, protokol WS/HTTP
├── agen-iqoo.md       ← APK v1.0.58: capture, klasifikasi 64/64 (B+R), gestur, watchdog
├── agen-stb.md        ← bridge.py :8765, systemd, recovery highlight-tolerant
├── agen-mi17.md       ← WebView + Stockfish, CDP, foreground/fullscreen, __fenPly
├── operasional.md     ← runbook, log, troubleshooting, riwayat akar bug v1.0.52–56
└── pengembangan.md    ← panduan sesi OpenCode baru, build/rilis, checklist
```

## Start cepat

```sh
systemctl status chess-bridge.service chess-engine.service
curl -s http://127.0.0.1:8765/state          # "agent": true saat tombol Start agen iQOO ditekan
tail -f bridge.log engine_loop.log
```

Bridge + engine loop **auto-start lewat systemd** (`Restart=always`, aktif saat boot & saat iQOO Start); engine loop tidur saat `agent:false` agar tidak mengganggu Mi 17. Mi 17 terhubung lewat **WS CDP langsung** ke modul KernelSU `mi17_cdp_direct` (`:9239`), **tanpa ADB** dan tanpa log daemon. Berkas aktif: `bridge.py`, `board_occ.py`, `board_geom.py`, `mi17_engine_loop.py`, `mi17_webview_bridge.py`, `cdp_direct.c`, `module/`, `bridge_state.json`, `last_frame.jpg`, `.cdp_direct_host`.
