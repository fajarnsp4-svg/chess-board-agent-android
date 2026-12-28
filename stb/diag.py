#!/usr/bin/env python3
"""Diagnostik satu perintah tanpa install ulang APK.

Minta laporan [DIAG] dari agen iQOO lewat STB bridge (POST /diag), lalu
membandingkannya dengan analisis deterministik frame fisik last_frame.jpg
di sisi STB. Semua angka berasal dari classifier yang sama (64 petak).
"""
import json
import os
import shutil
import sys
import time
import urllib.request

import cv2

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import board_occ
import board_geom
import bridge

BRIDGE = "http://127.0.0.1:8765"
LOG = "/root/opencode/chess-agent/bridge.log"
FRAME = "/root/opencode/chess-agent/last_frame.jpg"
TMP = "/tmp/opencode/diag_frame.jpg"


def post(path):
    try:
        req = urllib.request.Request(BRIDGE + path, data=b"{}",
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=3) as r:
            return json.loads(r.read().decode())
    except Exception as e:
        return {"ok": False, "error": str(e)}


def frame_report():
    for _ in range(8):
        shutil.copyfile(FRAME, TMP)
        img = cv2.imread(TMP)
        if img is not None:
            break
        time.sleep(0.15)
    else:
        return "frame iQOO belum bisa dibaca (tulisan bersamaan / belum ada snapshot)"
    obs = board_occ.occupancy(img)
    lines = ["[STB] frame %dx%d, okupansi=%s" % (img.shape[1], img.shape[0], obs)]
    # Frame agen mengikuti orientasi iQOO: obs langsung (Hitam bawah) atau
    # diputar 180° (Putih bawah). Uji keduanya, terima bukti unik saja.
    found = []
    start_exp = board_occ.expected(board_occ.START_FEN)
    for vs, o in (("b", obs), ("w", obs[::-1])):
        if o == start_exp:
            found.append((vs, o, board_occ.START_FEN))
            continue
        f = board_occ.reconstruct_fen(o)
        if f:
            found.append((vs, o, f))
    if len(found) == 1:
        vs, obs, fen = found[0]
        lines.append("[STB] FEN otoritatif (bukti unik): %s" % fen)
        lines.append("[STB] orientasi fisik: %s bawah" % ("Putih" if vs == "w" else "Hitam"))
    else:
        lines.append("[STB] FEN ambigu / tak ada bukti unik (minta FEN otoritatif)")
    state_fen = json.loads(
        urllib.request.urlopen(BRIDGE + "/state", timeout=3).read().decode()).get("fen") or ""
    if state_fen:
        bad = board_occ.diff(state_fen, obs)
        lines.append("[STB] state bridge vs frame: %d/64%s" % (64 - len(bad),
                     (" beda: " + ", ".join(bad[:8])) if bad else ""))
    else:
        lines.append("[STB] state bridge: fen=null (belum ada bukti fisik)")
    lines.append("[STB] quad otoritatif: %s" % bridge.QUAD_N_STR)
    return "\n".join(lines)


def main():
    start = time.time()
    print("[state]", urllib.request.urlopen(BRIDGE + "/state", timeout=3).read().decode())
    print(frame_report())
    print("[bridge POST /diag]", post("/diag"))
    # Tunggu [DIAG] masuk ke bridge.log dari agen (WS).
    seen = []
    while time.time() - start < 4.0:
        time.sleep(0.3)
        try:
            with open(LOG, "r", errors="replace") as f:
                lines = [l.rstrip() for l in f if "[DIAG]" in l]
            new = [l for l in lines if not seen or l != seen[-1]]
            if len(new) > len(seen):
                seen = new[-12:]
        except OSError:
            pass
        if seen and ("permintaan-STB" in seen[-1] or len(seen) >= 4):
            break
    if seen:
        print("[agen DIAG]")
        for l in seen:
            print(" ", l)
    else:
        print("[agen DIAG] tidak ada balasan — agen belum terhubung atau versi < 1.0.41")


if __name__ == "__main__":
    main()
