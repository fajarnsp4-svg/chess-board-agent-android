# Panduan lanjut untuk sesi OpenCode baru

Jika sesi chat baru dibuka untuk mengembangkan sistem ini, mulai dengan membaca `docs/README.md` di folder ini lalu dokumen per agen yang relevan. Semua konteks teknis sudah ditaruh di satu folder yang sama dengan kode aktif STB dan dicerminkan ke repo GitHub.

## Peta path (STB ↔ PC/Windows)

| Keterangan | STB (aktif) | Repo GitHub |
| --- | --- | --- |
| Folder dokumen terpusat | `/root/opencode/chess-agent/docs/` | `/root/tmp/opencode/chess-board-agent-android/stb/docs/` |
| Kode STB aktif | `/root/opencode/chess-agent/*.py` | `stb/*.py` (salinan sinkron) |
| Modul KSU Mi 17 | `/root/opencode/chess-agent/cdp_direct.c`, `module/`; deploy `/data/adb/modules/mi17_cdp_direct/` | `stb/cdp_direct.c`, `stb/module/` |
| Unit systemd aktif | `/etc/systemd/system/chess-{bridge,engine}.service` | `stb/chess-{bridge,engine}.service` |
| Sumber APK agen iQOO | — | `app/src/main/java/com/fajar/chessagent/` |
| Aset WebView Mi 17 | `/tmp/opencode/chess-agent/mi17_index.html`, `mi17_engine.js`, `/tmp/opencode/stockfish_apk.js` | sumber di repo `chess-vs-cpu-android` |
| Artefak APK terbaru | `/tmp/opencode/apk_v1056/app-arm64-v8a-debug.apk` | rilis GitHub `v1.0.56` |

Padanan path PC-only: `C:\Users\Administrator\AppData\Local\Temp\opencode\` → `/root/opencode/`.

Repo: `fajarnsp4-svg/chess-board-agent-android`, branch `master` (baseline `9f7e1f3`). Akun GitHub rutin `fajarnsp4-svg` (delegasi penuh; jangan cetak token). Perangkat lain: Mi 17 target utama (`192.168.50.218`); TV Samsung `192.168.50.138` via `/usr/local/bin/tvplay`.

## Alur perubahan & rilis APK

1. Edit Java di `app/src/main/java/com/fajar/chessagent/`, perbarui `APP_VERSION` (`AgentController.java`), `versionName`/`versionCode` (`app/build.gradle`), dan dokumentasi `docs/` + `README.md`.
2. Sinkron `stb/*.py` dan `stb/chess-*.service` dari `/root/opencode/chess-agent/` & `/etc/systemd/system/` bila ada perubahan STB; cek `python3 -m py_compile stb/*.py`.
3. `git add -A && git commit && git push origin master` → CI `.github/workflows/build-apk.yml` otomatis (`gradle testDebugUnitTest`, `gradle assembleDebug`, upload artifact `chess-board-agent-arm64-apk`).
4. `gh run list --limit 1` → `gh run watch <id> --exit-status` → `gh run download <id> -n chess-board-agent-arm64-apk -D /tmp/opencode/apk_v10XX`.
5. **Verifikasi sertifikat** tetap `6A:6C:63:D3:22:5A:83:77:26:E2:0F:91:24:75:DB:95:E5:8D:6E:90:9C:0A:B8:D7:AE:2D:C0:A0:5D:8B:11:CB` (APK v2 signing block, pair `0x7109871a` → signer → `signed_data` → `certificates`), lalu `gh release create v1.0.XX <apk> --title ... --notes ...`.
6. User meng-over-install manual di iQOO (tanpa ADB), lalu tekan **Start agen**. Tidak perlu uninstall/ulang izin selama sertifikat sama.

## Aturan & kebiasaan penting

- **Jangan ganggu permainan/tontonan yang berjalan**: tunda perubahan APK/STB yang berdampak sampai partai dibatalkan; jangan kirim input UI TV/HP atau menarik `com.fajar.catur` ke foreground tanpa perlu.
- **Bukti catur = okupansi 64/64 deterministik**, bukan `readimg`/OCR/`uiautomator dump`. Untuk gambar biasa (screenshot/foto) di STB wajib `readimg` sesuai AGENTS.md global, tapi **jangan** dipakai untuk memverifikasi papan catur.
- **iQOO tanpa ADB**: segala diagnosa iQOO harus lewat analisis statis kode + `status`/`phone_t` yang dikirim ke `bridge.log`, bukan logcat HP. Untuk bug non-deterministik, analisis statis lebih tajam daripada cek live.
- **Jangan ubah perilaku mikir/ponder Stockfish** (`MAX_THINK_MS=5000`, `MAX_PONDER_MS=10000` / 5000 opening) — keputusan eksplisit user.
- **Mi 17 = WS CDP langsung, TANPA ADB sama sekali** (modul KernelSU `mi17_cdp_direct`, `cdp_direct` root TCP `:9239` → `@webview_devtools_remote_<pid>`, **tanpa log daemon / panel log WebUI**; `ctl.sh` + WebUI start/stop manual + toggle auto-start). Tidak ada `adb-auto` / `adb forward` / `.adb_target` di engine loop. CDP WS tidak terenkripsi → hanya di LAN/Tailscale, jangan expose ke internet. Permission modul `root:root`, folder `755`, `module.prop`/`webroot/*` `644`.
- **Jangan `pkill -f 'python3 -u /root/opencode/chess-agent/bridge.py'`** (pola cocok shell sendiri → exit 143). Pakai `systemctl restart` atau PID.
- **Sinkronisasi dokumentasi**: setiap kali ada perubahan arsitektur/akar bug, perbarui folder ini lalu salin ke `stb/docs/` di repo (`cp -r docs/ /root/tmp/opencode/chess-board-agent-android/stb/docs/`), commit & push agar sesi OpenCode lain selalu menemukan dokumentasi yang sama persis.

## Checklist saat menambah fitur/perbaikan

- [ ] Apakah perubahan menempel pada **satu sumber kebenaran** FEN/quad/viewSide di STB?
- [ ] Apakah frame <64/64 tetap ditolak (tidak ada tebakan langkah)?
- [ ] Apakah Mi 17 tetap **1 Activity foreground** (`mCurrentFocus=com.fajar.catur`, `--windowingMode 1`)?
- [ ] Apakah `moveHistory` tetap `[]` dan `__fenPly` hanya dipinjam di `sfPlan()`?
- [ ] Apakah `agent:false` membuat engine loop tidur tanpa menyentuh CDP?
- [ ] Apakah `hello` menahan FEN 1-ply basi, replay bestmove `<20 dtk`, dan `opponent_move` tidak membuang klaim agen 64/64 = `prev + uci`?
- [ ] Apakah loop tangkap iQOO punya jalur keluar bila callback mandek (`shotSeq` watchdog) dan `awaitingBoard` ber-watchdog?
- [ ] Apakah sertifikat APK tetap sama (over-install aman)?
- [ ] Apakah `docs/*.md` di STB **dan** `stb/docs/*.md` di repo sudah sinkron?
