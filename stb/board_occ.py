#!/usr/bin/env python3
"""Deterministik okupansi 64 petak ('.'/'W'/'B') dari snapshot iQOO 412x900.

Dipakai STB sebagai gerbang otoritas FEN: menolak FEN yang kontradiktif dengan
papan fisik (mis. bidak putih hantu di e2), tanpa OCR/ML/readimg.
"""

import chess
import cv2
import numpy as np

QUAD = np.float32([0, 313, 410, 313, 410, 724, 0, 724]).reshape(4, 2)
LOGICAL = np.float32([QUAD[2], QUAD[3], QUAD[0], QUAD[1]]).reshape(4, 2)
M = cv2.getPerspectiveTransform(LOGICAL, np.float32([[0, 0], [384, 0], [384, 384], [0, 384]]))
SQUARES = ["%s%d" % ("abcdefgh"[i % 8], 8 - i // 8) for i in range(64)]


def occupancy(img):
    """Baca keberadaan + warna bidak per petak; indeks 0 = a8, 63 = h1."""
    w = cv2.warpPerspective(img, M, (384, 384), flags=cv2.INTER_LINEAR)
    out = []
    for r in range(8):
        for c in range(8):
            s = w[r * 48:(r + 1) * 48, c * 48:(c + 1) * 48]
            g = cv2.cvtColor(s, cv2.COLOR_BGR2GRAY).astype(float)
            bg = np.concatenate([g[:3, :].ravel(), g[-3:, :].ravel(),
                                 g[:, :3].ravel(), g[:, -3:].ravel()]).mean()
            dark = float((g < bg - 38).mean())
            bright = float((g > bg + 38).mean())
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
