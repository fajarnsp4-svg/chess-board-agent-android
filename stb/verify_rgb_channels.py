#!/usr/bin/env python3
"""Bukti deterministik akar 59/64 vs 64/64: kanal R/B pada Mat tangkap mentah.

Frame fisik last_frame.jpg (byte JPEG q72 yang sama persis dengan yang di-upload
agen ke STB) diklasifikasikan dengan luma RGB (0.299R+0.587G+0.114B) → 64/64.
Mat mentah dari Accessibility/HardwareBuffer yang kanal R/B-nya terbalik
menghasilkan luma BGR (0.299B+0.587G+0.114R) → 59/64, dengan metrik per petak
yang sama persis dengan baris [DIAG] kalibrasi-gagal dari APK v1.0.41.

Kesimpulan: satu-satunya perbaikan yang sah adalah mengklasifikasikan byte JPEG
yang sama dengan STB — bukan menaikkan ambang atau menebak warna.
"""
import sys

import cv2
import numpy as np

import board_occ

FEN = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"


def metrics(g):
    out, det = [], {}
    for r in range(8):
        for c in range(8):
            s = g[r * board_occ.CELL:(r + 1) * board_occ.CELL,
                  c * board_occ.CELL:(c + 1) * board_occ.CELL]
            bg = float(s[board_occ._BORDER].mean())
            dark = float((s < bg - 38).mean())
            bright = float(((s >= bg - 38) & (s > bg + 38)).mean())
            out.append('B' if dark > 0.18 else ('W' if bright > 0.05 else '.'))
            det[board_occ.SQUARES[r * 8 + c]] = (round(dark, 3), round(bright, 3), round(bg))
    return ''.join(out), det


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else '/root/opencode/chess-agent/last_frame.jpg'
    for _ in range(8):
        img = cv2.imread(path)
        if img is not None:
            break
    assert img is not None, "frame tidak terbaca"
    w = cv2.warpPerspective(img, board_occ.M, (board_occ.GRID, board_occ.GRID),
                            flags=cv2.INTER_LINEAR)
    rgb = cv2.cvtColor(w, cv2.COLOR_BGR2RGB).astype(float)
    y_rgb = 0.299 * rgb[:, :, 0] + 0.587 * rgb[:, :, 1] + 0.114 * rgb[:, :, 2]
    y_bgr = 0.299 * rgb[:, :, 2] + 0.587 * rgb[:, :, 1] + 0.114 * rgb[:, :, 0]

    exp = board_occ.expected(FEN)
    occ_rgb, m_rgb = metrics(y_rgb)
    occ_bgr, m_bgr = metrics(y_bgr)
    s_rgb = sum(a == b for a, b in zip(occ_rgb, exp))
    s_bgr = sum(a == b for a, b in zip(occ_bgr, exp))
    print("[STB JPEG q72 / RGB luma] %d/64 diff=%s" % (s_rgb, board_occ.diff(FEN, occ_rgb)))
    print("[raw Mat R/B terbalik / BGR luma] %d/64 diff=%s" %
          (s_bgr, board_occ.diff(FEN, occ_bgr)))
    for sq in ('e4', 'a2', 'c2', 'g2', 'd1'):
        print("  %s STB d/b/bg=%s  raw d/b/bg=%s" % (sq, m_rgb[sq], m_bgr[sq]))
    assert s_rgb == 64, "JPEG kanonik harus eksak 64/64"
    assert s_bgr < 64 and set(x.split(':')[0] for x in board_occ.diff(FEN, occ_bgr)) >= \
        {'e4', 'a2', 'c2', 'g2'}, "peniruan R/B harus mereproduksi diff live"
    # [DIAG] kalibrasi-gagal v1.0.41 dari iQOO (bg mentah, d/b/bg):
    live = {'e4': (0.103, 0.000, 216), 'a2': (0.083, 0.000, 212),
            'c2': (0.091, 0.000, 214), 'g2': (0.090, 0.000, 213),
            'd1': (0.178, 0.000, 210)}
    for sq, (d, b, bg) in live.items():
        assert abs(m_bgr[sq][0] - d) < 0.02, (sq, 'dark', m_bgr[sq][0], d)
        assert abs(m_bgr[sq][2] - bg) <= 1, (sq, 'bg', m_bgr[sq][2], bg)
        assert b < 0.07, (sq, 'bright', m_bgr[sq][1])
        assert m_bgr[sq][2] > m_rgb[sq][2], (sq, 'luma R/B harus lebih terang')
    print("AKAR TERBUKTI: metrik [DIAG] live cocok dengan luma R/B terbalik; "
          "klasifikasi harus memakai byte JPEG yang sama dengan STB (64/64)")


if __name__ == '__main__':
    main()
