# Chess Board Agent — sisi STB (deployment aktif)

Orkestrasi **CPU-vs-CPU**: agen gestur di **iQOO** (`192.168.50.84`, non-root) melawan **Stockfish 19 Full** di **Mi 17** (`com.fajar.catur`), dengan **STB** (`192.168.50.106:8765`) sebagai otoritas FEN/quad/viewSide.

Dokumentasi teknis lengkap: [`docs/README.md`](docs/README.md) (salinan identik di `stb/docs/` repo dan `/root/opencode/chess-agent/docs/` di STB).

```text
docs/
├── README.md        ← indeks & ringkasan komponen
├── arsitektur.md    ← topologi, alur 1 langkah, matriks otoritas, protokol WS/HTTP
├── agen-iqoo.md     ← APK agen gestur v1.0.63
├── agen-stb.md      ← bridge.py :8765, systemd, otoritas FEN & recovery
├── agen-mi17.md     ← WebView + Stockfish 19 Full di Mi 17, CDP, engine loop
├── operasional.md   ← runbook, log, troubleshooting, riwayat perubahan
└── pengembangan.md  ← peta path, alur build/rilis, checklist
```

## Start cepat

```sh
systemctl status chess-bridge.service chess-engine.service
curl -s http://127.0.0.1:8765/state          # "agent": true saat tombol Start agen iQOO ditekan
tail -f bridge.log engine_loop.log
```

Bridge dan engine loop auto-start lewat systemd (`Restart=always`); engine loop tidur saat `agent:false`. Mi 17 terhubung lewat **WS CDP langsung** ke modul KernelSU `mi17_cdp_direct` (`:9239`), tanpa log daemon. Berkas aktif: `bridge.py`, `board_occ.py`, `board_geom.py`, `mi17_engine_loop.py`, `mi17_webview_bridge.py`, `cdp_direct.c`, `module/`, `bridge_state.json`, `last_frame.jpg`, `.cdp_direct_host`.
