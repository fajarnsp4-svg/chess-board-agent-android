# Panduan pengembangan, build & rilis

Mulai dari `docs/README.md`, lalu dokumen per komponen yang relevan. Dokumen ini berdampingan dengan kode aktif di STB dan dicerminkan ke `stb/docs/` di repo.

## Peta path

| Keterangan | STB (aktif) | Repo GitHub |
| --- | --- | --- |
| Folder dokumentasi | `/root/opencode/chess-agent/docs/` | `stb/docs/` |
| Kode STB aktif | `/root/opencode/chess-agent/*.py` | `stb/*.py` (salinan sinkron) |
| Modul KSU Mi 17 | `/root/opencode/chess-agent/cdp_direct.c`, `module/`; deploy `/data/adb/modules/mi17_cdp_direct/` | `stb/cdp_direct.c`, `stb/module/` |
| Unit systemd aktif | `/etc/systemd/system/chess-{bridge,engine}.service` | `stb/chess-{bridge,engine}.service` |
| Sumber APK agen iQOO | — | `app/src/main/java/com/fajar/chessagent/` |
| Aset WebView Mi 17 | `/tmp/opencode/chess-agent/mi17_index.html`, `mi17_engine.js`, `/tmp/opencode/stockfish_apk.js` | sumber di repo `chess-vs-cpu-android` |
| Artefak APK terbaru | `/root/tmp/opencode/chess-v1063-apk/chess-board-agent-arm64-apk/app-arm64-v8a-debug.apk` | rilis GitHub `v1.0.63` |

Repo: `fajarnsp4-svg/chess-board-agent-android`, `main` = `master`.

## Alur perubahan & rilis APK

1. Edit Java di `app/src/main/java/com/fajar/chessagent/`, perbarui `APP_VERSION` (`AgentController.java`), `versionName`/`versionCode` (`app/build.gradle`), dan dokumentasi `README.md` + `stb/docs/`.
2. Sinkronkan `stb/*.py` dan `stb/chess-*.service` bila ada perubahan STB; jalankan `python3 -m py_compile stb/*.py`.
3. `git add -A && git commit && git push origin main` → CI `.github/workflows/build-apk.yml` menjalankan `gradle testDebugUnitTest`, `gradle assembleDebug`, dan mengunggah artifact `chess-board-agent-arm64-apk`.
4. `gh run list --limit 1` → `gh run watch <id> --exit-status` → `gh run download <id> -n chess-board-agent-arm64-apk -D /tmp/opencode/apk_v10XX`.
5. Verifikasi sertifikat APK v2 (pair `0x7109871a` → signer → `signed_data` → `certificates`) tetap `6A:6C:63:D3:22:5A:83:77:26:E2:0F:91:24:75:DB:95:E5:8D:6E:90:9C:0A:B8:D7:AE:2D:C0:A0:5D:8B:11:CB`, lalu `gh release create v1.0.XX <apk> --title ... --notes ...`.
6. Over-install APK di iQOO, lalu tekan **Start agen**. Selama sertifikat sama, izin Accessibility/Overlay/MediaProjection tetap tersimpan.
7. Salin `stb/docs/*.md` ke `/root/opencode/chess-agent/docs/`, commit & push agar kedua salinan identik.

## Konvensi teknis

- **Bukti catur = okupansi 64/64 deterministik** dari klasifier yang sama di APK dan STB (`BoardDetector.occFromBlue` ↔ `board_occ.py`).
- **Diagnostik iQOO** memakai analisis statis kode serta `status`/`phone_t` yang dikirim ke `bridge.log`.
- **Mi 17 = WS CDP langsung** lewat modul KernelSU `mi17_cdp_direct`: biner root `bin/cdp_direct` meneruskan TCP `:9239` ke `@webview_devtools_remote_<pid>`; kontrol lewat `ctl.sh`, WebUI, atau tombol Action; auto-start diatur lewat `service.sh`/toggle. Permission modul `root:root`, folder `755`, `module.prop`/`webroot/*` `644`. CDP WS tidak terenkripsi → hanya di LAN/Tailscale.
- **Proses bridge/engine** dikelola systemd (`systemctl restart`), bukan `pkill -f 'python3 -u /root/opencode/chess-agent/bridge.py'` karena pola itu cocok dengan shell peluncur.
- **Build APK** dijalankan lewat GitHub Actions, bukan kompilasi lokal di STB.

## Checklist perubahan

- [ ] Otoritas FEN/quad/viewSide tetap di STB berdasarkan bukti 64/64.
- [ ] Frame <64/64 tetap ditolak tanpa inferensi langkah.
- [ ] Mi 17 tetap menjalankan tepat satu Activity foreground (`mCurrentFocus=com.fajar.catur`, `--windowingMode 1`).
- [ ] `moveHistory` tetap `[]` dan `__fenPly` hanya dipinjam di `sfPlan()`.
- [ ] `agent:false` membuat engine loop tidur tanpa menyentuh CDP.
- [ ] `hello` menahan FEN 1-ply basi, replay bestmove `<20 dtk`, dan `opponent_move` menerima klaim agen 64/64 = `prev + uci`.
- [ ] Loop tangkap iQOO memiliki watchdog `shotSeq` dan `awaitingBoard`.
- [ ] Settling 2 screenshot `previewSeq` berbeda tetap di APK; `POST /frame` + `X-Frame-Seq` mengirim byte JPEG yang sama dengan yang diklasifikasikan, tanpa gerbang settling di bridge.
- [ ] Sertifikat APK tetap sama agar over-install aman.
- [ ] `stb/docs/*.md` di STB dan repo sinkron.
