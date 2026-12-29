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
# Konfirmasi kanal R sebelum mengklasifikasikan 'B' dari kanal B (v1.0.59,
# identik dengan BoardDetector.DARK_R_CONFIRM / DARK_B_OVERRIDE): highlight
# hangat (kuning/merah pada petak skak/last-move) menekan kanal B pada bidak
# PUTIH hingga < -40, namun R naik (deltaR >= +16 pada log & uji sintetis).
# Bidak hitam asli selalu ber-deltaR < 0: pion d6/e5/c7 -16/-17, raja e8 di
# highlight skak merah (Bb5+) -3. Ambang -18 (v1.0.57) menolak pion d6, -12
# (v1.0.58) menolak raja e8 → v1.0.59 memakai R < 0 dengan override B < -90
# untuk bidak hitam sangat gelap pada highlight merah kuat (putih ber-highlight
# maks deltaB = -88 pada uji a=0,65).
# v1.0.62: R >= 0 + B >= -90 ternyata juga menolak bidak HITAM di highlight
# last-move hangat yang lembut: banteng hitam d8 fisik B=-79.8, R=+0.8, E=27
# (10:13:00, iQOO mengirim A8D8 64/64) terbaca 'W' → 63/64 d8:W/B, resync
# tertahan sampai STALL. Skor gabungan B + 0.75*R < -65 memisahkan kasus itu
# (-79.2) dari bidak putih ber-highlet hangat (-80 + 0.75*40 = -50) dengan
# margin ~14 di kedua sisi, tanpa mengubah penolakan putih ber-highlight.
DARK_R_CONFIRM = 0.0
DARK_B_OVERRIDE = -90.0
DARK_WARM_R_WEIGHT = 0.75
DARK_WARM_SCORE = -65.0


def occupancy_detail(img):
    """Okupansi + metrik mentah (delta B, delta R, edge) per petak.

    Identik dengan BoardDetector.occFromBlue di APK agen.
    """
    w = cv2.warpPerspective(img, M, (GRID, GRID), flags=cv2.INTER_LINEAR)
    rgb = cv2.cvtColor(w, cv2.COLOR_BGR2RGB).astype(float)
    b = rgb[:, :, 2]
    r = rgb[:, :, 0]
    lap = np.abs(cv2.Laplacian(b.astype(np.uint8), cv2.CV_64F))
    out, db, dr, edge_all = [], [], [], []
    for rr in range(8):
        for c in range(8):
            y, x = rr * CELL, c * CELL
            sb = b[y:y + CELL, x:x + CELL]
            sr = r[y:y + CELL, x:x + CELL]
            inner_b, inner_r = sb[8:-8, 8:-8], sr[8:-8, 8:-8]
            d = float(inner_b.mean()) - float(sb[_BORDER].mean())
            d_r = float(inner_r.mean()) - float(sr[_BORDER].mean())
            edge = float(lap[y:y + CELL, x:x + CELL].mean())
            db.append(d); dr.append(d_r); edge_all.append(edge)
            # Ambang B -40 (sama dengan BoardDetector.java): bidak hitam f8 pada
            # orientasi Putih bawah ber-delta=-41, edge=22 → dengan -45 salah
            # terbaca 'W' (63/64) dan memblokir peralihan whiteBottom ke Putih.
            dark = d < -40 and (d_r < DARK_R_CONFIRM or d < DARK_B_OVERRIDE
                                or d + DARK_WARM_R_WEIGHT * d_r < DARK_WARM_SCORE)
            out.append('B' if dark else ('W' if edge > 20 else '.'))
    return {"occ": ''.join(out), "delta_b": db, "delta_r": dr, "edge": edge_all}


def occupancy(img):
    """Baca keberadaan + warna bidak per petak; indeks 0 = a8, 63 = h1."""
    return occupancy_detail(img)["occ"]


def expected(fen):
    b = chess.Board(fen)
    return occupancy_str(b)


def diff(fen, obs):
    """Daftar petak (sq:observasi/harapan) yang tak cocok."""
    e = expected(fen)
    return ["%s:%s/%s" % (SQUARES[i], obs[i], e[i])
            for i in range(64) if obs[i] != e[i]]


def diff_detail(fen, obs, detail=None):
    """Seperti diff(), dengan metrik (B/R/edge) untuk diagnostik highlight."""
    e = expected(fen)
    out = []
    for i in range(64):
        if obs[i] != e[i]:
            s = "%s:%s/%s" % (SQUARES[i], obs[i], e[i])
            if detail:
                s += "(B=%.0f,R=%.0f,E=%.0f)" % (
                    detail["delta_b"][i], detail["delta_r"][i], detail["edge"][i])
            out.append(s)
    return out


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
