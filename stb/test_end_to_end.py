#!/usr/bin/env python3
"""Uji deterministik end-to-end jalur STB bridge ↔ agen iQOO pada frame nyata.

Menjalankan KODE PRODUKSI bridge.py (bukan salinan) dengan soket agen tiruan
dan snapshot frame fisik last_frame.jpg. Menguji:
  1. hello agen belum terkalibrasi + quad/FEN/viewSide basi → self-heal otoritatif
  2. auto-kalibrasi Java-equivalen (quad STB → 64/64, orientasi Hitam bawah)
  3. hello agen sudah terkalibrasi → bridge berhenti mengirim calibrate
  4. status 'FEN tidak cocok' → bridge memulihkan FEN dari bukti fisik 64/64
  5. ambigu/frame tak mungkin → ditolak, state FEN tidak berubah
  6. transisi langkah legal (1 ply) → FEN turunan unik
"""
import argparse
import json
import os
import shutil
import sys
import time

import chess

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import board_geom
import board_occ
import bridge as bridge_mod
import verify_calibration as vc

REAL_FRAME = os.environ.get("CHESS_TEST_FRAME", "/root/opencode/chess-agent/last_frame.jpg")
TEST_FRAME = "/tmp/opencode/chess-agent-test-frame.jpg"
STALE_FEN = "rnbqkbnr/pppppppp/8/8/8/6P1/PPPPPP1P/RNBQKBNR b KQkq - 0 1"
STALE_QUAD = "0,843,1090,843,1090,1934,0,1934"


class FakeArena:
    """Soket tiruan: mencatat pesan STB → agen, dan 'upload' frame saat snapshot."""
    def __init__(self, frame_path):
        self.frame_path = frame_path
        self.sent = []

    def getpeername(self):
        return ("192.168.50.84", 44904)


def java_equiv_autocalibrate(img, quad_norm_str, fen):
    """Cermin AgentSettings.scaleNormalizedQuad + AgentController.autoCalibrate."""
    nq = [float(v) for v in quad_norm_str.split(",")]
    q = vc.scale_normalized_quad(nq, img.shape[1], img.shape[0])
    exp = board_occ.expected(fen)
    scores = {}
    for white_bottom in (True, False):
        occ = vc.occupancy(img, vc.logical_corners(q, white_bottom))
        scores[white_bottom] = sum(a == b for a, b in zip(occ, exp))
    white_bottom = scores[True] > scores[False]
    return max(scores.values()), white_bottom, scores


def main():
    shutil.copyfile(REAL_FRAME, TEST_FRAME)
    bridge_mod.FRAME_PATH = TEST_FRAME

    arena = FakeArena(TEST_FRAME)
    original_send_text = bridge_mod.send_text

    def intercepted_send_text(sock, obj):
        assert sock is arena, "pesan ke soket tak dikenal"
        data = obj if isinstance(obj, dict) else json.loads(obj)
        arena.sent.append(data)
        if data.get("type") == "snapshot":
            # Simulasi uploadDebugFrame: tulis ulang frame sehingga mtime naik
            shutil.copyfile(REAL_FRAME, TEST_FRAME)
            os.utime(TEST_FRAME, None)
            time.sleep(0.02)

    bridge_mod.send_text = intercepted_send_text
    try:
        args = argparse.Namespace(sf=None, adb=None, sf_remote=None,
                                  threads=1, hash=32, movetime=2000, external=True)
        b = bridge_mod.Bridge(args)
        b.arena = arena
        b.state["fen"] = STALE_FEN
        b.state["side"] = "b"
        b.state["viewSide"] = "w"  # preferensi basi dari APK lama

        img = board_occ.cv2.imread(REAL_FRAME)
        obs = board_occ.occupancy(img)
        authoritative = board_occ.reconstruct_fen(obs)
        assert authoritative, "FEN tak dapat dibuktikan unik dari frame nyata"
        assert board_occ.expected(authoritative) == obs
        assert board_occ.orientation_from_obs(obs, authoritative) == "b"

        # --- 1) hello agen belum kalibrasi, quad & FEN & viewSide basi ---
        arena.sent.clear()
        b.handle_json(arena, "arena", {
            "type": "hello", "fen": STALE_FEN, "side": "b", "viewSide": "w",
            "calibrated": "false", "quad": STALE_QUAD
        })
        assert b.state["fen"] == authoritative, ("FEN otoritatif tak diadopsi", b.state["fen"])
        assert b.state["viewSide"] == "b", ("orientasi basi tak diperbaiki", b.state["viewSide"])
        resyncs = [m for m in arena.sent if m.get("type") == "resync"]
        cals = [m for m in arena.sent if m.get("type") == "calibrate"]
        assert resyncs and resyncs[-1]["fen"] == authoritative
        assert cals and cals[-1]["fen"] == authoritative
        assert cals[-1]["quad"] == bridge_mod.QUAD_N_STR
        assert cals[-1]["side"] == "b"
        print("[1] hello basi -> FEN + quad + orientasi otoritatif OK")

        # --- 2) auto-kalibrasi sisi APK (Java-equivalen) pada quad & FEN dari STB ---
        match, white_bottom, scores = java_equiv_autocalibrate(
            img, cals[-1]["quad"], cals[-1]["fen"])
        assert match == 64 and not white_bottom, (match, white_bottom, scores)
        print("[2] auto-kalibrasi Java-equivalen: 64/64, Hitam bawah "
              "(Putih bawah=%d/64, Hitam bawah=%d/64)" % (scores[True], scores[False]))

        # --- 3) hello agen sudah terkalibrasi dengan quad otoritatif ---
        arena.sent.clear()
        norm = vc.scale_normalized_quad(
            [float(v) for v in bridge_mod.QUAD_N_STR.split(",")], 412, 900)
        stored_quad_px = norm.ravel().tolist()
        reported = bridge_mod.quad_is_authoritative(
            ",".join("%.6f" % (v / (412 if i % 2 == 0 else 900))
                     for i, v in enumerate(stored_quad_px)))
        assert reported
        b.handle_json(arena, "arena", {
            "type": "hello", "fen": authoritative, "side": "b", "viewSide": "b",
            "calibrated": "true", "quad": bridge_mod.QUAD_N_STR
        })
        assert not [m for m in arena.sent if m.get("type") == "calibrate"]
        assert b.state["fen"] == authoritative and b.state["viewSide"] == "b"
        print("[3] hello terkalibrasi: tidak ada calibrate ulang (konvergen)")

        # --- 4) self-heal saat APK lapor 'FEN tidak cocok' & state basi ---
        b.state["fen"] = STALE_FEN
        arena.sent.clear()
        b.handle_json(arena, "arena", {
            "type": "status",
            "message": "Auto-kalibrasi: FEN tidak cocok dengan quad otoritatif (okupansi 60/64); minta FEN otoritatif"
        })
        assert b.state["fen"] == authoritative
        assert [m for m in arena.sent if m.get("type") == "calibrate"][-1]["fen"] == authoritative
        assert [m for m in arena.sent if m.get("type") == "resync"][-1]["fen"] == authoritative
        print("[4] status FEN tidak cocok -> self-heal 64/64 + resync + calibrate")

        # --- 5) okupansi mustahil (bidak hantu) ditolak, state tidak berubah ---
        bad_obs = list(obs)
        bad_obs[28] = 'W'
        bad_obs = ''.join(bad_obs)
        original_occ = board_occ.occupancy
        board_occ.occupancy = lambda _img: bad_obs
        try:
            arena.sent.clear()
            got = b.authoritative_fen(authoritative, "uji-ambigu")
            assert got is None, ("bidak hantu diterima:", got)
            assert b.state["fen"] == authoritative
        finally:
            board_occ.occupancy = original_occ
        print("[5] okupansi mustahil ditolak (tanpa menebak)")

        # --- 6) transisi 1 ply unik & penolakan ambigu ---
        start_fen = board_occ.START_FEN
        tr = board_occ.unique_transition(start_fen, obs, max_ply=2)
        assert tr and tr[1] == authoritative, tr
        legal = [m.uci() for m in chess.Board(start_fen).legal_moves
                 if board_occ.occupancy_str(
                     (lambda bb: (bb.push(m) or bb))(chess.Board(start_fen))) == obs]
        assert legal == tr[0] and len(legal) == 1, legal
        print("[6] satu-satunya langkah legal ke frame fisik: %s (terbukti unik)" % legal[0])

        # --- 7) hello dengan viewSide basi TIDAK boleh menimpa orientasi fisik ---
        b.state["fen"] = authoritative
        b.state["viewSide"] = "b"
        orig_timeout = bridge_mod.fresh_occupancy
        bridge_mod.fresh_occupancy = lambda _b, timeout=3.0: None
        try:
            arena.sent.clear()
            b.handle_json(arena, "arena", {
                "type": "hello", "fen": authoritative, "side": "b",
                "viewSide": "w", "calibrated": "true",
                "quad": bridge_mod.QUAD_N_STR
            })
            assert b.state["viewSide"] == "b", ("viewSide basi diadopsi:", b.state["viewSide"])
            assert not [m for m in arena.sent if m.get("type") in ("calibrate", "resync")]
        finally:
            bridge_mod.fresh_occupancy = orig_timeout
        print("[7] viewSide dari hello diabaikan: orientasi hanya dari bukti fisik")

        print("END-TO-END LULUS: seluruh jalur deterministik, 64/64, tanpa tebakan")
    finally:
        bridge_mod.send_text = original_send_text
        if os.path.exists(TEST_FRAME):
            os.remove(TEST_FRAME)


if __name__ == "__main__":
    main()
