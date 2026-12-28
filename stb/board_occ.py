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
# Bitboard per indeks okupansi (0=a8 … 63=h1): hindari 128× piece_at()
# yang memakan ~2,7 ms per panggilan dan mem-block reader WS ~2 dtk/ply.
SQUARE_BITS = [1 << chess.square(i % 8, 7 - i // 8) for i in range(64)]
_BORDER = np.ones((CELL, CELL), dtype=bool)
_BORDER[3:-3, 3:-3] = False
# Bidak putih besar (Ratu) punya fraksi outline gelap ~0,215 pada frame iQOO,
# sehingga bg-38 dengan ambang dark>0,18 salah membacanya sebagai 'B'.
# bg-48 memisahkan bidak hitam (dark>=0,214) dari bidak putih (dark<=0,165);
# identik dengan BoardDetector di APK agen.
DARK_DELTA = 48


def occupancy(img):
    """Baca keberdaan + warna bidak per petak; indeks 0 = a8, 63 = h1.

    Identik dengan BoardDetector.occFromBlue di APK agen.

    Fakta live 2026-12-28 03:50: papan fisik sudah 2 ply di depan FEN bridge
    (h8d8, h5f6), tapi klasifier grayscale lama memberi false-'W' di h8
    (bright=0,053 vs ambang 0,05; piksel h8 identik dengan petak kosong b8/f8).
    Satu petak palsu itu menghalangi bukti transisi legal 2 ply → 0 kandidat FEN
    → resync FEN basi berulang → agen reconnect/macet.

    Klasifier baru memakai kanal B (hampir kebal terhadap highlight cyan
    last-move yang menurunkan kanal R hingga -140) dengan background tepi
    lokal petak itu sendiri:
      - bidak hitam: center-B jauh lebih gelap dari tepi (d < -45),
      - bidak putih: tekstur/tepi kuat (Laplacian |mean| > 20),
      - kosong (termasuk petak highlight): d >= -45 & edge <= 20.
    Tervalidasi 30/30 frame arsip 412x900 identik dengan klasifier lama,
    dan membetulkan h8 pada frame live hingga 64/64 membuktikan h8d8,h5f6.
    """
    w = cv2.warpPerspective(img, M, (GRID, GRID), flags=cv2.INTER_LINEAR)
    b8 = cv2.cvtColor(w, cv2.COLOR_BGR2RGB)[:, :, 2]
    b = b8.astype(float)
    lap = np.abs(cv2.Laplacian(b8, cv2.CV_64F))
    out = []
    for r in range(8):
        for c in range(8):
            y, x = r * CELL, c * CELL
            s = b[y:y + CELL, x:x + CELL]
            inner = s[8:-8, 8:-8]
            d = float(inner.mean()) - float(s[_BORDER].mean())
            edge = float(lap[y:y + CELL, x:x + CELL].mean())
            # Ambang B -40 (sama dengan BoardDetector.java): bidak hitam f8 pada
            # orientasi Putih bawah ber-delta=-41, edge=22 → dengan -45 salah
            # terbaca 'W' (63/64) dan memblokir peralihan whiteBottom ke Putih.
            out.append('B' if d < -40 else ('W' if edge > 20 else '.'))
    return ''.join(out)


def expected(fen):
    b = chess.Board(fen)
    return occupancy_str(b)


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

    # Satu langkah legal mengubah paling banyak 4 petak okupansi (rokade:
    # raja + benteng = 4; en passant = 3; biasa = 2). Jadi bila jumlah petak
    # yang masih beda terhadap `obs` > 4 * sisa ply, cabang itu TAK MUNGKIN
    # mencapai obs — pruning ini EKSAK (tak membuang satu pun solusi) dan
    # memangkas pencarian 2-ply dari ~1200 node menjadi ~20 node.
    # Tanpa ini, 2,0 dtk per panggilan × 6 panggilan per status mem-block
    # reader WS tunggal → delay 3–7 dtk dan CPU bridge 98%.
    MAX_CHANGED = 4

    def affected_mask(board, m):
        """Bitboard petak yang okupansinya bisa berubah akibat langkah m."""
        f, t = m.from_square, m.to_square
        bits = (1 << f) | (1 << t)
        if board.is_en_passant(m):
            bits |= 1 << chess.square(chess.square_file(t), chess.square_rank(f))
        elif board.is_castling(m):
            # Bitboard 0=a8 … 56=a1: rokade Putih di rank-1 (56), Hitam di rank-8 (0).
            back = 56 if board.turn == chess.WHITE else 0
            if chess.square_file(t) > chess.square_file(f):
                bits |= (1 << (back + 7)) | (1 << (back + 5))
            else:
                bits |= (1 << back) | (1 << (back + 3))
        return bits

    def walk(board, depth, ucis, cur):
        mism = 0
        mism_bits = 0
        for bit, a, b in zip(SQUARE_BITS, cur, obs):
            if a != b:
                mism += 1
                mism_bits |= bit
        if mism == 0:
            return [(ucis, board.fen())]
        if depth == 0 or mism > MAX_CHANGED * depth:
            return []
        found = []
        for m in board.legal_moves:
            # Ply terakhir WAJIB menyentuh semua petak yang masih beda;
            # tanpa ini ~35 copy+push tak perlu tetap dijalankan tiap node.
            if depth == 1 and (mism_bits & ~affected_mask(board, m)):
                continue
            nx = board.copy()
            nx.push(m)
            s = occupancy_str(nx)
            if sum(a != b for a, b in zip(s, obs)) > MAX_CHANGED * (depth - 1):
                continue
            found.extend(walk(nx, depth - 1, ucis + [m.uci()], s))
            if len(found) > 1:
                return found  # ambigu: tak perlu cari kandidat berikutnya
        return found

    # 1 ply dulu; hanya bila tak ada yang cocok, baru 2 ply.
    one = walk(start, 1, [], occupancy_str(start))
    if len(one) == 1:
        return one[0]
    if one:
        return None  # ambigu pada 1 ply
    two = walk(start, 2, [], occupancy_str(start))
    return two[0] if len(two) == 1 else None


def occupancy_str(board):
    w = board.occupied_co[chess.WHITE]
    b = board.occupied_co[chess.BLACK]
    return ''.join('W' if w & bit else ('B' if b & bit else '.')
                   for bit in SQUARE_BITS)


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
