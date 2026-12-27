#!/usr/bin/env python3
"""Deterministik okupansi 64 petak ('.'/'W'/'B') dari snapshot iQOO 412x900.

Dipakai STB sebagai gerbang otoritas FEN: menolak FEN yang kontradiktif dengan
papan fisik (mis. bidak putih hantu di e2), tanpa OCR/ML/readimg.
"""

import chess
import cv2
import numpy as np

import board_geom
from board_geom import CAP_W, CAP_H, QUAD_N, WHITE_BOTTOM, GRID, CELL

QUAD = np.float32(board_geom.QUAD).reshape(4, 2)
LOGICAL = np.float32([QUAD[2], QUAD[3], QUAD[0], QUAD[1]]).reshape(4, 2)
M = cv2.getPerspectiveTransform(LOGICAL,
                                np.float32([[0, 0], [GRID, 0], [GRID, GRID], [0, GRID]]))
SQUARES = ["%s%d" % ("abcdefgh"[i % 8], 8 - i // 8) for i in range(64)]
_BORDER = np.ones((CELL, CELL), dtype=bool)
_BORDER[3:-3, 3:-3] = False


def occupancy(img):
    """Baca keberadaan + warna bidak per petak; indeks 0 = a8, 63 = h1.

    Identik dengan BoardDetector.occFromGray di APK agen: pita tepi 3 px
    dihitung sekali, dark<bg-38 → 'B', bright>bg+38 → 'W'.
    """
    w = cv2.warpPerspective(img, M, (GRID, GRID), flags=cv2.INTER_LINEAR)
    g = cv2.cvtColor(w, cv2.COLOR_BGR2GRAY).astype(float)
    out = []
    for r in range(8):
        for c in range(8):
            s = g[r * CELL:(r + 1) * CELL, c * CELL:(c + 1) * CELL]
            bg = float(s[_BORDER].mean())
            dark = float((s < bg - 38).mean())
            bright = float(((s >= bg - 38) & (s > bg + 38)).mean())
            out.append('B' if dark > 0.18 else ('W' if bright > 0.05 else '.'))
    return ''.join(out)


def expected(fen):
    b = chess.Board(fen)
    return ''.join('.' if not b.piece_at(chess.square(c, 7 - r))
                   else ('W' if b.piece_at(chess.square(c, 7 - r)).color else 'B')
                   for r in range(8) for c in range(8))


def diff(fen, obs):
    """Daftar petak (sq:observasi/harapan) yang tak cocok."""
    e = expected(fen)
    return ["%s:%s/%s" % (SQUARES[i], obs[i], e[i])
            for i in range(64) if obs[i] != e[i]]


def match(fen, path='/root/opencode/chess-agent/last_frame.jpg'):
    """Jumlah petak (0..64) yang okupansinya cocok antara FEN dan snapshot."""
    img = cv2.imread(path)
    if img is None:
        return None
    obs, e = occupancy(img), expected(fen)
    return sum(a == b for a, b in zip(obs, e))


def unique_transition(prev_fen, obs, max_ply=2):
    """Satu-satunya urutan langkah legal dari prev_fen yang menghasilkan obs.

    Dipakai bila frame menangkap 2 ply sekaligus (langkah agen + balasan lawan).
    Mengembalikan (list_uci, fen_akhir) bila unik, selain itu None.
    """
    try:
        start = chess.Board(prev_fen)
    except Exception:
        return None
    if not start.is_valid():
        return None

    def walk(board, depth, ucis):
        found = []
        for m in board.legal_moves:
            nx = board.copy()
            nx.push(m)
            seq = ucis + [m.uci()]
            if occupancy_str(nx) == obs:
                found.append((seq, nx.fen()))
            elif depth > 1:
                found.extend(walk(nx, depth - 1, seq))
        return found

    # 1 ply dulu; hanya bila tak ada yang cocok, baru 2 ply.
    one = walk(start, 1, [])
    if len(one) == 1:
        return one[0]
    if one:
        return None  # ambigu pada 1 ply
    two = walk(start, 2, [])
    return two[0] if len(two) == 1 else None


def occupancy_str(board):
    return ''.join('.' if not board.piece_at(chess.square(c, 7 - r))
                   else ('W' if board.piece_at(chess.square(c, 7 - r)).color else 'B')
                   for r in range(8) for c in range(8))


START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"


def orientation_from_obs(obs, fen):
    """Warna di baris bawah layar dari bukti 64/64 observasi fisik vs FEN.

    board_occ.occupancy() memakai LOGICAL=[BR,BL,TL,TR] (Hitam bawah), jadi:
      - obs == expected(fen)          → 'b' (Hitam bawah)
      - obs[::-1] == expected(fen)    → 'w' (Putih bawah)
    Ambigu / tak ada yang eksak 64/64 → None (jangan pernah menebak).
    """
    exp = expected(fen)
    if len(obs) != 64 or len(exp) != 64:
        return None
    if obs == exp:
        return 'b'
    if obs[::-1] == exp:
        return 'w'
    return None


def reconstruct_fen(obs, prev_fen=None):
    """Turunkan FEN otoritatif HANYA dari bukti okupansi 64/64 + legalitas catur.

    Urutan bukti (satu-satunya, tanpa ambang/tebakan):
      1) satu-satunya transisi legal 1/2 ply dari prev_fen (bila ada),
      2) satu-satunya transisi legal 1/2 ply dari posisi awal (pembuka),
    bila keduanya menghasilkan FEN berbeda → ambigu → None (minta FEN otoritatif).
    """
    candidates = []
    for base in ([prev_fen, START_FEN] if prev_fen else [START_FEN]):
        if not base:
            continue
        try:
            b = chess.Board(base)
        except Exception:
            continue
        if not b.is_valid():
            continue
        tr = unique_transition(base, obs, max_ply=2)
        if tr:
            candidates.append(tr[1])
    uniq = set(candidates)
    return next(iter(uniq)) if len(uniq) == 1 else None
