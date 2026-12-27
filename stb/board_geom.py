#!/usr/bin/env python3
"""SATU sumber kebenaran geometri papan iQOO, dipakai STB dan dikirim ke APK agen.

Tidak ada dependency OpenCV/chess: modul ini bisa diimpor bridge.py even bila
board_occ.py gagal dimuat. Semua koordinat quad [TL,TR,BR,BL] dalam ukuran
preview 412x900 yang diunggah agen ke /root/opencode/chess-agent/last_frame.jpg;
QUAD_N ialah versi ter-normalisasi [0..1] yang berlaku di resolusi frame mana pun.
"""

CAP_W, CAP_H = 412, 900
QUAD = (0.0, 313.0, 410.0, 313.0, 410.0, 724.0, 0.0, 724.0)
QUAD_N = tuple(float(v) / (CAP_W if i % 2 == 0 else CAP_H)
               for i, v in enumerate(QUAD))
WHITE_BOTTOM = False  # Hitam di bawah pada orientasi iQOO
GRID, CELL = 384, 48
