#!/usr/bin/env python3
"""Jembatan otomatis: STB bridge <-> Mi 17 com.fajar.catur (CDP WebView + Stockfish 19 Full).

Alur:
  iQOO --opponent_move--> bridge.py (/state) --> script ini --> CDP doPlayerMove
      --> tunggu Stockfish balas --> POST /play {uci} --> bridge.py --play--> iQOO

Tidak perlu rebuild APK: memakai hook JS yang sudah ada di index.html.
"""

import argparse
import json
import sys
import time
import urllib.request

from mi17_webview_bridge import Cdp, cmd_feed, cmd_setup, cmd_state


def get_state(base):
    with urllib.request.urlopen(base + "/state", timeout=5) as r:
        return json.loads(r.read().decode())


def post_play(base, uci, fen=None):
    body = json.dumps({"uci": uci, "fen": fen}).encode()
    req = urllib.request.Request(base + "/play", data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.loads(r.read().decode())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default="192.168.50.218:33847")
    ap.add_argument("--cdp-port", type=int, default=9233)
    ap.add_argument("--bridge", default="http://127.0.0.1:8765")
    ap.add_argument("--launch", action="store_true")
    ap.add_argument("--timeout", type=int, default=25)
    args = ap.parse_args()
    base = args.bridge.rstrip("/")

    c = None
    last_opponent = None
    configured_side = None
    print("[engine-loop] siap; menunggu opponent_move dari", base, flush=True)

    def cdp():
        nonlocal c
        if c is None:
            c = Cdp(args.adb, args.cdp_port, args.launch)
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

            # Setup sisi sekali setelah agen hello (side = warna agen di iQOO).
            side = st.get("side")
            if side in ("w", "b") and side != configured_side:
                webview_side = "b" if side == "w" else "w"  # lawan yang di-feed = sisi berlawanan
                try:
                    # Jangan reset papan bila WebView sudah disetel ke sisi yang tepat
                    # (mis. saat script loop di-restart di tengah game).
                    cur0 = cmd_state(cdp())
                    if cur0["playerSide"] == webview_side:
                        configured_side = side
                        print("[engine-loop] WebView sudah sesuai playerSide=%s (FEN %s)"
                              % (webview_side, cur0["fen"]), flush=True)
                        if cur0["lastRecordedMover"] == cur0["cpuSide"] and not st.get("last_play"):
                            post_play(base, cur0["lastRecordedUci"], cur0["fen"])
                            print("[engine-loop] kirim ulang langkah CPU terakhir: %s"
                                  % cur0["lastRecordedUci"], flush=True)
                        continue
                    before = cur0
                    res = json.loads(cmd_setup(cdp(), webview_side))
                    configured_side = side
                    last_opponent = None  # reset agar langkah lama tidak diproses
                    print("[engine-loop] setup sisi agen=%s -> WebView playerSide=%s (%s)"
                          % (side, webview_side, res), flush=True)
                    # Jika CPU WebView jalan lebih dulu (aging sebagai Putih),
                    # kirim langkah pembuka itu ke agen iQOO.
                    deadline = time.time() + 12
                    while time.time() < deadline:
                        cur = cmd_state(cdp())
                        if (cur["lastRecordedMover"] == cur["cpuSide"]
                                and cur["lastRecordedUci"]
                                and cur["moveCount"] > before.get("moveCount", 0)):
                            post_play(base, cur["lastRecordedUci"], cur["fen"])
                            print("[engine-loop] pembuka CPU -> play %s" % cur["lastRecordedUci"], flush=True)
                            break
                        time.sleep(0.25)
                except Exception as e:
                    drop_cdp(e)
                    time.sleep(2)
                    continue

            uci = st.get("last_opponent")
            if uci and uci != last_opponent and configured_side:
                last_opponent = uci
                try:
                    out = cmd_feed(cdp(), uci, args.timeout)
                    bm = out.get("bestmove")
                    if bm:
                        post_play(base, bm, out.get("fen"))
                        print("[engine-loop] %s -> bestmove %s" % (uci, bm), flush=True)
                    else:
                        print("[engine-loop] %s -> game over" % uci, flush=True)
                except Exception as e:
                    print("[engine-loop] feed gagal (%s): %s" % (uci, e), flush=True)
                    drop_cdp(e)
                    # Jangan ulang langkah yang sama terus-menerus; tunggu state berubah
                    try:
                        print("[engine-loop] state WebView:", cmd_state(cdp()), flush=True)
                    except Exception:
                        pass
            time.sleep(0.35)
    except KeyboardInterrupt:
        pass
    finally:
        if c is not None:
            c.close()


if __name__ == "__main__":
    main()
