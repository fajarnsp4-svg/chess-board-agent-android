# Agen Mi 17 (CPU Stockfish via WebView + CDP)

Perangkat target utama: **Xiaomi Mi 17** (`pudding`/`25113PN0EG`, Android 16, slot `_a`), app **`com.fajar.catur`** (WebView + Stockfish 19 Full, aset `assets/index.html`, `assets/engine.js`, `assets/stockfish_apk.js`). ADB wireless via Tailscale `100.102.251.34:45405` (port dinamis) atau LAN saat satu subnet; **target aktif saat ini** `192.168.50.218:38127` (cache `/root/opencode/chess-agent/.adb_target`, dipulihkan otomatis oleh `/usr/local/bin/adb-auto -force` di `chess-engine.service`).

## Komponen

| File | Peran |
| --- | --- |
| `mi17_engine_loop.py` | Loop: baca `GET /state` → gate `agent` → sinkron FEN → `cmd_cpu_move()` → `POST /play` + replay `play` bila perlu |
| `mi17_webview_bridge.py` | Klien CDP Python stdlib: temukan socket `webview_devtools_remote_<pid>` → `adb forward` lokal `:9233` → WS CDP; `cmd_state`, `cmd_setup`, `cmd_set_fen`, `cmd_cpu_move`, `cmd_feed`, `cmd_view_side`, `foreground_ok`, `ensure_foreground` |
| `/tmp/opencode/chess-agent/mi17_index.html`, `mi17_engine.js`, `/tmp/opencode/stockfish_apk.js` | Aset WebView yang diinjeksi/dipakai (sumber sinkron dengan `com.fajar.catur`) |

Pemetaan sisi: `playerSide` = sisi lawan yang langkahnya terdeteksi di iQOO, `cpuSide` = sisi agen iQOO / Stockfish. Bila agen iQOO Hitam → `playerSide=w`, `cpuSide=b`, `viewSide=b`.

## Alur 1 giliran CPU (`mi17_engine_loop.py`)

1. Gate: `GET /state` → bila `agent:false`, `time.sleep(0.5)` & lanjut (tidak menyentuh ADB/CDP). Bila baru terhubung, log `[engine-loop] agen iQOO terhubung; engine loop aktif`.
2. Bila `st.fen != webview.fen` (atau `playerSide` beda): `cmd_set_fen(target, player_side, cpu_side)` lalu verifikasi ulang; backoff bila sinkron gagal.
3. Pastikan orientasi (`cmd_view_side`), `ensure_foreground()` bila perlu, lalu `cmd_cpu_move()` (start bila belum jalan; `start=False` untuk menunggu pencarian berjalan tanpa `sfCancel()`).
4. `bestmove` → `POST /play {"uci": ...}` ke bridge; simpan `last_play`, tangani retry/opening dengan `play` sekali per posisi.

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
- `foreground_ok()` membaca **`mCurrentFocus`** (bukan `topResumedActivity`, yang menyesatkan saat floating window).
- `ensure_foreground()` memakai `am start --windowingMode 1 -f 0x00020000 -n com.fajar.catur/.MainActivity`:
  - `0x00020000` = `FLAG_ACTIVITY_REORDER_TO_FRONT` (tidak membuat Activity/WebView duplikat);
  - `--windowingMode 1` (fullscreen) mengeluarkan task dari **freeform/floating window** — dalam freeform `mCurrentFocus` tetap di app lain walau jendela catur terlihat, sehingga `onPause()` mematikan Stockfish.
  - Bila terdeteksi duplikat Activity, dilakukan `am force-stop` sekali lalu reconnect CDP.
- CDP `launch=False` dalam mode normal; `Cdp` mencetak `[cdp] PERINGATAN: com.fajar.catur di background; onPause() akan menghentikan Stockfish.` bila warning muncul — `ensure_foreground()` menanganinya tiap giliran CPU.

## Perilaku Stockfish — BY DESIGN, TIDAK DIUBAH

Sesuai keputusan user, tidak ada perubahan pada logika mikir/ponder:

- `MAX_THINK_MS = 5000` dengan early-stop adaptif (`minDepth`, `minThinkMs`, `softMs`, konvergensi 3 kedalaman stabil spread ≤4 cp) → durasi 2–5 dtk adalah normal, bukan hang.
- `sfPlan()`: 6 ply pertama = opening (`ponderThinkMs = 5000`), setelahnya `ponderThinkMs = 10000` (`MAX_PONDER_MS`), `minDepth 27`, `maxDepth 30`.
- Ticker menghapus teks "Stockfish 19 ponder (prediksi)..." saat `!sfPonderLive()`.

## Diagnostik cepat

```sh
cd /root/opencode/chess-agent
T=$(cat .adb_target)
/opt/platform-tools/adb -s "$T" shell "dumpsys window | grep mCurrentFocus"
/opt/platform-tools/adb -s "$T" shell "dumpsys activity activities | grep -F 'com.fajar.catur U=0' | head -2"
python3 - <<'PY'
import json, mi17_webview_bridge as m
c = m.Cdp(open('.adb_target').read().strip(), 9233, False)
print(json.dumps(m.cmd_state(c), ensure_ascii=False))
print(c.eval("JSON.stringify({fenPly:window.__fenPly,wrapped:!!window.__sfPlanWrapped,histLen:moveHistory.length,seen:seenPositions.size,plan:sfPlan()})"))
PY
```
