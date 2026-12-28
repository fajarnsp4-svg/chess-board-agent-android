#!/usr/bin/env python3
"""Jembatan otomatis: STB bridge <-> Mi 17 com.fajar.catur (CDP WebView + Stockfish 19 Full).

Alur (mapping yang dikonfirmasi):
  - iQOO: bidak yang digerakkan agen = sisi agen (`side` di bridge);
    langkah lawan yang terdeteksi di iQOO dikirim ke Mi17 sebagai `playerSide`
    ("saya" di WebView, lewat doPlayerMove).
  - Mi17: `cpuSide` = sisi agen / Stockfish ("saya adalah CPU") → bestmove
    dikirim balik ke iQOO lewat POST /play.
  - Orientasi papan WebView (`viewSide`, warna di baris bawah) dan posisi FEN
    mengikuti iQOO secara otomatis.

Tidak perlu rebuild APK: memakai hook JS yang sudah ada di index.html.
"""

import argparse
import json
import os
import re
import subprocess
import time
import urllib.request

import chess

from mi17_webview_bridge import (ADB_BIN, Cdp, adb, cmd_cpu_move, cmd_feed,
                                 cmd_set_fen, cmd_setup, cmd_state, cmd_view_side,
                                 DIRECT_PORT, ctl_act_count, ctl_fg, ctl_launch,
                                 discover_direct_host)

# Timestamp dtk di semua log agar latency terukur.
_orig_print = print
def print(*args, **kwargs):
    _orig_print("[%s]" % time.strftime("%H:%M:%S"), *args, **kwargs)

PKG = "com.fajar.catur"


def same_position(fen1, fen2):
    """Bandingkan posisi (bidak + giliran + hak rokade), abaikan counter/ep."""
    try:
        a, b = chess.Board(fen1), chess.Board(fen2)
    except ValueError:
        return False
    return (a.board_fen() == b.board_fen()
            and a.castling_rights == b.castling_rights
            and a.turn == b.turn)


def leads_to(pre_fen, uci, post_fen):
    """Apakah uci dari pre_fen menghasilkan posisi post_fen?"""
    try:
        b = chess.Board(pre_fen)
        m = chess.Move.from_uci(uci)
        if m not in b.legal_moves:
            return False
        b.push(m)
    except ValueError:
        return False
    return same_position(b.fen(), post_fen)


def cpu_reply_uci(pre_fen, post_fen, cpu_side):
    """Bila WebView sudah tepat 1 langkah CPU legal di depan FEN jembatan,
    kembalikan UCI-nya (bukan gagal sinkron). Berguna bila restoreLive /
    onAppResume sempat menjadwalkan cpuMove sebelum verifikasi FEN selesai.
    """
    try:
        b = chess.Board(pre_fen)
    except ValueError:
        return None
    if ("w" if b.turn else "b") != cpu_side:
        return None
    cands = []
    for m in b.legal_moves:
        b.push(m)
        ok = same_position(b.fen(), post_fen)
        b.pop()
        if ok:
            cands.append(m.uci())
    return cands[0] if len(cands) == 1 else None


def get_state(base):
    with urllib.request.urlopen(base + "/state", timeout=5) as r:
        return json.loads(r.read().decode())


def post_play(base, uci, fen=None):
    body = json.dumps({"uci": uci, "fen": fen}).encode()
    req = urllib.request.Request(base + "/play", data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.loads(r.read().decode())


def current_focus(target, direct=None):
    if direct:
        return ctl_fg(direct.split(":")[0])
    try:
        out = adb(target, "shell", "dumpsys window | grep mCurrentFocus")
    except Exception:
        return None
    m = re.search(r"u0\s+([A-Za-z0-9_.$]+)/", out)
    return m.group(1) if m else None


def resolve_activity(target, pkg):
    try:
        out = adb(target, "shell", "cmd package resolve-activity --brief " + pkg)
        for line in out.splitlines():
            if "/" in line and not line.startswith("No activity"):
                return line.strip().split()[-1]
    except Exception:
        pass
    return None


TARGET_CACHE = "/root/opencode/chess-agent/.adb_target"


def detect_target():
    """Endpoint ADB yang sedang online (Tailscale/LAN/USB), bukan IP basi."""
    def cached():
        try:
            return open(TARGET_CACHE).read().strip()
        except Exception:
            return ""
    try:
        out = subprocess.check_output(
            [ADB_BIN, "devices", "-l"], timeout=15).decode("utf-8", "replace")
    except Exception:
        return cached() or "192.168.50.218:46397"
    online = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            online.append(parts[0])
    prev = cached()
    # Port dinamis: bila cache masih online, pakai itu dulu (stabil antar ply).
    if prev in online:
        return prev
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device" and "product:pudding" in line:
            t = parts[0]
            try:
                open(TARGET_CACHE, "w").write(t + "\n")
            except Exception:
                pass
            return t
    if online:
        return online[0]
    return prev or "192.168.50.218:46397"


def activity_count(target, pkg, direct=None):
    """Jumlah instance Activity unik (bukan jumlah baris di dumpsys)."""
    if direct:
        return ctl_act_count(direct.split(":")[0])
    try:
        out = adb(target, "shell",
                  "dumpsys activity activities | grep -o "
                  "'ActivityRecord{[0-9]* u0 %s/' | sort -u | wc -l" % pkg)
        return int(out.strip() or 0)
    except Exception:
        return 0


def ensure_foreground(target, pkg, reset_cdp=None, direct=None):
    """Bawa com.fajar.catur ke foreground TANPA membuat Activity/WebView baru.

    Akar hang/desync 2026-12-28 16:30–16:37: `am start -n pkg/.MainActivity`
    (launchMode=standard) tiap kali app turun ke background → 17 Activity +
    17 WebView + 17 Stockfish WASM berbagi localStorage 'caturLive' yang sama;
    satu menimpa yang lain, CDP memilih page pertama (bisa zombie), sehingga
    papan Mi17 membeku sementara bestmove tetap keluar.

    FLAG_ACTIVITY_REORDER_TO_FRONT (0x00020000) memindahkan instance yang sudah
    ada ke depan tanpa menginstansiasi ulang. Bila duplikat sudah terlanjur ada,
    force-stop sekali → tepat satu Activity/WebView, lalu reconnect CDP.
    """
    n = activity_count(target, pkg, direct)
    if n > 1:
        print("[engine-loop] Membersihkan %d instance %s → 1 instance"
              % (n, pkg), flush=True)
        if direct:
            ctl_launch(direct.split(":")[0], 0, force=True)
        else:
            adb(target, "shell", "am force-stop " + pkg)
            time.sleep(0.6)
            adb(target, "shell", "am start --windowingMode 1 -n %s/.MainActivity" % pkg)
        time.sleep(1.5)
        if reset_cdp:
            reset_cdp("instance duplikat dibersihkan")
        return current_focus(target, direct)
    if current_focus(target, direct) == pkg:
        return None
    try:
        if direct:
            # /__ctl/launch?act=N memakai FLAG_ACTIVITY_REORDER_TO_FRONT bila
            # N==1 dan --windowingMode 1, tanpa membuat WebView/Stockfish baru.
            ctl_launch(direct.split(":")[0], n)
        elif n > 0:
            # --windowingMode 1 (fullscreen) mengeluarkan task dari freeform/
            # floating window: dalam freeform mCurrentFocus tetap di app lain
            # walau Activity terlihat → onPause() mematikan Stockfish.
            adb(target, "shell",
                "am start --windowingMode 1 -f 0x00020000 -n %s/.MainActivity" % pkg)
        else:
            adb(target, "shell",
                "am start --windowingMode 1 -n %s/.MainActivity" % pkg)
        time.sleep(0.7)
    except Exception as e:
        print("[engine-loop] gagal bawa", pkg, "ke foreground:", e, flush=True)
    after = activity_count(target, pkg, direct)
    if after > 1:
        print("[engine-loop] PERINGATAN: %d Activity %s (harusnya 1)"
              % (after, pkg), flush=True)
    return current_focus(target, direct)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default=None)
    ap.add_argument("--direct", default="auto",
                    help="host[:port] cdp_direct (tanpa ADB); 'auto' = cari, '0' = pakai ADB")
    ap.add_argument("--cdp-port", type=int, default=9233)
    ap.add_argument("--bridge", default="http://127.0.0.1:8765")
    ap.add_argument("--launch", action="store_true")
    ap.add_argument("--timeout", type=int, default=90)
    args = ap.parse_args()
    base = args.bridge.rstrip("/")
    direct = None
    if args.direct == "auto":
        direct = discover_direct_host(verbose=True)
    elif args.direct not in ("0", "off", "none", ""):
        direct = args.direct if ":" in args.direct else args.direct + ":" + str(DIRECT_PORT)
    target = None if direct else (args.adb or detect_target())
    mode = ("direct WS %s" % direct) if direct else ("ADB %s" % target)

    c = None
    last_opponent = None
    configured_side = None
    print("[engine-loop] mode=%s; siap; menunggu opponent_move dari %s"
          % (mode, base), flush=True)

    def cdp():
        nonlocal c, direct
        if c is None:
            if direct is None and os.environ.get("MI17_CDP_DIRECT", "1") != "0":
                direct = discover_direct_host()
            c = Cdp(target, args.cdp_port, True, direct=direct)
        return c

    def drop_cdp(e="reset"):
        nonlocal c, configured_side, direct, target
        print("[engine-loop] CDP error, sambung ulang:", e, flush=True)
        if c is not None:
            try:
                c.close()
            except Exception:
                pass
            c = None
        if args.direct == "auto":
            h = discover_direct_host()
            if h:
                direct = h + ":" + str(DIRECT_PORT)
                target = None
            else:
                direct = None
                target = args.adb or detect_target()
        configured_side = None

    # Satu bestmove per posisi: Stockfish TIDAK dijalankan ulang selama kita
    # menunggu agen mengeksekusi / mengulang gestur yang sama.
    # pending_play = (fen_placement, uci, waktu_kirim, jumlah_percobaan)
    pending_play = None
    paused_fen = None  # posisi yang gesturnya gagal 3x → berhenti, tak loop
    search_for = None  # posisi yang cpuMove() sudah dipanggil (jangan restart search)
    sync_pause_until = 0.0  # backoff bila sinkron FEN benar-benar gagal
    active_logged = False
    hold_logged = False
    try:
        while True:
            if time.time() < sync_pause_until:
                time.sleep(0.5)
                continue
            try:
                st = get_state(base)
            except Exception as e:
                print("[engine-loop] bridge belum siap:", e, flush=True)
                time.sleep(1)
                continue

            # Engine loop hanya menyentuh ADB/CDP Mi 17 saat agen iQOO benar-
            # benar terhubung (tombol Start). Saat agen mati, loop tidur agar
            # tidak menarik com.fajar.catur ke foreground / mengganggu Mi 17.
            if not st.get("agent"):
                if active_logged:
                    print("[engine-loop] agen iQOO putus; loop tidur (Mi 17 tak diganggu)",
                          flush=True)
                    active_logged = False
                time.sleep(0.5)
                continue
            if not active_logged:
                print("[engine-loop] agen iQOO terhubung; engine loop aktif", flush=True)
                active_logged = True

            # HOLD dari bridge: okupansi fisik menetap tak terbukti 64/64
            # (mis. ratu putih lenyap dari g3 saat drag Qxg6 terputus, 63/64
            # g3:./W) atau DESYNC berulang pada gestur yang sama. Jangan
            # mengirim ulang play apalagi menyentuh ADB/CDP Mi 17; tunggu
            # bukti 64/64 / partai baru yang melepaskan HOLD di authoritative_fen.
            if st.get("hold"):
                if not hold_logged:
                    print("[engine-loop] HOLD dari bridge; pause tanpa retry play: %s"
                          % st.get("hold_reason", ""), flush=True)
                    hold_logged = True
                pending_play = None
                time.sleep(1)
                continue
            hold_logged = False

            side = st.get("side")
            view_side = st.get("viewSide")
            fen = st.get("fen")
            opp = st.get("last_opponent")
            if side not in ("w", "b"):
                time.sleep(0.35)
                continue
            placement = fen.split()[0] if fen else ""
            webview_side = "b" if side == "w" else "w"

            # Posisi berubah → reset state percobaan untuk posisi lama.
            if pending_play and pending_play[0] != placement:
                pending_play = None
                paused_fen = None
            if search_for and search_for != placement:
                search_for = None
            if paused_fen and same_position(fen, paused_fen):
                time.sleep(1)
                continue

            # Sudah ada bestmove untuk posisi ini: tunggu hasil gestur, atau
            # ulangi kirim maksimal 3 kali dengan jeda; jangan jalankan Stockfish lagi.
            if pending_play and pending_play[0] == placement:
                if st.get("hold"):
                    pending_play = None
                    time.sleep(0.5)
                    continue
                _, bm, ts, tries = pending_play
                if time.time() - ts < 18:
                    time.sleep(0.35)
                    continue
                if tries >= 3:
                    paused_fen = fen
                    print("[engine-loop] STOP: gestur %s gagal %d kali pada %s; "
                          "tahan loop, tunggu resync/intervensi"
                          % (bm, tries, fen), flush=True)
                    time.sleep(1)
                    continue
                now_st = get_state(base)
                if same_position(now_st.get("fen"), fen):
                    post_play(base, bm)
                    pending_play = (placement, bm, time.time(), tries + 1)
                    print("[engine-loop] ulang play %s (percobaan %d/3)"
                          % (bm, tries + 1), flush=True)
                time.sleep(0.35)
                continue

            try:
                cl = cdp()
                # Setup sisi sekali (atau saat sisi agen berubah).
                if side != configured_side:
                    cur0 = cmd_state(cl)
                    if cur0["playerSide"] == webview_side:
                        configured_side = side
                        print("[engine-loop] WebView sudah sesuai playerSide=%s (FEN %s)"
                              % (webview_side, cur0["fen"]), flush=True)
                    else:
                        before = cur0
                        res = json.loads(cmd_setup(cl, webview_side))
                        configured_side = side
                        last_opponent = None
                        print("[engine-loop] setup sisi agen=%s -> WebView playerSide=%s (%s)"
                              % (side, webview_side, res), flush=True)
                        # Bila agen jadi Putih, CPU WebView jalan lebih dulu → kirim pembuka.
                        deadline = time.time() + 12
                        while time.time() < deadline:
                            cur = cmd_state(cl)
                            if (cur["lastRecordedMover"] == cur["cpuSide"]
                                    and cur["lastRecordedUci"]
                                    and cur["moveCount"] > before.get("moveCount", 0)):
                                post_play(base, cur["lastRecordedUci"])
                                print("[engine-loop] pembuka CPU -> play %s"
                                      % cur["lastRecordedUci"], flush=True)
                                break
                            time.sleep(0.25)
                        continue

                # Orientasi papan mengikuti iQOO (viewSide = warna di baris bawah).
                if view_side in ("w", "b"):
                    cmd_view_side(cl, view_side)

                # Otoritas tunggal = FEN iQOO (bridge). WebView WAJIB identik
                # sebelum Stockfish dijalankan; jangan pernah feed ke state WebView
                # yang basi/berisi bidak hantu. Verifikasi ulang setelah cmd_set_fen
                # (juga setelah jeda: menangkap penimpaan localStorage WebView lain).
                new_opp = bool(opp and opp != last_opponent and fen)
                cur = cmd_state(cl)
                if fen and (not same_position(cur["fen"], fen)
                            or activity_count(target, PKG) > 1):
                    synced = False
                    for attempt in range(3):
                        # WebView bisa saja sudah MENYELESAIKAN bestmove CPU
                        # (restoreLive/onAppResume yang menjadwalkan cpuMove).
                        # Jangan di-reset/diulang: terima bestmove itu langsung,
                        # kalau tidak Stockfish akan di-cancel terus-menerus.
                        auto_uci = cpu_reply_uci(fen, cur["fen"], side)
                        if auto_uci:
                            now_st = get_state(base)
                            if same_position(now_st.get("fen"), fen):
                                post_play(base, auto_uci)
                                pending_play = (placement, auto_uci, time.time(), 1)
                                print("[engine-loop] WebView sudah memainkan CPU %s "
                                      "sebelum sinkron -> play (FEN %s)"
                                      % (auto_uci, cur["fen"]), flush=True)
                            synced = True
                            break
                        if activity_count(target, PKG) > 1:
                            ensure_foreground(target, PKG, drop_cdp, direct)
                            time.sleep(0.3)
                            if c is None:
                                cl = cdp()
                            cur = cmd_state(cl)
                            if same_position(cur["fen"], fen):
                                synced = True
                                break
                        out = cmd_set_fen(cl, fen, webview_side,
                                          view_side or webview_side)
                        print("[engine-loop] sinkron FEN dari iQOO (percobaan %d): %s -> %s"
                              % (attempt + 1, cur["fen"], out["fen"]), flush=True)
                        time.sleep(0.35)  # pastikan tak ditimpa WebView/Stockfish lain
                        cur = cmd_state(cl)
                        if (same_position(cur["fen"], fen)
                                and activity_count(target, PKG) <= 1):
                            synced = True
                            break
                    if not synced and not same_position(cur["fen"], fen):
                        # Backoff terbatas: menghindari spin 3x/detik yang
                        # mengulang cmd_set_fen + sfCancel tanpa henti.
                        print("[engine-loop] GAGAL sinkron FEN WebView; "
                              "tahan bestmove, jeda 10 dtk", flush=True)
                        sync_pause_until = time.time() + 10
                        continue
                if new_opp:
                    last_opponent = opp

                if cur["turn"] == cur["cpuSide"]:
                    # Agen yang harus jalan: jalankan Stockfish SATU kali dari FEN
                    # terverifikasi, lalu teruskan bestmove ke iQOO.
                    # Jangan kembalikan fokus ke app lain: onPause() di com.fajar.catur
                    # mematikan Stockfish dan memicu delay/restart pencarian tiap ply.
                    ensure_foreground(target, PKG, drop_cdp, direct)
                    if c is None:
                        cl = cdp()
                    start = (search_for != placement)
                    search_for = placement
                    try:
                        out = cmd_cpu_move(cl, args.timeout, start=start,
                                           base_fen=fen)
                    except TimeoutError as e:
                        # Pencarian masih berjalan: JANGAN panggil cpuMove()
                        # lagi (ia memanggil sfCancel() → loop tak berujung).
                        print("[engine-loop] %s; lanjut tunggu tanpa restart"
                              % e, flush=True)
                        continue
                    bm = out.get("bestmove")
                    if bm:
                        # cmd_cpu_move sudah MEMAINKAN bm di WebView, jadi
                        # out["fen"] HARUS = FEN iQOO + bm (bukan FEN sebelum).
                        exp = chess.Board(fen)
                        try:
                            exp.push(chess.Move.from_uci(bm))
                        except ValueError:
                            print("[engine-loop] bestmove ilegal:", bm, flush=True)
                            time.sleep(1)
                            continue
                        now_st = get_state(base)
                        if (same_position(now_st.get("fen"), fen)
                                and same_position(out.get("fen"), exp.fen())):
                            post_play(base, bm)
                            pending_play = (placement, bm, time.time(), 1)
                            print("[engine-loop] CPU (giliran agen) -> play %s (FEN %s)"
                                  % (bm, out.get("fen")), flush=True)
                        else:
                            print("[engine-loop] bestmove %s tak sah: WebView %s, "
                                  "diharapkan %s, bridge %s"
                                  % (bm, out.get("fen"), exp.fen(),
                                     now_st.get("fen")), flush=True)
                    else:
                        print("[engine-loop] game over", flush=True)
                    continue
                time.sleep(0.35)
            except Exception as e:
                drop_cdp(e)
                # Backoff: jangan membanjiri ADB (dumpsys + su + forward) tiap 2 dtk
                # saat aplikasi Mi 17 sedang mati/background — itu memicu hang.
                time.sleep(8)
    except KeyboardInterrupt:
        pass
    finally:
        if c is not None:
            c.close()


if __name__ == "__main__":
    main()
