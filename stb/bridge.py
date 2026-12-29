#!/usr/bin/env python3
"""Agent Bridge (STB) — jembatan WebSocket antara APK agen (iQOO/Mi 17) dan engine.

Tanpa dependency pihak ketiga (stdlib Python 3). Berjalan di Armbian/STB.

Alur default:
  APK agen (non-root) --ws--> STB bridge --UCI--> Stockfish (lokal atau via ADB di Mi 17)
  STB bridge --ws play--> APK agen --> gesture aksesibilitas di app catur

Pakai:
  python3 stb/bridge.py --sf /root/stockfish/sf_19 --threads 1 --hash 32 --movetime 2000
  python3 stb/bridge.py --adb 100.102.251.34:45405 --sf-remote /data/local/tmp/stockfish
  python3 stb/bridge.py --external        # menunggu play lewat POST /play atau stdin

Endpoint HTTP di port yang sama:
  GET  /state            -> JSON status/FEN terakhir
  POST /play  {"uci":"e2e4"}  -> kirim perintah play ke agen arena
"""

import argparse
import base64
import hashlib
import http.server
import json
import os
import queue
import socket
import socketserver
import struct
import subprocess
import sys
import threading
import time
import traceback

import board_geom
import chess

# Timestamp dtk di semua log agar latency deteksi/eksekusi terukur langsung.
_orig_print = print
def print(*args, **kwargs):
    _orig_print("[%s]" % time.strftime("%H:%M:%S"), *args, **kwargs)

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
# Jumlah maksimum petak yang boleh corrupt akibat highlight skak/last-move
# pada jalur recovery toleran (lihat fen_tolerant_ok). Bukan pelonggaran
# tebakan: 62+ petak lain tetap harus cocok 100% + transisi legal unik.
HIGHLIGHT_MAX_BAD = 2
# Batas usia pola recovery toleran (highlight ≤2 petak). Bila okupansi toleran
# yang SAMA tak pernah kembali ke bukti 64/64 lebih lama dari ini, itu bukan
# highlight sesaat melainkan bidak benar-benar hilang (kasus 19:50: ratu putih
# g3 lenyap saat drag Qxg6 terputus, g6 masih ratu hitam → 63/64 g3:./W yang
# menetap). Tanpa batas ini tolerant_hold menahan FEN basi selamanya, resync
# FEN yang sama berulang, dan agen/engine loop mengunci diri.
TOLERANT_HOLD_MAX_S = 6.0
# Batas tanpa kemajuan terverifikasi saat agen terhubung (sama dengan batas
# in-flight _play_confirmed): tampilkan STALL di log/state + satu resync
# ter-gerbang 64/64, tanpa mengirim play buta atau melonggarkan bukti papan.
STALL_WARN_S = 25.0
# DESYNC berulang untuk gestur/posisi yang sama tanpa bukti 64/64 di antaranya
# = drag gagal berulang, bukan transient animasi.
DESYNC_RETRY_LIMIT = 2
DESYNC_WINDOW_S = 30.0
# Catatan 20:28: gerbang 2-frame untuk pion di sisi STB DICABUT: agen diam
# setelah mengirim opponent_move, sehingga frame ke-2 baru tiba ~30 dtk
# kemudian (e4e5 mandek 40 dtk). Deteksi double-push mid-animasi diselesaikan
# di agen iQOO (v1.0.63: 2 screenshot previewSeq berbeda okupansi identik
# sebelum opponent_move/played, lalu frame itu di-upload ke STB dengan header
# X-Frame-Seq = seq yang sama). Bridge TIDAK menunggu settling lagi: klaim
# tiba setelah bukti fisiknya ada di last_frame.jpg, jadi verifikasi 64/64
# memakai cache frame yang sama tanpa snapshot/round-trip tambahan.
# Riwayat FEN otoritatif dipersistenkan ke disk. Tanpa ini, setiap restart bridge
# mengosongkan state → hello agen membawa FEN basi → authoritative_fen tak punya
# basis legal untuk membuktikan posisi fisik → deadlock resync kosong berjam-jam.
# Path state/frame bisa dioverride untuk diagnostik; CHESS_BRIDGE_READ_ONLY=1
# melarang _save_state() menulis ke disk (script uji tak boleh meracuni state live).
STATE_PATH = os.environ.get("CHESS_BRIDGE_STATE",
                            "/root/opencode/chess-agent/bridge_state.json")
READ_ONLY_STATE = os.environ.get("CHESS_BRIDGE_READ_ONLY") == "1"
HISTORY_MAX = 60

# Quad otoritatif ter-normalisasi (0..1) — satu-satunya sumber kebenaran geometri
# papan iQOO, dipakai baik oleh gerbang FEN STB maupun kalibrasi di APK agen.
QUAD_N_STR = ",".join("%.6f" % v for v in board_geom.QUAD_N)


def calibrate_msg(fen, side, view_side=None):
    msg = {"type": "calibrate", "quad": QUAD_N_STR}
    if fen:
        msg["fen"] = fen
    if side in ("w", "b"):
        msg["side"] = side
    # Orientasi otoritatif dari bukti fisik 64/64 di STB: agen WAJIB memakai ini
    # untuk whiteBottom (bukan auto-kalibrasi 64/64 lokal yang rapuh pada 1 petak
    # borderline, mis. f8 delta=-41 vs ambang -45 saat Putih bawah).
    if view_side in ("w", "b"):
        msg["viewSide"] = view_side
    return msg


def quad_is_authoritative(raw):
    """True bila quad agen (ter-normalisasi) sama dengan QUAD_N otoritatif STB."""
    if isinstance(raw, str):
        try:
            raw = [float(x) for x in raw.split(",")]
        except ValueError:
            return False
    if not isinstance(raw, (list, tuple)) or len(raw) != 8:
        return False
    try:
        return all(abs(float(a) - float(b)) <= 0.001
                   for a, b in zip(raw, board_geom.QUAD_N))
    except (TypeError, ValueError):
        return False


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("socket closed")
        buf += chunk
    return buf


def recv_frame(sock):
    b1, b2 = recv_exact(sock, 2)
    opcode = b1 & 0x0F
    masked = bool(b2 & 0x80)
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack("!H", recv_exact(sock, 2))[0]
    elif length == 127:
        length = struct.unpack("!Q", recv_exact(sock, 8))[0]
    mask = recv_exact(sock, 4) if masked else None
    payload = recv_exact(sock, length) if length else b""
    if mask:
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return opcode, payload


SEND_LOCK = threading.Lock()


def send_frame(sock, opcode, data=b""):
    header = bytes([0x80 | opcode])
    n = len(data)
    if n < 126:
        header += bytes([n])
    elif n < 65536:
        header += bytes([126]) + struct.pack("!H", n)
    else:
        header += bytes([127]) + struct.pack("!Q", n)
    # WS handler, self-heal dan endpoint /play mengirim ke socket yang sama dari
    # thread berbeda: tanpa kunci, header+payload bisa seling-seling → stream WS
    # korup → OkHttp putus & reconnect tiap ~25 dtk.
    with SEND_LOCK:
        sock.sendall(header + data)


def send_text(sock, obj):
    data = obj.encode("utf-8") if isinstance(obj, str) else json.dumps(obj)
    try:
        send_frame(sock, 0x1, data.encode("utf-8"))
    except OSError:
        pass


FRAME_PATH = os.environ.get("CHESS_BRIDGE_FRAME",
                            "/root/opencode/chess-agent/last_frame.jpg")
try:
    import board_occ
except Exception as _e:
    board_occ = None
    print("[bridge] board_occ tak dimuat:", _e, flush=True)


def fresh_occupancy(b, timeout=0.45, force_new=False):
    """Minta frame baru dari agen lalu baca okupansi 64 petak deterministik.

    Cache per mtime: satu rantai WS (played/status → authoritative_fen →
    self_heal_calibration → mismatch_persists) memanggil fungsi ini 3–4 kali
    berturut-turut. Tanpa cache, tiap panggilan mengirim `snapshot` + menunggu
    frame baru ~0,8 dtk dan mem-block reader WS tunggal → status/opponent_move
    telat 2–4 dtk (sumber delay ~6 dtk yang dirasakan user). Dengan cache,
    panggilan pada frame yang sama instan; bukti tetap okupansi 64/64 dari
    frame fisik yang sama, bukan tebakan.
    force_new=True: selalu minta frame lebih baru dari cache/mtime saat ini
    (dipakai recheck `opponent_move` agar bukti bukan frame yang sama).
    """
    if board_occ is None:
        return None
    with b.lock:
        arena = b.arena
    if arena is None:
        return None
    try:
        mtime0 = os.path.getmtime(FRAME_PATH) if os.path.exists(FRAME_PATH) else 0
    except OSError:
        mtime0 = 0
    cache = getattr(b, "_occ_cache", None)
    age = time.time() - mtime0 if mtime0 else 999
    # Frame segar (<0,75 dtk) atau sudah di-decode pada mtime ini → pakai cache
    # instan. Frame basi (>=0,75 dtk) WAJIB meminta snapshot baru: cache tidak
    # boleh mengabaikan snapshot (kalau tidak, status C2C4 memakai frame d2d4).
    # force_new: selalu minta frame lebih baru (recheck `opponent_move`).
    if (not force_new) and age < 0.75 and cache and cache[0] == mtime0 and mtime0 > 0:
        return cache[1]
    # v1.0.63: POST /frame langsung mengisi _occ_cache dari byte yang baru
    # di-upload, sehingga klaim `seq` memakai cache itu tanpa snapshot/timeout.
    # Frame basi / belum ada tetap meminta snapshot baru (termasuk saat mtime0=0).
    if force_new or age >= 0.75:
        try:
            send_text(arena, {"type": "snapshot"})
        except Exception as e:
            print("[bridge] snapshot gagal dikirim:", e, flush=True)
            return None
        deadline = time.time() + timeout
        fresh = False
        while time.time() < deadline:
            try:
                if os.path.exists(FRAME_PATH) and os.path.getmtime(FRAME_PATH) > mtime0:
                    fresh = True
                    break
            except OSError:
                pass
            time.sleep(0.03)
        if not fresh:
            print("[bridge] frame baru tak tiba dalam %.2f dtk; pakai frame terakhir "
                  "(tetap wajib bukti 64/64)" % timeout, flush=True)
    try:
        mtime1 = os.path.getmtime(FRAME_PATH) if os.path.exists(FRAME_PATH) else 0
    except OSError:
        mtime1 = 0
    if cache and cache[0] == mtime1 and mtime1 > 0:
        return cache[1]
    # cv2 diakses lewat board_occ agar modul ini tetap stdlib-only saat startup.
    img = board_occ.cv2.imread(FRAME_PATH)
    if img is None:
        return None
    det = board_occ.occupancy_detail(img)
    obs = det["occ"]
    b._occ_cache = (mtime1, obs, det)
    return obs


def fresh_detail(b):
    """Metrik B/R/edge dari frame yang terakhir di-decode fresh_occupancy()."""
    cache = getattr(b, "_occ_cache", None)
    if not cache or len(cache) < 3:
        return None
    try:
        mtime = os.path.getmtime(FRAME_PATH) if os.path.exists(FRAME_PATH) else 0
    except OSError:
        return None
    return cache[2] if cache[0] == mtime and mtime > 0 else None


def fen_matches(fen, obs):
    """(jumlah cocok 0..64, daftar petak beda) antara FEN dan okupansi fisik."""
    try:
        e = board_occ.expected(fen)
    except Exception:
        return 0, ["FEN_INVALID"]
    n = sum(a == c for a, c in zip(obs, e))
    return n, board_occ.diff(fen, obs)


def obs_aligned(fen, obs, view_side=None):
    """Selaraskan frame mentah ke konvensi FEN (a8..h1).

    iQOO dengan Putih bawah memutar papan 180° terhadap FEN; memakai obs
    mentah terhadap FEN menghasilkan 32/64 pada posisi awal dan mengunci
    resync selamanya (kasus 02:11:03). Terima orientasi yang benar-benar
    membuktikan 64/64; bila belum, skor tertinggi (tie → view_side).
    """
    if obs is None:
        return None
    n0, _ = fen_matches(fen, obs)
    if n0 == 64:
        return obs
    rev = obs[::-1]
    n1, _ = fen_matches(fen, rev)
    if n1 == 64:
        return rev
    if n1 > n0 or (n1 == n0 and view_side == "w"):
        return rev
    return obs


def frame_proves_state(fen):
    """(True, 'b'/'w') bila FRAME_PATH membuktikan `fen` 64/64 pada salah satu orientasi."""
    if board_occ is None or not fen:
        return False, None
    try:
        img = board_occ.cv2.imread(FRAME_PATH)
        obs = board_occ.occupancy(img) if img is not None else None
    except Exception:
        return False, None
    if obs is None:
        return False, None
    for vs, o in (("b", obs), ("w", obs[::-1])):
        if fen_matches(fen, o)[0] == 64:
            return True, vs
    return False, None


def highlight_bad_compatible(bad):
    """Petak beda hanya acceptable bila bisa dijelaskan highlight, bukan bidak lain.

    Highlight (merah skak / biru last-move) bisa menyembunyikan bidak
    (obs='.', expected='W'/'B') atau memunculkan bintik gelap/tepi palsu
    (obs='B'/'W', expected='.'). Tetapi TIDAK pernah membalik warna bidak
    ('B' vs 'W') — kalau itu terjadi, posisi benar-benar berbeda dan
    harus ditolak, bukan ditebak.
    """
    for item in bad:
        try:
            _, pair = item.split(":", 1)
            o, e = pair.split("/", 1)
        except ValueError:
            return False
        if o == e:
            continue
        if o == "." and e in ("W", "B"):
            continue
        if o in ("W", "B") and e == ".":
            continue
        return False
    return True


def single_color_flip(bad):
    """Tepat satu petak warna bidak terbalik ('W/B' atau 'B/W'), tanpa beda lain."""
    if len(bad) != 1:
        return False
    try:
        _, pair = bad[0].split(":", 1)
        o, e = pair.split("/", 1)
    except ValueError:
        return False
    return (o, e) in (("W", "B"), ("B", "W"))


def tolerant_destination_flip(base, obs):
    """Satu langkah legal 1-ply yang cocok 63/64, beda 1 warna-flip di tujuan.

    Highlight last-move di iQOO kadang membuat bidak Hitam di petak tujuan
    terbaca Putih (kasus 07:42 b8d8 -> d8:W/B dan 09:07 c8d8 -> d8:W/B).
    Frame fisik tetap membuktikan asal mengosong & tujuan terisi; bila tepat
    satu langkah legal memenuhi, terima FEN turunannya. Bila >1 kandidat,
    kembalikan None agar jalur ambigu/HOLD tetap aman.
    """
    try:
        board = chess.Board(base)
    except ValueError:
        return None
    # Satu langkah legal mengubah okupansi paling banyak 4 petak (rokade),
    # dan hasil akhir harus beda tepat 1 petak dari obs → bila base beda
    # >5 petak, tak ada langkah yang bisa memenuhi. Pruning EKSAK: langsung
    # lewati basis jauh (posisi awal / riwayat lama) tanpa ~30 board.copy().
    if sum(a != c for a, c in zip(board_occ.expected(base), obs)) > 5:
        return None
    found = []
    for m in board.legal_moves:
        nx = board.copy()
        nx.push(m)
        derived = nx.fen()
        n, bad = fen_matches(derived, obs)
        if n == 63 and single_color_flip(bad) \
                and bad[0].startswith(chess.square_name(m.to_square) + ":"):
            found.append(([m.uci()], derived, bad[0]))
    return found[0] if len(found) == 1 else None


def fen_tolerant_ok(fen, obs, max_bad=HIGHLIGHT_MAX_BAD):
    """Bukti fisik yang tahan highlight skak (≤2 petak corrupt).

    Kasus nyata 2026-12-28 18:54: raja Putih d2 dalam skak → highlight
    merah membuat d2 terbaca kosong (edge 2.9) dan tepi highlight di d3
    memunculkan bidak hitam palsu (delta -43 vs ambang -40), sehingga
    okupansi 62/64 tak pernah membuktikan FEN maupun transisi legal dan
    bridge/agen mengunci diri dalam deadlock resync berjam-jam.
    """
    n, bad = fen_matches(fen, obs)
    return n == 64 or (n >= 64 - max_bad and len(bad) <= max_bad
                       and highlight_bad_compatible(bad))


def tolerant_hold(base, obs_eff, max_bad=HIGHLIGHT_MAX_BAD):
    """Bukti bahwa `base` masih berlaku walau ≤max_bad petak corrupt highlight.

    TIDAK menebak langkah baru dari piksel yang rusak: bila beberapa langkah
    legal juga kompatibel (mis. raja skak yang highlight-nya menimpa d2/d3),
    kita hanya menahan FEN otoritatif terakhir dan meminta resync baseline
    ke agen. Frame berikutnya yang bersih akan membuktikan posisi baru bila
    memang ada langkah.
    """
    n, bad = fen_matches(base, obs_eff)
    if n == 64:
        return (base, [])
    if n >= 64 - max_bad and len(bad) <= max_bad and highlight_bad_compatible(bad):
        return (base, bad)
    return None


class UciEngine:
    """Driver UCI persisten (lokal di STB atau lewat ADB shell ke Mi 17)."""

    def __init__(self, cmd):
        self.cmd = cmd
        self.proc = subprocess.Popen(
            cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, bufsize=1
        )
        self.lines = queue.Queue()
        self.stop = False
        threading.Thread(target=self._reader, daemon=True).start()
        self.send("uci")
        self.wait_for("uciok", 15)
        self.send("isready")
        self.wait_for("readyok", 15)

    def _reader(self):
        try:
            for line in self.proc.stdout:
                if self.stop:
                    break
                self.lines.put(line.strip())
        except Exception:
            pass
        finally:
            self.lines.put("__engine_died__")

    def send(self, line):
        try:
            self.proc.stdin.write(line + "\n")
            self.proc.stdin.flush()
        except OSError:
            raise RuntimeError("engine stdin gagal")

    def wait_for(self, prefix, timeout):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                line = self.lines.get(timeout=max(0.05, deadline - time.time()))
            except queue.Empty:
                break
            if line == "__engine_died__":
                raise RuntimeError("proses engine mati")
            if line.startswith(prefix):
                return line
        raise TimeoutError("timeout menunggu " + prefix)

    def bestmove(self, fen, movetime_ms, threads, hash_mb):
        self.send(f"setoption name Threads value {threads}")
        self.send(f"setoption name Hash value {hash_mb}")
        self.send("position fen " + fen)
        self.send(f"go movetime {int(movetime_ms)}")
        line = self.wait_for("bestmove", movetime_ms / 1000.0 + 20)
        parts = line.split()
        if len(parts) < 2 or parts[1] == "(none)":
            raise RuntimeError("engine tak menghasilkan bestmove")
        return parts[1]

    def close(self):
        self.stop = True
        try:
            self.send("quit")
        except Exception:
            pass
        try:
            self.proc.terminate()
        except Exception:
            pass


class Bridge:
    def __init__(self, args):
        self.args = args
        self.lock = threading.RLock()
        self.arena = None          # socket APK agen (pemain)
        self.engine_peer = None    # socket opsional peran engine
        self.state = {
            "fen": None, "last_opponent": None, "last_play": None,
            "clients": 0,
            "engine": args.sf or (args.sf_remote if args.adb else None) or "external"
        }
        self.fen_history = []
        # state_proven: apakah state["fen"] dibuktikan 64/64 oleh frame fisik
        # terakhir. Disk/klaim saja TIDAK cukup untuk calibrate atau sinkron Mi17.
        self.state_proven = False
        self.stalled = False
        self.last_progress_ts = time.time()
        self.last_stall_log_ts = 0.0
        self.last_stall_resync_ts = 0.0
        self.queued_play = None  # (uci, fen, ts) bertahan lintas disconnect agen
        self._load_state()
        # Gerbang transien: frame saat animasi bidak berjalan cuma 62/64 dan
        # berubah tiap frame. Resync/calibrate hanya boleh dipicu bila mismatch
        # yang SAMA bertahan minimal 2 frame berturut-turut (~2,2 dtk a11y).
        self.last_mismatch_obs = None
        self.last_mismatch_ts = 0
        self.mismatch_streak = 0
        # Replay bestmove saat hello HANYA sekali per posisi (agent sering
        # mengirim beberapa hello dalam satu reconnect; replay berulang
        # mengirim 2 gestur drag berdekatan yang saling membatalkan).
        self.last_play_placement = None
        self.last_play_ts = 0
        self.replay_sent = False
        # Gerbang satu play in-flight (lihat _play_confirmed / send_play).
        self.pending_play_uci = None
        self.pending_play_ts = 0.0
        self.pending_play_fen = None
        self.play_confirmed_uci = None
        # Identitas frame fisik terakhir yang disimpan POST /frame (X-Frame-Seq
        # dari previewSeq APK). Dipakai mencocokkan klaim played/opponent_move
        # dengan byte JPEG yang tepat tanpa meminta snapshot tambahan.
        self.frame_seq = None
        # Kirim calibrate sekali per koneksi WebSocket arena baru: instance agen
        # yang baru Start selalu butuh quad + FEN + viewSide otoritatif, walau
        # SharedPreferences-nya sudah menyimpan kalibrasi yang valid.
        self.calibrate_sent_socket = None
        # Calibrate yang ditahan saat hello karena FEN disk belum 64/64:
        # dikirim sekali dari request_resync() tepat setelah FEN terbukti fisik
        # (kasus 10:44:18: APK baru ter-install tanpa quad lokal + FEN disk
        # basi → resync tanpa calibrate → "Kalibrasi belum ada" → STALL 3 mnt).
        self.calibrate_pending_socket = None
        # State HOLD / recovery toleran: lihat TOLERANT_HOLD_MAX_S.
        self.tolerant_key = None
        self.tolerant_since = 0.0
        self.hold = False
        self.hold_reason = ""
        self.desync_uci = None
        self.desync_ts = 0.0
        self.desync_count = 0
        # Konfirmasi 2 frame untuk kandidat yang mengandung langkah pion,
        # plus HOLD bila kandidat FEN ambigu menetap (turn bertentangan).
        self.ambiguous_key = None
        self.ambiguous_since = 0.0
        self.uci = None
        if args.sf or (args.adb and args.sf_remote):
            if args.adb:
                cmd = ["adb", "-s", args.adb, "shell", "su", "-c", args.sf_remote]
            else:
                cmd = [args.sf]
            print("[bridge] starting UCI:", " ".join(cmd), flush=True)
            self.uci = UciEngine(cmd)

    def _load_state(self):
        try:
            with open(STATE_PATH) as f:
                d = json.load(f)
            if isinstance(d, dict):
                for k in ("fen", "side", "viewSide"):
                    if d.get(k):
                        self.state[k] = d[k]
                if isinstance(d.get("history"), list):
                    self.fen_history = [x for x in d["history"][-HISTORY_MAX:]
                                        if isinstance(x, str) and x]
            if self.state.get("fen"):
                print("[bridge] state dipulihkan dari disk:", self.state["fen"],
                      "(%d riwayat FEN)" % len(self.fen_history), flush=True)
        except Exception as e:
            print("[bridge] state disk tak dibaca:", e, flush=True)
        # State dari disk belum dibuktikan apa pun sampai cocok 64/64 dengan frame.
        # Bila terbukti, orientasi fisik yang menang mengoreksi viewSide/side disk
        # (kasus 09:16: disk viewSide:b padahal papan fisik Putih bawah).
        self.state_proven, prov_vs = frame_proves_state(self.state.get("fen"))
        if self.state_proven and prov_vs in ("w", "b"):
            self.state["viewSide"] = prov_vs
            self.state["side"] = prov_vs
        if self.state.get("fen") and not self.state_proven:
            print("[bridge] state disk belum terbukti 64/64 oleh frame fisik; "
                  "calibrate/sinkron Mi17 ditahan sampai ada bukti", flush=True)

    def _save_state(self):
        if READ_ONLY_STATE:
            return
        try:
            d = {"fen": self.state.get("fen"), "side": self.state.get("side"),
                 "viewSide": self.state.get("viewSide"),
                 "history": self.fen_history[-HISTORY_MAX:]}
            tmp = STATE_PATH + ".tmp"
            with open(tmp, "w") as f:
                json.dump(d, f)
            os.replace(tmp, STATE_PATH)
        except Exception as e:
            print("[bridge] gagal simpan state:", e, flush=True)

    def _clear_hold(self):
        """Bukti fisik 64/64 baru masuk: lepaskan HOLD & reset hitungan desync."""
        self.tolerant_key = None
        self.tolerant_since = 0.0
        self.hold = False
        self.hold_reason = ""
        self.desync_uci = None
        self.desync_ts = 0.0
        self.desync_count = 0
        self.ambiguous_key = None
        self.ambiguous_since = 0.0
        # Gerbang satu play in-flight: play berikutnya dilarang sampai play
        # sebelumnya dibuktikan mendarat 64/64 di papan fisik (kasus 01:55:53
        # g8f6 + 01:55:56 e7e6 dua play bersamaan → agen putus).
        self.pending_play_uci = None
        self.pending_play_ts = 0.0
        self.pending_play_fen = None
        self.play_confirmed_uci = None

    def _set_hold(self, reason):
        if not self.hold:
            print("[bridge] HOLD: " + reason, flush=True)
        self.hold = True
        self.hold_reason = reason

    def _remember_fen(self, fen):
        """Catat FEN otoritatif (bukti fisik 64/64) sebagai basis recovery."""
        if not fen:
            return
        if not self.fen_history or self.fen_history[-1] != fen:
            self.fen_history.append(fen)
            if len(self.fen_history) > HISTORY_MAX:
                del self.fen_history[:-HISTORY_MAX]
        self._save_state()

    def _expected_after_play(self, uci):
        """FEN yang diharapkan setelah `uci` dimainkan dari FEN otoritatif state."""
        with self.lock:
            f = self.state.get("fen") or ""
        if not f:
            return None
        try:
            b = chess.Board(f)
            m = chess.Move.from_uci(uci)
            if m not in b.legal_moves:
                return None
            b.push(m)
            return b.fen()
        except ValueError:
            return None

    def _play_confirmed(self):
        """True bila tak ada play tertunda, atau play itu sudah dibuktikan 64/64.

        Terima pula bila frame fisik sudah satu langkah lawan lebih maju dari
        posisi setelah play (play mendarat, lalu lawan sempat bergerak). Batas
        waktu 20 dtk mencegah deadlock permanen bila frame tak pernah tiba;
        DESYNC/HOLD/resync menangani kegagalan gestur.
        """
        uci = self.pending_play_uci
        if not uci:
            return True
        now = time.time()
        if now - self.pending_play_ts > 20:
            self.pending_play_uci = None
            self.pending_play_fen = None
            return True
        if self.play_confirmed_uci == uci:
            self.pending_play_uci = None
            self.pending_play_fen = None
            return True
        expected = self.pending_play_fen
        if not expected:
            return False
        obs = fresh_occupancy(self)
        if obs is None:
            return False
        # Cek langsung terhadap basis `expected` (JANGAN authoritative_fen:
        # itu menelusuri seluruh fen_history × 2 orientasi → ribuan board).
        with self.lock:
            vs = self.state.get("viewSide")
        obs_eff = obs_aligned(expected, obs, vs)
        n, bad = fen_matches(expected, obs_eff)
        confirmed = n == 64 or (n == 63 and single_color_flip(bad))
        got_place = expected.split()[0]
        if not confirmed:
            # Satu ply lawan setelah play kita boleh (play mendarat, lawan
            # sempat jalan). DILARANG menerima 2 ply: itu bukan konfirmasi
            # play ini, melainkan posisi yang sudah bergeser tanpa bukti.
            try:
                b0 = chess.Board(expected)
                obs_str = ''.join(obs_eff)
                cands = []
                for m in b0.legal_moves:
                    b0.push(m)
                    if board_occ.occupancy_str(b0) == obs_str:
                        cands.append(b0.fen())
                    b0.pop()
                if len(cands) == 1:
                    confirmed = True
                    got_place = cands[0].split()[0]
            except ValueError:
                confirmed = False
        if confirmed:
            self.play_confirmed_uci = uci
            self.pending_play_uci = None
            self.pending_play_fen = None
            self.last_progress_ts = time.time()
            self.stalled = False
            print("[bridge] play %s terkonfirmasi papan fisik (%s)"
                  % (uci, got_place), flush=True)
        return confirmed

    def wait_frame_seq(self, seq, timeout=0.35):
        """Tunggu singkat sampai POST /frame dengan X-Frame-Seq == seq tiba.

        APK v1.0.63 meng-upload byte JPEG yang diklasifikasikan sebelum
        mengirim played/opponent_move dengan `seq` = previewSeq yang sama.
        WS dan HTTP lewat 2 koneksi sehingga urutan tiba bisa terbalik beberapa
        ms; ini TIDAK mengirim snapshot (snapshot = lastFrame cache, bukan frame
        baru) dan tidak menahan reader lebih lama dari yang diperlukan.
        APK lama tanpa `seq` langsung lolos dan memakai jalur fresh_occupancy.
        """
        if seq is None:
            return True
        try:
            seq = int(seq)
        except (TypeError, ValueError):
            return True
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self.lock:
                if self.frame_seq == seq:
                    return True
            time.sleep(0.01)
        return False

    def play_for(self, fen, source="opponent"):
        uci = None
        reason = None
        if self.uci:
            try:
                uci = self.uci.bestmove(fen, self.args.movetime, self.args.threads, self.args.hash)
            except Exception as e:
                reason = str(e)
        elif self.engine_peer:
            send_text(self.engine_peer, {"type": "fen", "fen": fen})
            return  # engine peer akan mengirim {"type":"bestmove", ...}
        elif getattr(self.args, "external", False):
            return  # engine eksternal (mi17_engine_loop) menjawab lewat POST /play
        else:
            reason = "engine tak tersedia: kirim POST /play atau ketik 'play <uci>' di stdin"
        if uci:
            self.send_play(uci, fen, source)
        else:
            print("[bridge] engine gagal:", reason, flush=True)
            self.broadcast({"type": "error", "message": reason})

    def send_play(self, uci, fen=None, source="external"):
        # Dilarang mengirim play baru sebelum play sebelumnya terbukti mendarat
        # 64/64 di papan fisik (kasus 01:55:53 g8f6 + 01:55:56 e7e6 → agen stop).
        if not self._play_confirmed():
            print("[bridge] play", uci,
                  "DITAHAN: play", self.pending_play_uci,
                  "belum terkonfirmasi 64/64", flush=True)
            return False
        # state["fen"] HANYA diubah oleh authoritative_fen / POST /fen yang
        # dibuktikan okupansi fisik 64/64 — bukan oleh balasan engine/HTTP.
        with self.lock:
            self.state["last_play"] = uci
            f = self.state.get("fen") or ""
            placement = f.split()[0] if f else None
            self.last_play_placement = placement
            self.last_play_ts = time.time()
            self.replay_sent = False
            self.queued_play = None
            target = self.arena
        if target is None:
            with self.lock:
                self.queued_play = (uci, placement, time.time())
            print("[bridge] belum ada agen arena terhubung; play", uci,
                  "diantrekan (replay setelah 64/64)", flush=True)
            return False
        try:
            send_text(target, {"type": "play", "uci": uci})
        except Exception as e:
            with self.lock:
                self.queued_play = (uci, placement, time.time())
            print("[bridge] gagal kirim play", uci, ":", e,
                  "; diantrekan", flush=True)
            return False
        with self.lock:
            self.pending_play_uci = uci
            self.pending_play_ts = time.time()
            self.pending_play_fen = self._expected_after_play(uci)
            self.play_confirmed_uci = None
        print("[bridge] -> play", uci, "(from", source + ")", flush=True)
        return True

    def broadcast(self, obj):
        with self.lock:
            peers = [p for p in (self.arena, self.engine_peer) if p]
        for p in peers:
            send_text(p, obj)

    def calibration_pending(self):
        """True bila calibrate yang ditahan saat hello belum dikirim ke agen."""
        with self.lock:
            return self.calibrate_pending_socket is not None

    def request_resync(self, sock=None):
        with self.lock:
            fen = self.state.get("fen") or ""
            side = self.state.get("side")
            target = sock or self.arena
        if target is None:
            return
        if self.hold:
            print("[bridge] resync ditahan: HOLD aktif (%s)" % self.hold_reason,
                  flush=True)
            return
        if not fen:
            print("[bridge] resync ditahan: belum ada FEN otoritatif (bukti 64/64)",
                  flush=True)
            return
        # Jangan pernah memaksa agent kembali ke FEN yang tidak dibuktikan 64/64
        # oleh frame fisik: itu mengunci kedua sisi dalam mismatch yang sama
        # (terbukti 03:43–03:52: FEN basi move-20 di-resync tiap ~3 dtk sementara
        # papan fisik sudah h8d8,h5f6 → agent reconnect & tak pernah mendeteksi).
        obs_raw = fresh_occupancy(self)
        # Sebelum menahan resync karena FEN state basi, coba buktikan posisi
        # fisik terbaru dari frame yang sama. Tanpa ini, satu frame corrupt
        # sesaat (mis. a7:W/B) menolak opponent_move → agen berhenti lapor
        # mismatch → bridge mengunci state basi di "resync ditahan" walau frame
        # berikutnya membuktikan 1 langkah legal unik (kasus 20:24 d2d3).
        if obs_raw is not None:
            adopted = self.authoritative_fen(None, "resync-gate", obs=obs_raw)
            if adopted:
                fen = adopted
                with self.lock:
                    self.state["fen"] = adopted
                    self._save_state()
                    side = self.state.get("side")
        # Selaraskan orientasi Putih-bawah sebelum mengecek bukti 64/64:
        # tanpa ini resync selalu ditahan 32/64 walau papan fisik 64/64.
        obs = obs_aligned(fen, obs_raw, self.state.get("viewSide")) \
            if obs_raw is not None else None
        if fen and obs is not None:
            n, bad = fen_matches(fen, obs)
            if n != 64:
                if self.mismatch_persists(obs) and (
                        fen_tolerant_ok(fen, obs) or fen_tolerant_ok(fen, obs[::-1])):
                    print("[bridge] resync diizinkan (highlight-tolerant %d/64: %s)"
                          % (n, ", ".join(bad[:4])), flush=True)
                else:
                    print("[bridge] resync ditahan: FEN state %d/64 (bukan bukti fisik)" % n,
                          flush=True)
                    return
            if n == 64:
                with self.lock:
                    pending_cal = self.calibrate_pending_socket
                    self.calibrate_pending_socket = None
                auth_view = self.state.get("viewSide")
                if pending_cal is target and auth_view in ("w", "b"):
                    # Bukti 64/64 baru tiba: penuhi calibrate yang ditahan saat
                    # hello (SEKALI per koneksi, memakai quad + FEN + viewSide
                    # otoritatif dari frame fisik yang sama). Tanpa ini agen yang
                    # baru Start tak pernah menerima quad dan menolak semua play.
                    send_text(target, calibrate_msg(fen, side, auth_view))
                    with self.lock:
                        self.calibrate_sent_socket = target
                    print("[bridge] -> calibrate (bukti 64/64 pasca-resync):", fen,
                          flush=True)
        msg = {"type": "resync", "fen": fen}
        if side in ("w", "b"):
            msg["side"] = side
        send_text(target, msg)
        print("[bridge] -> resync:", fen, flush=True)

    def mismatch_persists(self, obs):
        """True bila okupansi tak cocok yang sama muncul pada >=2 frame berurutan."""
        if obs is None:
            return False
        now = time.time()
        # Status "FEN tidak cocok" dari agen datang tiap ~4,5 dtk; jendela 3 dtk
        # membuat streak selalu reset → "mismatch transien" selamanya walaupun
        # okupansi 61/64 yang SAMA menetap berbulan-bulan (tidak pernah resync).
        if obs == self.last_mismatch_obs and now - self.last_mismatch_ts < 12.0:
            self.mismatch_streak += 1
        else:
            self.last_mismatch_obs = obs
            self.last_mismatch_ts = now
            self.mismatch_streak = 1
        return self.mismatch_streak >= 2

    def check_stall(self):
        """Tandai STALL bila agen terhubung tapi tak ada bukti papan/play maju.

        Tidak membaca jam catur dan TIDAK mengirim play buta: hanya log satu
        kali per jendela + satu `request_resync()` yang tetap lewat gerbang
        64/64/HOLD. Dipanggil dari GET /state (engine loop men-poll ~1 dtk).
        """
        do_resync = False
        with self.lock:
            if self.arena is None or self.hold:
                self.stalled = False
                self.last_stall_log_ts = 0.0
                self.last_stall_resync_ts = 0.0
                return
            now = time.time()
            age = now - self.last_progress_ts
            if age < STALL_WARN_S:
                self.stalled = False
                self.last_stall_log_ts = 0.0
                self.last_stall_resync_ts = 0.0
                return
            self.stalled = True
            if now - self.last_stall_log_ts >= 10:
                self.last_stall_log_ts = now
                print("[bridge] STALL: tak ada kemajuan terverifikasi %.0f dtk "
                      "(agent terhubung, frame/play tak membaik)" % age, flush=True)
            if now - self.last_stall_resync_ts >= 20:
                self.last_stall_resync_ts = now
                do_resync = True
        if do_resync:
            self.request_resync()

    def authoritative_fen(self, claimed, source, obs=None):
        """FEN otoritatif = SATU bukti unik dari frame fisik iQOO 64/64 + legalitas catur.

        Kumpulkan SEMUA kandidat yang dibuktikan oleh frame baru (claimed/state
        yang cocok 64/64, atau tepat satu transisi legal 1/2 ply dari state,
        claimed, maupun posisi awal). Terima HANYA bila tepat satu FEN unik;
        frame basi/ambigu → None (jangan pernah memakai FEN basi/tebakan).
        """
        if board_occ is None:
            return claimed
        obs = obs if obs is not None else fresh_occupancy(self)
        if obs is None:
            print("[bridge] %s: frame baru tak tersedia, FEN ditahan" % source, flush=True)
            return None
        with self.lock:
            prev = self.state.get("fen")
        # Frame mentah dari agen mengikuti orientasi papan iQOO (whiteBottom):
        # Hitam bawah → obs langsung; Putih bawah → obs diputar 180°.
        # Kumpulkan bukti untuk KEDUA orientasi; terima hanya bila tepat satu
        # yang membuktikan satu FEN unik dalam konvensi FEN standar.
        def collect(obs_eff, bases):
            cands = {}
            for tag, base in bases:
                derived = None
                if not base:
                    continue
                n, bad = fen_matches(base, obs_eff)
                if n == 64:
                    derived, proof = base, tag + " (64/64)"
                elif (tag == "claimed" and source in ("opponent_move", "played")
                      and n == 63 and single_color_flip(bad)):
                    # Satu petak warna terbalik pada klaim agen (mis. a7:W/B
                    # berulang 20:21/20:24/20:31 saat overlay highlight/animasi)
                    # tak boleh menggagalkan deteksi lawan hingga ~44 dtk.
                    # 63 petak lain tetap 100% cocok dengan FEN deterministik
                    # agen, jadi ini bukan tebakan langkah baru.
                    derived, proof = base, tag + " (63/64 + 1 warna-flip: " + bad[0] + ")"
                else:
                    tr = board_occ.unique_transition(base, obs_eff, max_ply=2)
                    if tr:
                        ucis, derived = tr
                        proof = "%s + %s" % (tag, ",".join(ucis))
                    elif tag in ("state", "claimed"):
                        tr2 = tolerant_destination_flip(base, obs_eff)
                        if tr2:
                            ucis, derived, bad_t = tr2
                            proof = ("%s + %s (63/64 + 1 warna-flip di tujuan: %s)"
                                     % (tag, ",".join(ucis), bad_t))
                    # Ambiguitas promosi: q/r/b/n punya okupansi warna identik.
                    # unique_transition mengembalikan None (ambigu), tapi bila
                    # SEMUA kandidat 1-ply yang cocok obs adalah promosi asal->
                    # tujuan sama, pilih queen (default aman; bukan tebak asal/tujuan).
                    if not derived and tr is None:
                        try:
                            b0 = chess.Board(base)
                            obs_str = ''.join(obs_eff)
                            promo_hits = []
                            for m in b0.legal_moves:
                                b0.push(m)
                                if board_occ.occupancy_str(b0) == obs_str:
                                    promo_hits.append(m)
                                b0.pop()
                            if len(promo_hits) > 1 and all(m.promotion is not None for m in promo_hits):
                                sqs = {(m.from_square, m.to_square) for m in promo_hits}
                                if len(sqs) == 1:
                                    pick = next((m for m in promo_hits if m.promotion == chess.QUEEN), None)
                                    if pick is not None:
                                        nx = b0.copy(); nx.push(pick)
                                        derived = nx.fen()
                                        proof = "%s + %s (promosi default=q)" % (tag, pick.uci())
                                        print("[bridge] %s: ambiguitas promosi %s (q/r/b/n) -> default q"
                                              % (source, pick.uci()[:4]), flush=True)
                        except Exception:
                            pass
                if not derived:
                    continue
                # Deduplikasi posisi: state & claimed bisa identik occupansi tapi
                # beda ep/counter (mis. g2g4: '-' vs 'g3'). Itu SATU posisi,
                # bukan ambiguitas; pilih FEN dengan ep paling informatif.
                f = derived.split()
                key = (f[0], f[1], f[2]) if len(f) >= 3 else derived
                old = cands.get(key)
                of = old[0].split() if old else []
                if old is None or (len(f) > 3 and f[3] != '-'
                                   and (len(of) <= 3 or of[3] == '-')):
                    cands[key] = (derived, proof)
            return cands

        primary = [("state", prev), ("claimed", claimed),
                   ("posisi awal", board_occ.START_FEN)]
        # Basis utama dulu (murah); bila gagal (mis. bridge restart saat agen
        # sudah 1–2 ply maju), cari dari riwayat FEN otoritatif yang dipersistenkan.
        # Tanpa riwayat, posisi fisik tak bisa dibuktikan → deadlock resync kosong.
        with self.lock:
            history = list(self.fen_history)
        extra = [("riwayat#%d" % i, h) for i, h in enumerate(history[-HISTORY_MAX:])
                 if h not in (prev, claimed, board_occ.START_FEN)]
        variants = []
        tolerant = False
        cands_by_vs = {}
        for bases in (primary, primary + extra):
            variants = []
            cands_by_vs = {}
            for vs, obs_eff in (("b", obs), ("w", obs[::-1])):
                cands = collect(obs_eff, bases)
                cands_by_vs[vs] = cands
                if len(cands) == 1:
                    variants.append((vs, obs_eff, next(iter(cands.values()))))
            if len(variants) == 1:
                break
        cands = cands_by_vs.get(variants[0][0], {}) if variants else {}
        amb = cands if variants else max(cands_by_vs.values(), key=len)
        if len(amb) > 1:
            # Promosi lawan: okupansi warna tak bisa bedakan q/r/b/n (bentuk
            # bidak tak terlihat). Bila SEMUA kandidat adalah promosi asal->tujuan
            # sama dan hanya beda sufiks q/r/b/n, default ke queen (kasus umum).
            # Bukan tebakan langkah asal/tujuan, hanya jenis promosi.
            promo_q = None
            promo_only = True
            promo_sqs = None
            for _fen_c, _proof_c in amb.values():
                m = re.search(r'\b([a-h][1-8][a-h][1-8])([qrbn])\b', _proof_c)
                if not m:
                    promo_only = False
                    break
                sq = m.group(1)
                if promo_sqs is None:
                    promo_sqs = sq
                elif promo_sqs != sq:
                    promo_only = False
                    break
                if m.group(2) == 'q':
                    promo_q = (_fen_c, _proof_c)
            if promo_only and promo_q and promo_sqs:
                print("[bridge] %s: ambiguitas promosi %s (q/r/b/n) -> default q"
                      % (source, promo_sqs), flush=True)
                # Pilih kandidat queen pada orientasi yang sudah membuktikannya.
                for vs_c, obs_eff_c in (("b", obs), ("w", obs[::-1])):
                    c = cands_by_vs.get(vs_c, {})
                    qkey = next((k for k, v in c.items() if v == promo_q), None)
                    if qkey is not None:
                        variants = [(vs_c, obs_eff_c, promo_q)]
                        cands = {qkey: promo_q}
                        amb = cands
                        break
            else:
                # Okupansi yang sama dibuktikan oleh ≥2 kandidat yang bertentangan
                # (mis. turn 'b' dari state yang diracuni e2e3 vs turn 'w' dari
                # posisi awal + e2e4,g8f6). Jangan menebak: tandai HOLD agar
                # engine loop pause, bukan resync-ditahan selamanya.
                akey = tuple(sorted(amb.keys()))
                now = time.time()
                if akey != self.ambiguous_key:
                    self.ambiguous_key = akey
                    self.ambiguous_since = now
                elif now - self.ambiguous_since > TOLERANT_HOLD_MAX_S and not self.hold:
                    self._set_hold("kandidat FEN ambigu (%d, turn/riwayat bertentangan) "
                                   "pada %s; butuh bukti 64/64 / partai baru"
                                   % (len(amb), amb[next(iter(amb))][0].split()[0]))
        if not variants and self.mismatch_persists(obs) and prev:
            # Highlight skak/last-move dapat meng-corrupt ≤2 petak (lihat
            # fen_tolerant_ok). Tahan FEN otoritatif terakhir (bukan menebak
            # langkah baru dari piksel rusak) dan minta resync baseline agen
            # agar mismatch menetap tidak mengunci giliran CPU.
            tol = []
            for vs, obs_eff in (("b", obs), ("w", obs[::-1])):
                held = tolerant_hold(prev, obs_eff)
                if held:
                    fen_h, bad_h = held
                    proof_h = ("state + highlight-tolerant %d/64 (%s)" %
                               (64 - len(bad_h), ",".join(bad_h)))
                    tol.append((vs, obs_eff, (fen_h, proof_h)))
            if len(tol) == 1:
                vs_t, obs_t, (fen_h, _proof_h) = tol[0]
                bad_h = fen_matches(fen_h, obs_t)[1]
                key = (prev.split()[0] if prev else "", vs_t, tuple(sorted(bad_h)))
                now = time.time()
                if key != self.tolerant_key:
                    self.tolerant_key = key
                    self.tolerant_since = now
                if self.hold:
                    # HOLD belum dilepaskan bukti 64/64 baru: jangan keluarkan
                    # tolerant_hold/FEN basi lagi.
                    return None
                if now - self.tolerant_since > TOLERANT_HOLD_MAX_S:
                    self._set_hold("okupansi toleran %s menetap %.0f dtk pada %s; "
                                   "FEN tak lagi dipaksa (butuh bukti 64/64 / partai baru)"
                                   % (",".join(bad_h), now - self.tolerant_since, fen_h))
                    return None
                variants = tol
                tolerant = True
        if len(variants) == 1:
            vs, obs_eff, (fen, proof) = variants[0]
            self.mismatch_streak = 0
            # Bukti dihitung dari okupansi fisik, BUKAN dari teks `proof`:
            # `unique_transition` (mis. `[state + e1g1]`) juga cocok 64/64
            # penuh, sedangkan 63/64 + 1 warna-flip / highlight-tolerant tidak.
            # Mengira `proof` tanpa "(64/64)" sebagai tak terbukti menahan
            # engine loop 25–33 dtk sampai STALL/resync-gate memulihkannya.
            exact_match = (fen_matches(fen, obs_eff)[0] == 64)
            with self.lock:
                self.state_proven = (not tolerant) and exact_match
                self.last_progress_ts = time.time()
                self.stalled = False
            if not tolerant:
                self._clear_hold()
            with self.lock:
                old_side = self.state.get("side")
                self.state["viewSide"] = vs
                # Sisi agen/Stockfish = sisi pemain (warna di baris bawah iQOO).
                self.state["side"] = vs
                arena = self.arena
            if old_side != vs and arena is not None:
                try:
                    # Kirim calibrate (bukan sekadar side): whiteBottom di agen
                    # hanya berubah lewat orientasi otoritatif STB, sehingga
                    # gestur tidak pernah memakai koordinat orientasi lama.
                    send_text(arena, calibrate_msg(fen, vs, vs))
                    with self.lock:
                        self.calibrate_sent_socket = arena
                        self.calibrate_pending_socket = None
                    print("[bridge] -> calibrate orientasi (%s bawah): %s"
                          % ("Putih" if vs == 'w' else "Hitam", fen), flush=True)
                except Exception:
                    pass
            if self.last_play_placement and fen.split()[0] != self.last_play_placement:
                # Langkah agen sudah mendarat (atau posisi berubah): bestmove
                # lama tak perlu di-replay lagi pada hello berikutnya.
                self.last_play_placement = None
            self._remember_fen(fen)
            if old_side != vs and arena is not None:
                self._save_state()
            print("[bridge] %s: FEN otoritatif [%s, %s bawah] -> %s"
                  % (source, proof, "Putih" if vs == 'w' else "Hitam", fen), flush=True)
            if tolerant and arena is not None and time.time() - getattr(
                    self, "last_tolerant_resync_ts", 0) > 10:
                self.last_tolerant_resync_ts = time.time()
                try:
                    send_text(arena, {"type": "resync", "fen": fen, "side": vs})
                    print("[bridge] -> resync highlight-tolerant: %s" % fen, flush=True)
                except Exception:
                    pass
            return fen
        det = None
        for tag, f in (("state", prev), ("claimed", claimed)):
            if f:
                n, bad = fen_matches(f, obs)
                if bad and n < 64:
                    if det is None:
                        det = fresh_detail(self)
                    bad_str = ", ".join(board_occ.diff_detail(f, obs, det)[:6])
                else:
                    bad_str = ", ".join(bad[:6])
                print("[bridge] %s: %s %d/64%s: %s"
                      % (source, tag, n,
                         (" beda " + bad_str) if bad else "", f),
                      flush=True)
        print("[bridge] %s: %d kandidat FEN (ambigu/tak ada bukti unik); "
              "minta FEN otoritatif" % (source, len(cands)), flush=True)
        return None

    def self_heal_calibration(self, reason):
        """Perbaiki otomatis FEN + quad bila agen melaporkan kalibrasi gagal."""
        with self.lock:
            arena = self.arena
        if arena is None:
            return
        obs = fresh_occupancy(self)
        derived = self.authoritative_fen(None, "self-heal:" + reason, obs=obs)
        if not derived:
            # Frame animasi (mis. bidak meluncur → 62/64) bukan desync: jangan
            # kirim resync/calibrate yang memicu loop & memperlambat giliran.
            if not self.mismatch_persists(obs):
                print("[bridge] self-heal: mismatch transien (animasi), tunggu frame berikutnya",
                      flush=True)
                return
            print("[bridge] self-heal: mismatch menetap, minta resync", flush=True)
            self.request_resync()
            return
        with self.lock:
            changed = derived != self.state.get("fen")
            self.state["fen"] = derived
            self._save_state()
            side = self.state.get("side")
            now = time.time()
            due = changed or (now - getattr(self, "last_self_heal_ts", 0) >= 1.5)
            if due:
                self.last_self_heal_ts = now
        # Frame sudah 64/64 cocok dengan state: status "FEN tidak cocok" itu
        # basi/transien (animasi rokade/kalibrasi). Jangan kirim resync apalagi
        # calibrate — calibrate memicu auto-kalibrasi ulang ~14 dtk di agen.
        if not changed:
            return
        print("[bridge] self-heal: FEN state basi diganti ->", derived, flush=True)
        # FEN baru sudah terbukti 64/64 → kalibrasi quad VALID. Kirim resync
        # murah saja; calibrate di sini memicu auto-kalibrasi ~14 dtk di agen
        # pada SETIAP langkah normal (sumber reconnect & play retry 18–20 dtk).
        if due:
            self.request_resync()

    def handle_json(self, sock, role, obj):
        typ = obj.get("type", "")
        if typ == "hello":
            r = obj.get("role", role)
            with self.lock:
                if r == "engine":
                    self.engine_peer = sock
                else:
                    self.arena = sock
            resync_fen = None
            old_view = self.state.get("viewSide")
            if r != "engine":
                cal = obj.get("calibrated")
                is_cal = cal is True or (isinstance(cal, str) and cal.lower() == "true")
                with self.lock:
                    old_view = self.state.get("viewSide")
                    # Sisi agen adalah konfigurasi otoritatif STB (POST /side / setup).
                    if not self.state.get("side") and obj.get("side") in ("w", "b"):
                        self.state["side"] = obj["side"]
                    # viewSide TIDAK pernah diambil dari klaim hello (bisa basi dari
                    # SharedPreferences): satu-satunya bukti orientasi adalah frame
                    # fisik 64/64 di authoritative_fen / POST /fen.
            if r != "engine" and obj.get("fen"):
                claimed_hello = obj["fen"]
                with self.lock:
                    state_hello = self.state.get("fen")
                adopted = self.authoritative_fen(claimed_hello, "hello")
                # Agen baru Start (auto-kalibrasi) bisa mengirim hello FEN awal
                # sementara frame STB masih menampilkan papan partai sebelumnya
                # (22:45:51: claimed & state sama-sama posisi awal, tapi frame
                # membuktikan `state + b2b3` usang → Stockfish membuang e7e5).
                # Bila claimed & state sepakat dan frame cuma membuktikan tepat
                # 1 langkah legal dari baseline bersama, pertahankan baseline,
                # jangan dorong FEN basi ke iQOO/Mi17; minta snapshot baru.
                def _key(f):
                    p = (f or "").split()
                    return tuple(p[:3]) if len(p) >= 3 else None
                if (adopted and _key(claimed_hello) == _key(state_hello)
                        and _key(adopted) != _key(state_hello)):
                    one_ply = False
                    try:
                        b = chess.Board(state_hello)
                        target = adopted.split()[0]
                        for m in b.legal_moves:
                            b.push(m)
                            if b.board_fen() == target:
                                one_ply = True
                                b.pop()
                                break
                            b.pop()
                    except ValueError:
                        pass
                    if one_ply:
                        print("[bridge] hello: FEN 1-ply %s ditahan (claimed & state "
                              "sepakat %s; frame kemungkinan basi), minta snapshot"
                              % (adopted.split()[0], claimed_hello.split()[0]),
                              flush=True)
                        adopted = claimed_hello
                        try:
                            send_text(sock, {"type": "snapshot"})
                        except Exception:
                            pass
                if adopted:
                    with self.lock:
                        changed = adopted != self.state.get("fen")
                        self.state["fen"] = adopted
                        self._save_state()
                        old_view = self.state.get("viewSide")
                    if changed:
                        print("[bridge] FEN state diperbarui dari bukti fisik:",
                              adopted, flush=True)
                    resync_fen = adopted
            if r != "engine" and self.state.get("viewSide") and self.state["viewSide"] != old_view:
                print("[bridge] orientasi papan iQOO (dari bukti fisik):",
                      "Putih bawah" if self.state["viewSide"] == "w" else "Hitam bawah",
                      flush=True)
            if resync_fen:
                msg = {"type": "resync", "fen": resync_fen}
                if self.state.get("side") in ("w", "b"):
                    msg["side"] = self.state["side"]
                send_text(sock, msg)
                print("[bridge] -> resync saat hello:", resync_fen, flush=True)
            # Jangan paksakan sisi lama bila hello gagal membuktikan FEN baru
            # (mis. pengguna baru membalik orientasi ke Putih bawah): nanti
            # authoritative_fen / auto-kalibrasi yang menetapkan sisi dari
            # bukti okupansi 64/64.
            if resync_fen and r != "engine" and self.state.get("side") in ("w", "b") \
                    and self.state["side"] != obj.get("side"):
                send_text(sock, {"type": "side", "side": self.state["side"]})
                print("[bridge] -> side saat hello:", self.state["side"], flush=True)
            # Agen belum terkalibrasi, menyimpan quad lama/meleset, ATAU
            # whiteBottom-nya berbeda dari orientasi otoritatif STB → kirim
            # quad + FEN + viewSide HANYA bila FEN state dibuktikan 64/64 oleh
            # frame fisik (kasus 09:16: calibrate FEN basi dari disk mengunci
            # orientasi Hitam bawah & memicu h8g8 ilegal di Mi 17).
            uncalibrated = not is_cal
            stale_quad = not quad_is_authoritative(obj.get("quad", ""))
            auth_view = self.state.get("viewSide")
            stale_orient = (r != "engine" and auth_view in ("w", "b")
                            and obj.get("viewSide") in ("w", "b")
                            and obj.get("viewSide") != auth_view)
            # Koneksi baru TIDAK selalu butuh calibrate: bila agen sudah
            # terkalibrasi, quad & orientasi otoritatif, dan FEN state
            # dibuktikan 64/64 oleh frame fisik, kirim resync saja. Calibrate
            # memicu auto-kalibrasi ~14 dtk di agen → frame basi & langkah
            # lawan tertinggal (kasus b2b3 22:42:20).
            fen_proven = False
            if self.state.get("fen"):
                obs_h = fresh_occupancy(self)
                if obs_h is not None:
                    fen_proven = fen_matches(
                        self.state["fen"],
                        obs_aligned(self.state["fen"], obs_h, self.state.get("viewSide"))
                    )[0] == 64
            with self.lock:
                self.state_proven = fen_proven
                self.last_progress_ts = time.time()
                self.stalled = False
            first_for_sock = (r != "engine" and sock is not self.calibrate_sent_socket
                              and not (is_cal and not stale_quad and not stale_orient
                                       and fen_proven))
            need_cal = (r != "engine" and self.state.get("fen")
                        and (first_for_sock or uncalibrated or stale_quad or stale_orient))
            if need_cal and fen_proven:
                send_text(sock, calibrate_msg(
                    self.state["fen"], self.state.get("side"), auth_view))
                with self.lock:
                    self.calibrate_sent_socket = sock
                    self.calibrate_pending_socket = None
                reason = ("koneksi baru" if first_for_sock else
                          ("orientasi agen basi" if stale_orient else
                           ("belum kalibrasi" if uncalibrated else "quad lama diganti")))
                print("[bridge] -> calibrate (%s) saat hello: %s"
                      % (reason, self.state["fen"]), flush=True)
            elif need_cal and not fen_proven:
                with self.lock:
                    self.calibrate_pending_socket = sock
                print("[bridge] calibrate saat hello ditahan: FEN state belum 64/64 "
                      "dibuktikan frame fisik", flush=True)
            # Agen baru saja (re)connect setelah close: bila bestmove terakhir
            # belum mendarat di iQOO (FEN 64/64 masih posisi sebelum play),
            # kirim ulang sekali saat hello. Tanpa ini last_play tersimpan di
            # bridge sementara engine loop sudah STOP → deadlock tak ada aksi.
            # Replay HANYA pada reconnect transien dari agen yang sudah
            # terkalibrasi, quad/orientasi otoritatif & frame 64/64 terbukti.
            # Agen yang baru Start (auto-kalibrasi, is_cal=False) jangan
            # pernah menggerakkan papan sebelum setup Mi 17 selesai
            # (kasus 02:22:07: replay d2d4 saat Checkmate dibuka ulang).
            replay_ready = (r != "engine" and not first_for_sock
                            and not uncalibrated and not stale_quad
                            and not stale_orient and self.engine_peer is not None
                            and not self.queued_play)
            if (replay_ready and resync_fen and not self.replay_sent
                    and self.last_play_placement
                    and time.time() - getattr(self, "last_play_ts", 0) < 20
                    and resync_fen.split()[0] == self.last_play_placement):
                uci = self.state.get("last_play")
                if uci:
                    try:
                        # Replay HANYA bila papan fisik benar-benar masih di
                        # posisi sebelum play (64/64). Kalau belum (animasi /
                        # frame basi setelah reconnect), mengirim play menghasilkan
                        # 62/64 e7:./B e5:B/. → self-heal + kalibrasi ulang
                        # (kasus 01:48:02 e7e5 pada papan masih e2e4).
                        obs_replay = fresh_occupancy(self)
                        if (chess.Move.from_uci(uci) in chess.Board(resync_fen).legal_moves
                                and obs_replay is not None
                                and fen_matches(
                                    resync_fen,
                                    obs_aligned(resync_fen, obs_replay, self.state.get("viewSide"))
                                )[0] == 64):
                            self.replay_sent = True
                            send_text(sock, {"type": "play", "uci": uci})
                            print("[bridge] -> replay play", uci,
                                  "(bestmove sebelum agen close)", flush=True)
                        else:
                            print("[bridge] replay play", uci,
                                  "ditahan: papan fisik belum 64/64 sesuai FEN state",
                                  flush=True)
                    except ValueError:
                        pass
            # Mode --external (deployment aktif): engine_peer selalu None sehingga
            # jalur replay lama di atas tak pernah jalan. Antrean queued_play
            # diputar ulang HANYA bila frame fisik 64/64 membuktikan posisi
            # SEBELUM play itu (gestur benar-benar belum mendarat) dan uci legal.
            if r != "engine" and self.queued_play and fen_proven:
                q_uci, q_place, q_ts = self.queued_play
                proof_fen = resync_fen or self.state.get("fen")
                if time.time() - q_ts >= 60:
                    self.queued_play = None
                elif (proof_fen and q_place
                      and proof_fen.split()[0] == q_place):
                    legal = False
                    try:
                        legal = chess.Move.from_uci(q_uci) in chess.Board(proof_fen).legal_moves
                    except ValueError:
                        pass
                    if legal:
                        send_text(sock, {"type": "play", "uci": q_uci})
                        with self.lock:
                            self.queued_play = None
                            self.pending_play_uci = q_uci
                            self.pending_play_ts = time.time()
                            self.pending_play_fen = self._expected_after_play(q_uci)
                            self.play_confirmed_uci = None
                        print("[bridge] -> replay queued play", q_uci,
                              "(agen reconnect, FEN 64/64 sebelum play)", flush=True)
                    else:
                        self.queued_play = None
            side = self.state.get("side")
            if obj.get("fen") and side in ("w", "b"):
                print("[bridge] agen sebagai", "putih" if side == "w" else "hitam",
                      "; FEN awal:", obj["fen"], flush=True)
            print("[bridge] hello role=", r, "from", sock.getpeername(), flush=True)
        elif typ == "opponent_move":
            uci = obj.get("uci")
            claimed_opp = obj.get("fen")
            if not self.wait_frame_seq(obj.get("seq")):
                print("[bridge] lawan", uci,
                      "frame seq", obj.get("seq"), "belum tiba; verifikasi frame terakhir",
                      flush=True)
            with self.lock:
                prev = self.state.get("fen")
            # Agen hanya memancarkan opponent_move setelah okupansi deterministik
            # 64/64 dari screenshot-nya. Cache last_frame.jpg di STB bisa tertinggal
            # 1 frame (auto-kalibrasi / awal partai), sehingga authoritative_fen
            # memilih `state (64/64)` = posisi SEBELUM langkah dan langkah lawan
            # hilang (kasus b2b3 22:42:20, e2e4 22:51:21). Bila klaim agen tepat
            # = prev + uci yang legal, terima klaim 64/64 itu (bukan tebakan dari
            # uci); kalau tidak, minta frame baru & terima hanya bila membuktikan
            # prev + uci.
            expected = None
            if prev and uci:
                try:
                    board = chess.Board(prev)
                    move = chess.Move.from_uci(uci)
                    if move in board.legal_moves:
                        board.push(move)
                        expected = board.fen()
                except ValueError:
                    expected = None
            fen = self.authoritative_fen(claimed_opp, "opponent_move")
            if fen and expected and fen.split()[0] != expected.split()[0]:
                # Frame fisik membuktikan langkah LAIN dari klaim agen (kasus
                # 01:55:51: klaim c2c3, fisik c2c4). Uci klaim DILARANG masuk
                # state; adopsi bukti fisik + uci asli bila transisi unik.
                real_uci = None
                try:
                    b_prev = chess.Board(prev)
                    for m in b_prev.legal_moves:
                        b_prev.push(m)
                        if b_prev.board_fen() == fen.split()[0]:
                            real_uci = m.uci()
                            b_prev.pop()
                            break
                        b_prev.pop()
                except ValueError:
                    pass
                if real_uci:
                    print("[bridge] lawan", uci,
                          "DITOLAK: frame fisik membuktikan",
                          real_uci, fen.split()[0], flush=True)
                    with self.lock:
                        self.state["last_opponent"] = real_uci
                        self.state["fen"] = fen
                        self._save_state()
                    print("[bridge] lawan (bukti fisik):", real_uci,
                          "fen:", fen, flush=True)
                    self.play_for(fen, "opponent_move:frame")
                    return
                # Kasus d3e4: klaim agen = prev+uci (legal) tapi frame fisik STB
                # masih membuktikan posisi prev (cache/race 1 frame). Jangan tolak
                # keras; recheck frame baru terbatas sebelum menyerah.
                if prev and fen.split()[0] == prev.split()[0]:
                    print("[bridge] lawan", uci,
                          "frame fisik masih posisi sebelum langkah; recheck frame baru",
                          flush=True)
                    for _ in range(2):
                        obs2 = fresh_occupancy(self, timeout=0.8, force_new=True)
                        recheck = (self.authoritative_fen(None, "opponent_move:frame-baru",
                                                          obs=obs2)
                                   if obs2 is not None else None)
                        if not recheck:
                            continue
                        if expected and recheck.split()[0] == expected.split()[0]:
                            fen = recheck
                            print("[bridge] lawan", uci,
                                  "dibuktikan frame fisik baru", fen.split()[0], flush=True)
                            break
                        if recheck.split()[0] != prev.split()[0]:
                            fen = recheck
                            # posisi lain yang nyata: coba petakan ke uci legal.
                            real_uci2 = None
                            try:
                                b_prev2 = chess.Board(prev)
                                for m in b_prev2.legal_moves:
                                    b_prev2.push(m)
                                    if b_prev2.board_fen() == fen.split()[0]:
                                        real_uci2 = m.uci(); b_prev2.pop(); break
                                    b_prev2.pop()
                            except ValueError:
                                pass
                            if real_uci2:
                                print("[bridge] lawan", uci,
                                      "frame fisik membuktikan langkah lain", real_uci2,
                                      "(bukan klaim", (uci or "") + ")", fen.split()[0],
                                      flush=True)
                                with self.lock:
                                    self.state["last_opponent"] = real_uci2
                                    self.state["fen"] = fen
                                    self._save_state()
                                print("[bridge] lawan (bukti fisik):", real_uci2,
                                      "fen:", fen, flush=True)
                                self.play_for(fen, "opponent_move:frame")
                                return
                            print("[bridge] lawan", uci,
                                  "DITOLAK: frame fisik membuktikan posisi lain",
                                  fen.split()[0], flush=True)
                            return
                    if fen.split()[0] == prev.split()[0]:
                        print("[bridge] lawan", uci,
                              "DITOLAK: frame fisik masih posisi sebelum langkah (bukan bukti stabil)",
                              flush=True)
                        return
                else:
                    print("[bridge] lawan", uci,
                          "DITOLAK: frame fisik membuktikan",
                          "posisi lain", fen.split()[0], flush=True)
                    return
            if expected and (not fen or fen.split()[0] == prev.split()[0]):
                # Frame STB masih membuktikan posisi SEBELUM langkah (cache basi).
                # Klaim agen 64/64 TIDAK boleh menimpa bukti fisik: kasus
                # 01:55:51 c2c3 diterima dari klaim padahal papan fisik sudah
                # c2c4 → g8f6 & e7e6 dua play in-flight → agen putus. Wajib
                # frame fisik baru yang membuktikan prev + uci.
                obs2 = fresh_occupancy(self, timeout=0.7)
                recheck = (self.authoritative_fen(None, "opponent_move:frame-baru",
                                                  obs=obs2)
                           if obs2 is not None else None)
                if recheck and recheck.split()[0] == expected.split()[0]:
                    fen = recheck
                    print("[bridge] lawan", uci,
                          "dibuktikan frame fisik baru", fen.split()[0], flush=True)
                else:
                    print("[bridge] lawan", uci,
                          "DITOLAK (frame belum membuktikan langkah; FEN ditahan)",
                          flush=True)
                    return
            if not fen:
                if self.mismatch_persists(fresh_occupancy(self)):
                    print("[bridge] lawan", uci, "DITOLAK (mismatch menetap); minta resync", flush=True)
                    self.request_resync(sock)
                else:
                    print("[bridge] lawan", uci, "DITOLAK (frame transien), tunggu frame berikutnya",
                          flush=True)
                return
            with self.lock:
                self.state["last_opponent"] = uci
                self.state["fen"] = fen
                self._save_state()
            print("[bridge] lawan:", uci, "conf", obj.get("confidence"), "fen:", fen,
                  "(okupansi settling)", flush=True)
            self.play_for(fen, "opponent_move")
        elif typ == "desync":
            now = time.time()
            uci_seen = obj.get("observed") or ""
            with self.lock:
                fen = self.state["fen"] or ""
                if now - getattr(self, "last_resync_ts", 0) < 2 and fen == getattr(self, "last_resync_fen", None):
                    return
                self.last_resync_ts = now
                self.last_resync_fen = fen
                if uci_seen and uci_seen == self.desync_uci \
                        and 0 < now - self.desync_ts <= DESYNC_WINDOW_S:
                    self.desync_count += 1
                else:
                    self.desync_uci = uci_seen
                    self.desync_ts = now
                    self.desync_count = 1
                self.desync_ts = now
                if self.desync_count >= DESYNC_RETRY_LIMIT and not self.hold:
                    self._set_hold("gestur %s gagal %d kali pada posisi yang sama (%s); "
                                   "hentikan resync/retry, tunggu bukti 64/64 atau partai baru"
                                   % (uci_seen.upper(), self.desync_count, fen))
            print("[bridge] DESYNC dari agen: observed=", uci_seen, flush=True)
            # Lewati request_resync() (bukan resync buta): gate 64/64 + HOLD
            # mencegah mengirim FEN basi ke agen saat bidak benar-benar hilang.
            self.request_resync(sock)
        elif typ == "bestmove" and sock is self.engine_peer:
            uci = obj.get("uci")
            if uci:
                self.send_play(uci, obj.get("fen"), "engine_peer")
        elif typ == "get_fen":
            fen = self.state["fen"] or ""
            claimed = obj.get("fen")
            if claimed and claimed == fen:
                pass  # sudah sinkron; balasan "fen" hanya menambah race
            elif fen:
                # Kirim resync (bukan fen pasif) agar agen v1.0.45 menerima
                # FEN otoritatif, sementara agen lama tetap memprosesnya.
                # Tetap lewat gerbang 64/64 + HOLD di request_resync().
                self.request_resync(sock)
                if not self.hold and self.state.get("side") in ("w", "b"):
                    send_text(sock, {"type": "side", "side": self.state["side"]})
            else:
                send_text(sock, {"type": "fen", "fen": ""})
        elif typ in ("played", "status", "error"):
            if typ == "played":
                if not self.wait_frame_seq(obj.get("seq")):
                    print("[bridge] played", obj.get("uci"),
                          "frame seq", obj.get("seq"), "belum tiba; verifikasi frame terakhir",
                          flush=True)
                fen = self.authoritative_fen(obj.get("fen"), "played")
                if fen:
                    with self.lock:
                        self.state["fen"] = fen
                        self._save_state()
                    if obj.get("uci") == self.pending_play_uci:
                        self.play_confirmed_uci = obj["uci"]
                        self.pending_play_uci = None
                        self.pending_play_fen = None
                elif self.mismatch_persists(fresh_occupancy(self)):
                    self.request_resync(sock)
            msg = obj.get("message") or ""
            phone_t = obj.get("t")
            stamp = (" phone_t=%s" % phone_t) if phone_t else ""
            print("[bridge]", typ, obj.get("uci") or msg, stamp, flush=True)
            if typ == "status" and ("FEN tidak cocok" in msg
                                    or "Okupansi papan tak cocok" in msg
                                    or "Verifikasi tak cocok" in msg):
                self.self_heal_calibration(msg[:60])
        else:
            print("[bridge] pesan:", obj, flush=True)


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        try:
            head = b""
            while b"\r\n\r\n" not in head:
                part = sock.recv(4096)
                if not part:
                    return
                head += part
                if len(head) > 65536:
                    return
            head, extra = head.split(b"\r\n\r\n", 1)
            lines = head.decode("latin1").split("\r\n")
            req = lines[0]
            headers = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
            if req.startswith("GET / HTTP"):
                body = json.dumps({"ok": True, "service": "chess-board-agent-bridge"}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
                return
            if req.startswith("GET /state HTTP"):
                self.server.bridge.check_stall()
                with self.server.bridge.lock:
                    snap = dict(self.server.bridge.state)
                    snap["agent"] = self.server.bridge.arena is not None
                    snap["fen_proven"] = self.server.bridge.state_proven
                    snap["stalled"] = self.server.bridge.stalled
                    if self.server.bridge.hold:
                        snap["hold"] = True
                        snap["hold_reason"] = self.server.bridge.hold_reason
                body = json.dumps(snap).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
                return
            if req.startswith("POST /frame HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    chunk = recv_exact(sock, length - len(body))
                    if not chunk: break
                    body += chunk
                try:
                    with open(FRAME_PATH, "wb") as f:
                        f.write(body[:length])
                    seq_hdr = headers.get("x-frame-seq")
                    if seq_hdr is not None:
                        try:
                            with self.server.bridge.lock:
                                self.server.bridge.frame_seq = int(seq_hdr)
                        except ValueError:
                            pass
                    print("[bridge] frame disimpan:", len(body[:length]), "byte seq=",
                          seq_hdr, flush=True)
                    # Segarkan state_proven dari frame yang baru disimpan tanpa
                    # meminta snapshot (frame ini sudah segar → cache instan).
                    obs = fresh_occupancy(self.server.bridge)
                    fen = self.server.bridge.state.get("fen")
                    if obs is not None and fen:
                        with self.server.bridge.lock:
                            self.server.bridge.state_proven = (
                                fen_matches(fen, obs)[0] == 64
                                or fen_matches(fen, obs[::-1])[0] == 64)
                except Exception as e:
                    print("[bridge] gagal simpan frame:", e, flush=True)
                resp = b'{"ok":true}'
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /play HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    body += recv_exact(sock, length - len(body))
                obj = json.loads(body.decode("utf-8") or "{}")
                uci = obj.get("uci")
                sent = False
                held = False
                if uci and self.server.bridge.calibration_pending():
                    # Agen menunggu calibrate dari request_resync() setelah FEN
                    # terbukti 64/64; play lebih dulu ditolak "not calibrated"
                    # dan engine loop membakar 3 retry lalu STOP.
                    held = True
                    print("[bridge] play", uci,
                          "DITAHAN: kalibrasi agen belum terkirim", flush=True)
                if uci and not held:
                    # FEN dari caller eksternal (mis. WebView Mi 17) TIDAK boleh
                    # menimpa state otoritatif iQOO; satu-satunya pembaruan FEN
                    # lewat bukti okupansi fisik 64/64.
                    before = self.server.bridge.pending_play_uci
                    sent = bool(self.server.bridge.send_play(uci, None, "http"))
                    held = bool(uci == before and not sent)
                resp = json.dumps({"ok": sent, "held": held}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /side HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    body += recv_exact(sock, length - len(body))
                obj = json.loads(body.decode("utf-8") or "{}")
                b = self.server.bridge
                side = obj.get("side")
                ok = side in ("w", "b")
                with b.lock:
                    arena = b.arena
                    if ok:
                        b.state["side"] = side
                        # Reset side/start-stop manual: buang play in-flight lama.
                        b.pending_play_uci = None
                        b.pending_play_ts = 0.0
                        b.pending_play_fen = None
                        b.play_confirmed_uci = None
                        b.last_play_placement = None
                        b.last_play_ts = 0
                        b.replay_sent = False
                        b.queued_play = None
                if ok and arena is not None:
                    try:
                        # viewSide = orientasi otoritatif terakhir (bukti fisik
                        # 64/64); bila belum ada, samakan dengan sisi baru.
                        msg = {"type": "side", "side": side,
                               "viewSide": b.state.get("viewSide") or side}
                        send_text(arena, msg)
                        print("[bridge] -> side", side,
                              "viewSide", msg["viewSide"], flush=True)
                    except Exception:
                        pass
                resp = json.dumps({"ok": ok}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /calibrate HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    body += recv_exact(sock, length - len(body))
                obj = json.loads(body.decode("utf-8") or "{}")
                b = self.server.bridge
                with b.lock:
                    arena = b.arena
                sent = False
                side = obj.get("side") or b.state.get("side")
                if side in ("w", "b"):
                    b.state["side"] = side
                fen_req = obj.get("fen")
                if fen_req:
                    # FEN dari caller tetap wajib dibuktikan 64/64 oleh frame fisik.
                    fen_req = b.authoritative_fen(fen_req, "POST /calibrate")
                fen = fen_req or b.state.get("fen")
                if arena is not None and fen:
                    msg = calibrate_msg(fen, side, b.state.get("viewSide"))
                    try:
                        send_text(arena, msg)
                        sent = True
                        with b.lock:
                            b.calibrate_sent_socket = arena
                            b.calibrate_pending_socket = None
                    except Exception:
                        pass
                resp = json.dumps({"ok": sent}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /snapshot HTTP"):
                b = self.server.bridge
                with b.lock:
                    arena = b.arena
                sent = False
                if arena is not None:
                    try:
                        send_text(arena, {"type": "snapshot"})
                        sent = True
                    except Exception:
                        pass
                resp = json.dumps({"ok": sent}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /diag HTTP"):
                # Minta laporan diagnostik lengkap dari agen (tanpa install ulang APK).
                b = self.server.bridge
                with b.lock:
                    arena = b.arena
                sent = False
                if arena is not None:
                    try:
                        send_text(arena, {"type": "diag"})
                        sent = True
                    except Exception:
                        pass
                resp = json.dumps({"ok": sent}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if req.startswith("POST /fen HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    body += recv_exact(sock, length - len(body))
                obj = json.loads(body.decode("utf-8") or "{}")
                fen = obj.get("fen", "")
                b = self.server.bridge
                occ_match, bad, obs = None, [], None
                if fen and not obj.get("force"):
                    obs = fresh_occupancy(b)
                    if obs is None:
                        resp = json.dumps({"ok": False, "error": "frame iQOO tak tersedia"}).encode()
                        sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                     + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                        return
                    occ_match, bad = fen_matches(
                        fen, obs_aligned(fen, obs, b.state.get("viewSide")))
                    # Tidak ada toleransi: 63/64 = satu bidak hantu = ditolak.
                    if occ_match != 64:
                        print("[bridge] FEN DITOLAK: okupansi", occ_match,
                              "/64", bad[:6], "->", fen, flush=True)
                        resp = json.dumps({"ok": False, "match": occ_match,
                                           "diff": bad,
                                           "error": "FEN tak cocok 64/64 dengan papan iQOO"}).encode()
                        sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                     + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                        return
                with b.lock:
                    b.state["fen"] = fen
                    b.state_proven = (occ_match == 64)
                    b.queued_play = None
                    vs = board_occ.orientation_from_obs(obs, fen) if obs else None
                    if vs:
                        b.state["viewSide"] = vs
                        b.state["side"] = vs
                    b._save_state()
                if occ_match is not None:
                    print("[bridge] FEN diterima (okupansi 64/64):", fen, flush=True)
                if obj.get("force"):
                    print("[bridge] PERINGATAN: POST /fen force=true melewati gerbang 64/64",
                          flush=True)
                if fen:
                    b.request_resync()
                resp = json.dumps({"ok": bool(fen), "match": occ_match}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if "upgrade" not in headers or headers.get("upgrade", "").lower() != "websocket":
                sock.sendall(b"HTTP/1.1 400 Bad Request\r\n\r\n")
                return
            # Keepalive WS: timeout 5 dtk tanpa trafik memutus koneksi saat papan
            # diam → agen reconnect → hello → resync/auto-kalibrasi. OkHttp agen
            # sudah mengirim ping tiap 10 dtk; bridge membalas dengan pong, jadi
            # tak perlu mengirim ping sendiri (menghindari race/frame tak terduga).
            sock.settimeout(2)
            key = headers.get("sec-websocket-key", "")
            accept = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
            sock.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                         b"Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept.encode() + b"\r\n\r\n")

            role = "engine" if "role=engine" in req else "arena"
            with self.server.bridge.lock:
                self.server.bridge.state["clients"] += 1
            last_rx = time.time()
            try:
                while True:
                    try:
                        opcode, payload = recv_frame(sock)
                    except socket.timeout:
                        if time.time() - last_rx > 90:
                            break
                        continue
                    last_rx = time.time()
                    if opcode == 0x8:  # close
                        send_frame(sock, 0x8, payload[:2])
                        break
                    if opcode == 0x9:  # ping
                        send_frame(sock, 0xA, payload)
                        continue
                    if opcode == 0xA:  # pong
                        continue
                    if opcode != 0x1:
                        continue
                    try:
                        obj = json.loads(payload.decode("utf-8"))
                    except Exception:
                        continue
                    try:
                        self.server.bridge.handle_json(sock, role, obj)
                    except Exception as e:
                        # Satu pesan/bug aplikasi tak boleh memutus WS arena dan
                        # memicu reconnect storm yang memakan jam catur (09:13–09:15:
                        # 53 traceback → 2m17dtk crash-loop saat Putih berjalan).
                        print("[bridge] exception handle_json (%s): %s"
                              % (obj.get("type", "?"), e), flush=True)
                        traceback.print_exc()
            finally:
                with self.server.bridge.lock:
                    b = self.server.bridge
                    b.state["clients"] -= 1
                    if b.arena is sock:
                        b.arena = None
                        # Bersihkan play in-flight saat agen putus/start-stop agar retry
                        # lama tidak mengunci atau bocor ke sesi/partai berikutnya.
                        b.pending_play_uci = None
                        b.pending_play_ts = 0.0
                        b.pending_play_fen = None
                        b.play_confirmed_uci = None
                        b.last_play_placement = None
                        b.last_play_ts = 0
                        b.replay_sent = False
                        b.calibrate_pending_socket = None
                    if b.engine_peer is sock:
                        b.engine_peer = None
        except (EOFError, OSError, ConnectionResetError):
            pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def stdin_watcher(bridge):
    for line in sys.stdin:
        s = line.strip()
        if s.startswith("play "):
            bridge.send_play(s.split(None, 1)[1].strip(), None, "stdin")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--sf", default=None, help="binary Stockfish lokal di STB (UCI)")
    ap.add_argument("--adb", default=None, help="target ADB Mi 17, mis. 100.102.251.34:45405")
    ap.add_argument("--sf-remote", default="/data/local/tmp/stockfish", help="path SF di Mi 17 saat --adb")
    ap.add_argument("--threads", type=int, default=1, help="Threads UCI (STB: 1 disarankan)")
    ap.add_argument("--hash", type=int, default=32, help="Hash MB UCI (STB: 32-64 disarankan)")
    ap.add_argument("--movetime", type=int, default=2000, help="movetime ms")
    ap.add_argument("--external", action="store_true", help="tanpa engine lokal: tunggu play via HTTP/stdin")
    args = ap.parse_args()

    bridge = Bridge(args)
    srv = Server((args.host, args.port), Handler)
    srv.bridge = bridge
    threading.Thread(target=stdin_watcher, args=(bridge,), daemon=True).start()
    print(f"[bridge] mendengarkan ws://{args.host}:{args.port}/ws", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        if bridge.uci:
            bridge.uci.close()


if __name__ == "__main__":
    main()
