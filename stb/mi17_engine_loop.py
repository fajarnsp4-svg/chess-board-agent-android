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
import re
import time
import urllib.request

import chess

from mi17_webview_bridge import (Cdp, adb, cmd_cpu_move, cmd_feed, cmd_set_fen,
                                 cmd_setup, cmd_state, cmd_view_side)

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


def get_state(base):
    with urllib.request.urlopen(base + "/state", timeout=5) as r:
        return json.loads(r.read().decode())


def post_play(base, uci, fen=None):
    body = json.dumps({"uci": uci, "fen": fen}).encode()
    req = urllib.request.Request(base + "/play", data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.loads(r.read().decode())


def current_focus(target):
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


def ensure_foreground(target, pkg):
    if current_focus(target) == pkg:
        return None
    try:
        adb(target, "shell", "am start -n " + pkg + "/.MainActivity")
        time.sleep(0.7)
    except Exception as e:
        print("[engine-loop] gagal bawa", pkg, "ke foreground:", e, flush=True)
    return current_focus(target)


def restore_foreground(target, prev):
    if not prev or prev == PKG or current_focus(target) == prev:
        return
    act = resolve_activity(target, prev)
    if act:
        try:
            adb(target, "shell", "am start -n " + act)
        except Exception:
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default="192.168.50.218:46397")
    ap.add_argument("--cdp-port", type=int, default=9233)
    ap.add_argument("--bridge", default="http://127.0.0.1:8765")
    ap.add_argument("--launch", action="store_true")
    ap.add_argument("--timeout", type=int, default=25)
    args = ap.parse_args()
    base = args.bridge.rstrip("/")
    target = args.adb

    c = None
    last_opponent = None
    configured_side = None
    print("[engine-loop] siap; menunggu opponent_move dari", base, flush=True)

    def cdp():
        nonlocal c
        if c is None:
            c = Cdp(target, args.cdp_port, args.launch)
        return c

    def drop_cdp(e):
        nonlocal c, configured_side
        print("[engine-loop] CDP error, sambung ulang:", e, flush=True)
        if c is not None:
            try:
                c.close()
            except Exception:
                pass
            c = None
        configured_side = None

    try:
        while True:
            try:
                st = get_state(base)
            except Exception as e:
                print("[engine-loop] bridge belum siap:", e, flush=True)
                time.sleep(1)
                continue

            side = st.get("side")
            view_side = st.get("viewSide")
            fen = st.get("fen")
            opp = st.get("last_opponent")
            if side not in ("w", "b"):
                time.sleep(0.35)
                continue
            webview_side = "b" if side == "w" else "w"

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
                                post_play(base, cur["lastRecordedUci"], cur["fen"])
                                print("[engine-loop] pembuka CPU -> play %s"
                                      % cur["lastRecordedUci"], flush=True)
                                break
                            time.sleep(0.25)
                        continue

                # Orientasi papan mengikuti iQOO (viewSide = warna di baris bawah).
                if view_side in ("w", "b"):
                    cmd_view_side(cl, view_side)

                # FEN WebView mengikuti iQOO. Bila ada balasan lawan yang belum
                # diproses, WebView harus berada di posisi SEBELUM langkah lawan
                # agar doPlayerMove(uci) legal. chess.Board(fen) tak punya
                # move_stack, jadi posisi sebelumnya tak bisa dihitung dengan
                # b.pop(); cukup cek apakah WebView sudah precon / sudah pasca.
                new_opp = bool(opp and opp != last_opponent and fen)
                cur = cmd_state(cl)
                feed_needed = False
                if new_opp:
                    if same_position(cur["fen"], fen):
                        # WebView sudah memuat posisi setelah langkah lawan
                        # (mis. karena resync/start ulang): jangan feed ulang.
                        last_opponent = opp
                    elif leads_to(cur["fen"], opp, fen):
                        feed_needed = True
                    else:
                        # Posisi lokal tak relevan; kunci ke FEN iQOO & langsung
                        # minta Stockfish berjalan dari posisi tersebut.
                        out = cmd_set_fen(cl, fen, webview_side,
                                          view_side or webview_side)
                        print("[engine-loop] sinkron FEN dari iQOO: %s -> %s"
                              % (cur["fen"], out["fen"]), flush=True)
                        cur = out
                        last_opponent = opp
                elif fen and not same_position(cur["fen"], fen):
                    out = cmd_set_fen(cl, fen, webview_side,
                                      view_side or webview_side)
                    print("[engine-loop] sinkron FEN dari iQOO: %s -> %s"
                          % (cur["fen"], out["fen"]), flush=True)
                    cur = out

                if not feed_needed and cur["turn"] == cur["cpuSide"]:
                    # Agen yang harus jalan (belum ada opponent_move baru, mis.
                    # loop dimulai ulang / WebView sudah di posisi pasca-lawan):
                    # jalankan Stockfish lalu teruskan bestmove ke iQOO.
                    prev_fg = ensure_foreground(target, PKG)
                    try:
                        out = cmd_cpu_move(cl, args.timeout)
                        bm = out.get("bestmove")
                        if bm:
                            post_play(base, bm, out.get("fen"))
                            print("[engine-loop] CPU (giliran agen) -> play %s"
                                  % bm, flush=True)
                        else:
                            print("[engine-loop] game over", flush=True)
                    finally:
                        restore_foreground(target, prev_fg)
                    continue

                if feed_needed:
                    last_opponent = opp
                    # Stockfish butuh app foreground saat menunggu bestmove;
                    # kembalikan fokus ke app sebelumnya setelah selesai.
                    prev_fg = ensure_foreground(target, PKG)
                    try:
                        out = cmd_feed(cl, opp, args.timeout)
                        bm = out.get("bestmove")
                        if bm:
                            post_play(base, bm, out.get("fen"))
                            print("[engine-loop] %s -> bestmove %s" % (opp, bm), flush=True)
                        else:
                            print("[engine-loop] %s -> game over" % opp, flush=True)
                    finally:
                        restore_foreground(target, prev_fg)
                time.sleep(0.35)
            except Exception as e:
                drop_cdp(e)
                time.sleep(2)
    except KeyboardInterrupt:
        pass
    finally:
        if c is not None:
            c.close()


if __name__ == "__main__":
    main()
