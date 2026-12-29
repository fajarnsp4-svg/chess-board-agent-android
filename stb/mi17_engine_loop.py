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
import time
import urllib.request

import chess

from mi17_webview_bridge import (Cdp, cmd_cpu_move, cmd_feed,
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


def post_play_pending(base, uci, fen=None, tries=1):
    """Kirim play; bila bridge menahan (play lama belum 64/64), retry ~1 dtk.

    Jangan menghabiskan kuota 3 percobaan gestur untuk penahanan satu play
    in-flight: beda kasus dengan gestur yang gagal mengubah papan.
    """
    res = post_play(base, uci, fen)
    if isinstance(res, dict) and res.get("held"):
        return time.time() - 17, tries, True
    return time.time(), tries, False


def current_focus(direct):
    return ctl_fg(direct.split(":")[0])


def activity_count(direct, pkg):
    """Jumlah instance Activity unik lewat endpoint /__ctl/act_count di Mi 17."""
    return ctl_act_count(direct.split(":")[0])


def ensure_foreground(direct, pkg, reset_cdp=None):
    """Bawa com.fajar.catur ke foreground TANPA membuat Activity/WebView baru.

    Akar hang/desync 2026-12-28 16:30–16:37: `am start -n pkg/.MainActivity`
    (launchMode=standard) tiap kali app turun ke background → 17 Activity +
    17 WebView + 17 Stockfish WASM berbagi localStorage 'caturLive' yang sama;
    satu menimpa yang lain, CDP memilih page pertama (bisa zombie), sehingga
    papan Mi17 membeku sementara bestmove tetap keluar.

    `/__ctl/launch?act=N` memakai FLAG_ACTIVITY_REORDER_TO_FRONT (0x00020000)
    bila N==1 + `--windowingMode 1`, tanpa menginstansiasi ulang. Bila duplikat
    sudah terlanjur ada, force-stop sekali → tepat satu Activity/WebView, lalu
    reconnect CDP.
    """
    n = activity_count(direct, pkg)
    if n > 1:
        print("[engine-loop] Membersihkan %d instance %s → 1 instance"
              % (n, pkg), flush=True)
        ctl_launch(direct.split(":")[0], 0, force=True)
        time.sleep(1.5)
        if reset_cdp:
            reset_cdp("instance duplikat dibersihkan")
        return current_focus(direct)
    if current_focus(direct) == pkg:
        return None
    try:
        # /__ctl/launch?act=N: --windowingMode 1 mengeluarkan task dari
        # freeform/floating (mCurrentFocus bisa di app lain walau Activity
        # terlihat → onPause() mematikan Stockfish).
        ctl_launch(direct.split(":")[0], n)
        time.sleep(0.7)
    except Exception as e:
        print("[engine-loop] gagal bawa", pkg, "ke foreground:", e, flush=True)
    after = activity_count(direct, pkg)
    if after > 1:
        print("[engine-loop] PERINGATAN: %d Activity %s (harusnya 1)"
              % (after, pkg), flush=True)
    return current_focus(direct)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--direct", default="auto",
                    help="host[:port] modul cdp_direct di Mi 17; 'auto' = cari otomatis")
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
    if not direct:
        raise SystemExit("[engine-loop] modul mi17_cdp_direct tak ditemukan di Mi 17; "
                         "start lewat WebUI KernelSU / action.sh")

    c = None
    last_opponent = None
    configured_side = None
    print("[engine-loop] mode=direct WS %s; siap; menunggu opponent_move dari %s"
          % (direct, base), flush=True)

    def cdp():
        nonlocal c, direct
        if c is None:
            if not direct:
                direct = discover_direct_host()
            c = Cdp(direct, True)
        return c

    def drop_cdp(e="reset", quiet=False):
        nonlocal c, configured_side, direct
        if not quiet:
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
    proven_wait_logged = False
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

            # Engine loop hanya menyentuh CDP Mi 17 saat agen iQOO benar-
            # benar terhubung (tombol Start). Saat agen mati, loop tidur agar
            # tidak menarik com.fajar.catur ke foreground / mengganggu Mi 17.
            if not st.get("agent"):
                if active_logged:
                    print("[engine-loop] agen iQOO putus; loop tidur (Mi 17 tak diganggu)",
                          flush=True)
                    active_logged = False
                drop_cdp(quiet=True)
                configured_side = None
                last_opponent = None
                pending_play = None
                paused_fen = None
                search_for = None
                time.sleep(0.5)
                continue
            if not active_logged:
                print("[engine-loop] agen iQOO terhubung; engine loop aktif", flush=True)
                active_logged = True

            # HOLD dari bridge: okupansi fisik menetap tak terbukti 64/64
            # (mis. ratu putih lenyap dari g3 saat drag Qxg6 terputus, 63/64
            # g3:./W) atau DESYNC berulang pada gestur yang sama. Jangan
            # mengirim ulang play apalagi menyentuh CDP Mi 17; tunggu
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

            # FEN bridge harus dibuktikan 64/64 oleh frame fisik iQOO sebelum
            # setup/sinkron WebView atau retry play (kasus 09:16: state disk
            # basi 2r4r/... → cmd_setup + cmd_set_fen → h8g8 ilegal → STOP).
            if not st.get("fen_proven"):
                if not proven_wait_logged:
                    print("[engine-loop] FEN bridge belum terbukti 64/64 oleh frame "
                          "fisik; tahan setup/sinkron Mi 17", flush=True)
                    proven_wait_logged = True
                time.sleep(0.5)
                continue
            proven_wait_logged = False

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
                    ts, nt, held = post_play_pending(base, bm, tries=tries + 1)
                    pending_play = (placement, bm, ts, nt)
                    if not held:
                        print("[engine-loop] ulang play %s (percobaan %d/3)"
                              % (bm, nt), flush=True)
                time.sleep(0.35)
                continue

            try:
                cl = cdp()
                # Setup sisi sekali (atau saat sisi agen berubah).
                if side != configured_side:
                    cur0 = cmd_state(cl)
                    # Jangan hanya percaya playerSide: WebView bisa masih
                    # menyimpan partai lama dengan sisi yang sama → bestmove
                    # usang ikut ter-post ke partai baru. Setup ulang bila FEN
                    # bukan otoritas bridge DAN bukan tepat 1 langkah CPU di
                    # depan (bestmove yang belum sempat dilaporkan ke bridge).
                    already_ok = (cur0["playerSide"] == webview_side and bool(fen) and
                                  (same_position(cur0["fen"], fen) or
                                   bool(cpu_reply_uci(fen, cur0["fen"], webview_side))))
                    if already_ok:
                        configured_side = side
                        print("[engine-loop] WebView sudah sesuai playerSide=%s (FEN %s)"
                              % (webview_side, cur0["fen"]), flush=True)
                    elif cur0["playerSide"] == webview_side:
                        # Sisi sudah tepat: JANGAN resetGame(). Reset menghapus
                        # riwayat/partai WebView dan memicu bestmove usang dari
                        # pencarian lama (kasus 01:47:50 d8d5 hantu). Cukup
                        # sinkronkan FEN otoritatif pada blok di bawah.
                        configured_side = side
                        last_opponent = None
                        pending_play = None
                        paused_fen = None
                        search_for = None
                        print("[engine-loop] sisi WebView sudah %s; lewati resetGame, "
                              "sinkron FEN saja (WebView %s, bridge %s)"
                              % (webview_side, cur0["fen"], fen), flush=True)
                    else:
                        res = json.loads(cmd_setup(cl, webview_side,
                                                   view_side or side))
                        configured_side = side
                        last_opponent = None
                        pending_play = None
                        paused_fen = None
                        search_for = None
                        print("[engine-loop] setup sisi agen=%s -> WebView playerSide=%s (%s)"
                              % (side, webview_side, res), flush=True)
                        # Bila agen jadi Putih (CPU WebView = Hitam, cpuSide=w),
                        # CPU jalan lebih dulu → tunggu pembuka saat setup. Bila
                        # agen Hitam tidak ada pembuka CPU: jangan menunggu sia-sia.
                        # Deteksi pembuka dari FEN WebView = tepat 1 langkah CPU
                        # legal dari FEN bridge (bukan moveCount di caturGames,
                        # yang masih menyimpan jumlah langkah partai lama →
                        # dulu selalu menunggu penuh 12 dtk).
                        if webview_side == "b":
                            deadline = time.time() + 12
                            while time.time() < deadline:
                                # Sisi/FEN/agent bisa berubah saat iQOO pindah
                                # partai (mis. Putih→Hitam 1 dtk setelah setup).
                                # Jangan menunggu 12 dtk penuh dengan snapshot
                                # lama: keluar lebih awal agar loop utama segera
                                # setup ulang sesuai state terbaru.
                                now_st = get_state(base)
                                if (now_st.get("side") != side
                                        or not now_st.get("agent")
                                        or now_st.get("hold")
                                        or not same_position(now_st.get("fen"), fen)):
                                    break
                                cur = cmd_state(cl)
                                # Sisi CPU di WebView = `side` (si agen),
                                # BUKAN `webview_side` (= playerSide / lawan).
                                auto_uci = cpu_reply_uci(fen, cur["fen"], side)
                                if (auto_uci
                                        and cur.get("lastRecordedMover") == cur.get("cpuSide")
                                        and cur.get("lastRecordedUci") == auto_uci):
                                    ts, nt, held = post_play_pending(
                                        base, auto_uci, tries=1)
                                    pending_play = (placement, auto_uci, ts, nt)
                                    if not held:
                                        print("[engine-loop] pembuka CPU -> play %s"
                                              % auto_uci, flush=True)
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
                            or activity_count(direct, PKG) > 1):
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
                                ts, nt, held = post_play_pending(
                                    base, auto_uci, tries=1)
                                pending_play = (placement, auto_uci, ts, nt)
                                if not held:
                                    print("[engine-loop] WebView sudah memainkan CPU %s "
                                          "sebelum sinkron -> play (FEN %s)"
                                          % (auto_uci, cur["fen"]), flush=True)
                            synced = True
                            break
                        if activity_count(direct, PKG) > 1:
                            ensure_foreground(direct, PKG, drop_cdp)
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
                                and activity_count(direct, PKG) <= 1):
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
                    ensure_foreground(direct, PKG, drop_cdp)
                    if c is None:
                        cl = cdp()
                    # Gerbang terakhir sebelum Stockfish: FEN bridge & WebView
                    # wajib masih sama. Bila berubah saat reconnect/resync,
                    # jangan jalankan pencarian dari FEN basi (bestmove hantu).
                    now_pre = get_state(base)
                    cur_pre = cmd_state(cl)
                    if (not same_position(now_pre.get("fen"), fen)
                            or not same_position(cur_pre.get("fen"), fen)
                            or activity_count(direct, PKG) > 1):
                        print("[engine-loop] FEN berubah sebelum Stockfish; "
                              "batalkan (bridge %s, WebView %s)"
                              % (now_pre.get("fen"), cur_pre.get("fen")),
                              flush=True)
                        continue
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
                            ts, nt, held = post_play_pending(base, bm, tries=1)
                            pending_play = (placement, bm, ts, nt)
                            if not held:
                                print("[engine-loop] CPU (giliran agen) -> play %s (FEN %s)"
                                      % (bm, out.get("fen")), flush=True)
                        else:
                            print("[engine-loop] bestmove %s tak sah: WebView %s, "
                                  "diharapkan %s, bridge %s"
                                  % (bm, out.get("fen"), exp.fen(),
                                     now_st.get("fen")), flush=True)
                            # Bestmove sudah terlanjur dimainkan di WebView dari
                            # FEN basi → kembalikan WebView ke FEN bridge agar
                            # tak ada bidak hantu (kasus 01:47:50 d8d5/3q4).
                            live_fen = now_st.get("fen")
                            if live_fen:
                                cmd_set_fen(cl, live_fen, webview_side,
                                            view_side or webview_side)
                    else:
                        print("[engine-loop] game over", flush=True)
                    continue
                time.sleep(0.35)
            except Exception as e:
                drop_cdp(e)
                # Backoff: jangan membanjiri endpoint kontrol/devtools tiap 2 dtk
                # saat aplikasi Mi 17 sedang mati/background — itu memicu hang.
                time.sleep(8)
    except KeyboardInterrupt:
        pass
    finally:
        if c is not None:
            c.close()


if __name__ == "__main__":
    main()
