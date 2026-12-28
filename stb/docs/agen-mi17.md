# Agen Mi 17 (CPU Stockfish via WebView + CDP)

Perangkat target utama: **Xiaomi Mi 17** (`pudding`/`25113PN0EG`, Android 16, slot `_a`, LAN `192.168.50.218`, Tailscale `100.102.251.34` sebagai fallback bila aktif), app **`com.fajar.catur`** (WebView + Stockfish 19 Full, aset `assets/index.html`, `assets/engine.js`, `assets/stockfish_apk.js`). **Sejak 2026-12-28 = WebSocket CDP langsung, TANPA ADB**: modul KernelSU Next **`mi17_cdp_direct`** (`/data/adb/modules/mi17_cdp_direct/`, biner aarch64 statis root `bin/cdp_direct`, **tanpa log**) mendengar TCP `:9239` dan meneruskan ke `@webview_devtools_remote_<pid>` yang di-resolve ulang per koneksi dari `/proc/net/unix` + `/proc/<pid>/cmdline`. Endpoint control `/__ctl/fg`, `/__ctl/act_count`, `/__ctl/launch`, `/__ctl/ping` menggantikan `adb shell dumpsys`/`am start`; panel log WebUI juga sudah dihapus agar ringan. `ctl.sh` = satu-satunya kontrol daemon (`start|stop|restart|status|boot|autostart-on|autostart-off|toggle`), dipanggil WebUI (`ksu.exec`) / tombol Action; `service.sh` = auto-start saat boot bila `autostart=1`. Permission modul wajib `root:root`, folder `755`, `module.prop`/`webroot/*` `644` agar terbaca KSU Manager non-root. STB menemukan host lewat `MI17_CDP_HOST` → cache `.cdp_direct_host` → Tailscale `100.102.251.34` → LAN `192.168.50.218` → ARP MAC `ba:fc:09:00:7a:8b`. **Tidak ada fallback ADB**; CDP WS tidak terenkripsi → LAN/Tailscale saja, jangan expose internet.

## Komponen

| File | Peran |
| --- | --- |
| `mi17_engine_loop.py` | Loop: baca `GET /state` → gate `agent` → sinkron FEN → `cmd_cpu_move()` → `POST /play` + replay `play` bila perlu |
| `mi17_webview_bridge.py` | Klien CDP Python stdlib: `discover_direct_host()` → `ws://<host>:9239/devtools/page/...`; `cmd_state`, `cmd_setup`, `cmd_set_fen`, `cmd_cpu_move`, `cmd_feed`, `cmd_view_side`, `ctl_fg`/`ctl_act_count`/`ctl_launch` |
| `cdp_direct.c`, `module/` | Forwarder TCP→abstract Unix socket DevTools (tanpa log) + paket modul KSU (`module.prop`, `skip_mount`, `ctl.sh`, `service.sh`, `action.sh`, `uninstall.sh`, `webroot/` WebUI tanpa panel log) |
| `/tmp/opencode/chess-agent/mi17_index.html`, `mi17_engine.js`, `/tmp/opencode/stockfish_apk.js` | Aset WebView yang diinjeksi/dipakai (sumber sinkron dengan `com.fajar.catur`) |

Pemetaan sisi: `playerSide` = sisi lawan yang langkahnya terdeteksi di iQOO, `cpuSide` = sisi agen iQOO / Stockfish. Bila agen iQOO Hitam → `playerSide=w`, `cpuSide=b`, `viewSide=b`.

## Alur 1 giliran CPU (`mi17_engine_loop.py`)

1. Gate: `GET /state` → bila `agent:false` atau `hold:true`, tidur (tidak menyentuh CDP). Bila baru terhubung, log `[engine-loop] agen iQOO terhubung; engine loop aktif`.
2. Bila `side != configured_side`: cek `cmd_state()`. `cmd_setup(webview_side, view_side)` **dilewati** hanya bila `playerSide` cocok **dan** FEN WebView sama dengan FEN bridge atau tepat 1 langkah CPU di depannya (`cpu_reply_uci()`); selain itu `cmd_setup` reset bersih (mencegah bestmove partai lama ter-post ke partai baru). Karena `resetGame()` di WebView menyetel `viewSide = playerSide` (saat agen Putih → `playerSide=b`, papan kebalik), `cmd_setup` langsung menerapkan `view_side` otoritatif dari bridge. Delay **maks 12 dtk** menunggu pembuka CPU hanya saat agen Putih (`webview_side == "b"`), dan langsung selesai begitu FEN WebView = tepat 1 langkah CPU legal dari FEN bridge + `lastRecordedUci` sesuai (tidak lagi menunggu penuh 12 dtk karena `moveCount` di `caturGames` masih berisi partai lama).
3. Orientasi mengikuti `viewSide` (`cmd_view_side`); bila `st.fen != webview.fen`: `cmd_set_fen()` + verifikasi ulang (3 percobaan, `cpu_reply_uci()` bila WebView sudah lebih dulu memainkan CPU), backoff 10 dtk bila gagal.
4. `ensure_foreground()` bila perlu, lalu `cmd_cpu_move()` (start bila belum jalan; `start=False` untuk menunggu pencarian berjalan tanpa `sfCancel()`).
5. `bestmove` → `POST /play {"uci": ...}` ke bridge; simpan `last_play`, tangani retry/opening dengan `play` sekali per posisi (maks 3 percobaan, `pending_play` satu bestmove per posisi).

## Invarian `cmd_set_fen()` (akar bug yang sudah diperbaiki)

```js
gameToken++;
if (typeof sfCancel === 'function') sfCancel();
if (typeof stopPonderTicker === 'function') stopPonderTicker();
localStorage.removeItem('caturGames');
localStorage.setItem('caturLive', <state FEN>);
const ok = restoreLive();
// matikan setTimeout(cpuMove, 300) dari restoreLive() dengan gameToken;
// cmd_set_fen memanggil cpuMove sendiri setelah verifikasi FEN
```

- **`moveHistory` sengaja `[]`** (jujur). Mengisinya dengan `[placeholder] * plies` dulu memicu `restoreLive()` → `restoreState()` → `rebuildSeenPositions()` menghitung hash posisi yang sama berkali-kali → `resultText()` mengembalikan **"Remis (pengulangan 3x)."** → `gameOver = true` → Stockfish & pondering berhenti.
- Fase pembukaan (`sfPlan()` membaca `moveHistory.length < 6`) dihitung dari `fullmove_number` lewat `window.__fenPly`, **dipinjamkan hanya selama pemanggilan `sfPlan()`** oleh wrapper `window.__sfPlanWrapped`, lalu dikembalikan. `cmd_setup()` mereset `__fenPly = 0` saat partai baru.
- Terbukti: ply 3 → profil opening (5 dtk), ply 7 → non-opening (10 dtk), `moveHistory.length` tetap 0, `seenPositions.size = 1`, `gameOver = false`.

## Foreground & fullscreen (wajib)

- `MainActivity.onPause()` mengirim stop ke Stockfish & membatalkan pondering → **tepat satu Activity `com.fajar.catur` foreground** saat partai.
- `foreground_pkg()` di `ctl.sh` membaca **`mCurrentFocus`** lewat `dumpsys window` di HP (bukan `topResumedActivity`, yang menyesatkan saat floating window), diekspos sebagai `/__ctl/fg`; `act_count` dari `ActivityManager` diekspos sebagai `/__ctl/act_count`.
- `ensure_foreground()` memanggil **`/__ctl/launch?act=N`** di modul KSU (bukan `adb shell am start`): `FLAG_ACTIVITY_REORDER_TO_FRONT` (`0x00020000`) + `--windowingMode 1` (fullscreen, mengeluarkan task dari freeform/floating agar `mCurrentFocus` benar-benar di `com.fajar.catur`), tanpa membuat Activity/WebView duplikat.
  - Bila terdeteksi duplikat Activity (`act_count > 1`), sekali dilakukan force-stop + `/__ctl/launch?act=0`, lalu reconnect CDP (`drop_cdp`).
- CDP `launch=False` dalam mode normal; `Cdp` mencetak `[cdp] PERINGATAN: com.fajar.catur di background; onPause() akan menghentikan Stockfish.` bila warning muncul — `ensure_foreground()` menanganinya tiap giliran CPU.

## Perilaku Stockfish — BY DESIGN, TIDAK DIUBAH

Sesuai keputusan user, tidak ada perubahan pada logika mikir/ponder:

- `MAX_THINK_MS = 5000` dengan early-stop adaptif (`minDepth`, `minThinkMs`, `softMs`, konvergensi 3 kedalaman stabil spread ≤4 cp) → durasi 2–5 dtk adalah normal, bukan hang.
- `sfPlan()`: 6 ply pertama = opening (`ponderThinkMs = 5000`), setelahnya `ponderThinkMs = 10000` (`MAX_PONDER_MS`), `minDepth 27`, `maxDepth 30`.
- Ticker menghapus teks "Stockfish 19 ponder (prediksi)..." saat `!sfPonderLive()`.

## Diagnostik cepat (tanpa ADB)

```sh
cd /root/opencode/chess-agent
# Di Mi 17 lewat KSU WebUI / Action atau root shell:
su -c 'sh /data/adb/modules/mi17_cdp_direct/ctl.sh status'
# {"running":1,"pid":...,"autostart":1,"port":9239,"clients":1,"devtools":"webview_devtools_remote_...","fg":"com.fajar.catur"}

# Dari STB:
curl -s -H 'Host: 127.0.0.1:9239' "http://$(cat .cdp_direct_host):9239/__ctl/ping"
python3 mi17_webview_bridge.py --direct auto state
python3 - <<'PY'
import json, mi17_webview_bridge as m
c = m.Cdp(m.discover_direct_host(), launch=False)  # direct WS tanpa ADB
print(json.dumps(m.cmd_state(c), ensure_ascii=False))
print(c.eval("JSON.stringify({fenPly:window.__fenPly,wrapped:!!window.__sfPlanWrapped,histLen:moveHistory.length,seen:seenPositions.size,plan:sfPlan()})"))
PY
```
