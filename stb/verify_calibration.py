#!/usr/bin/env python3
"""Audit deterministik jalur kalibrasi Java (quad otoritatif STB → agen iQOO).

Meniru persis AgentController.autoCalibrate + AgentSettings.logicalCorners +
BoardDetector.occupancy/frameSignature pada frame nyata last_frame.jpg,
baik ukuran preview 412x900 maupun frame penuh 1080x2358.

Lulus HANYA bila eksak 64/64 pada satu orientasi untuk kedua ukuran frame.
"""
import sys
import cv2
import numpy as np

import board_occ

GRID = 384
CELL = 48
QUAD_N = board_occ.QUAD_N


def scale_normalized_quad(nq, w, h):
    q = []
    for i in range(0, 8, 2):
        q += [nq[i] * w, nq[i + 1] * h]
    return np.float32(q).reshape(4, 2)


def logical_corners(q, white_bottom):
    if white_bottom:
        return q.copy()
    return np.float32([q[2], q[3], q[0], q[1]]).reshape(4, 2)


def occupancy_warped(warped):
    """Cermin persis BoardDetector.occFromGray (pita tepi 3 px dihitung sekali)."""
    g = cv2.cvtColor(warped, cv2.COLOR_BGR2GRAY).astype(np.float32)
    mask = np.ones((CELL, CELL), dtype=bool)
    mask[3:-3, 3:-3] = False
    out = ''
    for r in range(8):
        for c in range(8):
            s = g[r * CELL:(r + 1) * CELL, c * CELL:(c + 1) * CELL]
            bg = float(s[mask].mean())
            dark = int((s < bg - 38).sum())
            bright = int(((s >= bg - 38) & (s > bg + 38)).sum())
            out += 'B' if dark > (CELL * CELL) * 0.18 else (
                'W' if bright > (CELL * CELL) * 0.05 else '.')
    return out


def occupancy(img, logical):
    h = cv2.getPerspectiveTransform(logical,
                                    np.float32([[0, 0], [GRID, 0], [GRID, GRID], [0, GRID]]))
    assert np.all(np.isfinite(h)), "homografi tidak finite"
    w = cv2.warpPerspective(img, h, (GRID, GRID), flags=cv2.INTER_LINEAR)
    return occupancy_warped(w)


def frame_signature(img, logical):
    h = cv2.getPerspectiveTransform(logical,
                                    np.float32([[0, 0], [GRID, 0], [GRID, GRID], [0, GRID]]))
    warped = cv2.warpPerspective(img, h, (GRID, GRID), flags=cv2.INTER_LINEAR)
    small = cv2.resize(warped, (GRID, GRID), interpolation=cv2.INTER_AREA)
    small_gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    small_rgba = np.dstack([small[:, :, ::-1],
                            np.full(small.shape[:2] + (1,), 255, dtype=np.uint8)])
    small_f = small_rgba.astype(np.float32)  # Java CV_8UC4 → CV_32F
    cell_feats = []
    for r in range(8):
        for c in range(8):
            sub = small_gray[r * CELL:(r + 1) * CELL, c * CELL:(c + 1) * CELL]
            g8 = cv2.resize(sub, (8, 8), interpolation=cv2.INTER_AREA).astype(np.float32)
            mean = float(g8.mean())
            f = list(((g8 - mean) / 100.0).ravel())
            dr = dg = db = 0.0
            for y in range(4, CELL, 8):
                for x in range(4, CELL, 8):
                    base = ((r * CELL + y) * GRID + (c * CELL + x)) * 4
                    dr += small_f.ravel()[base]
                    dg += small_f.ravel()[base + 1]
                    db += small_f.ravel()[base + 2]
            f += [(dr - dg) / 36.0 / 255.0, (dg - db) / 36.0 / 255.0, mean / 255.0]
            cell_feats.append(f)
    return np.array(cell_feats, dtype=np.float32)


def verify(img, w, h, fen, label):
    q = scale_normalized_quad(QUAD_N, w, h)
    assert np.all(np.isfinite(q))
    assert np.all(q[:, 0] >= -1) and np.all(q[:, 0] <= w + 1)
    assert np.all(q[:, 1] >= -1) and np.all(q[:, 1] <= h + 1)
    exp = board_occ.expected(fen)
    scores = {}
    for wb in (True, False):
        occ = occupancy(img, logical_corners(q, wb))
        scores[wb] = sum(a == b for a, b in zip(occ, exp))
    white_bottom = scores[True] > scores[False]
    match = max(scores.values())
    sig = frame_signature(img, logical_corners(q, white_bottom))
    assert np.all(np.isfinite(sig)), "signature mengandung NaN/Inf"
    vs = board_occ.orientation_from_obs(occupancy(img, logical_corners(q, False)), fen)
    print(f"[{label}] {w}x{h} quad={np.round(q.ravel(),1).tolist()} "
          f"Putih bawah={scores[True]}/64 Hitam bawah={scores[False]}/64 "
          f"→ {'Putih' if white_bottom else 'Hitam'} bawah, "
          f"orientasi frame={vs}, signature={sig.shape} finite")
    assert match == 64, f"{label}: kalibrasi ditolak ({match}/64)"
    assert not white_bottom and vs == 'b', f"{label}: orientasi salah"


def main():
    import sys
    path = sys.argv[1] if len(sys.argv) > 1 else '/root/opencode/chess-agent/last_frame.jpg'
    img = cv2.imread(path)
    assert img is not None, "last_frame.jpg tidak ada"
    ph, pw = img.shape[:2]
    # FEN otoritatif DITURUNKAN dari frame nyata (bukan string basi yang di-hardcode)
    obs = board_occ.occupancy(img)
    fen = board_occ.reconstruct_fen(obs)
    assert fen, "FEN tak dapat dibuktikan unik dari frame nyata"
    assert board_occ.expected(fen) == obs
    print("[FEN otoritatif dari frame nyata]", fen)
    verify(img, pw, ph, fen, "preview")
    full = cv2.resize(img, (1080, 2358), interpolation=cv2.INTER_LINEAR)
    verify(full, 1080, 2358, fen, "frame penuh")
    # Konsistensi quad STB (preview) dengan QUAD_N
    q = scale_normalized_quad(QUAD_N, pw, ph)
    assert np.allclose(q, board_occ.QUAD, atol=0.2), "QUAD_N ≠ board_occ.QUAD"
    print("AUDIT LULUS: satu quad otoritatif, eksak 64/64 di kedua resolusi")


if __name__ == '__main__':
    main()
