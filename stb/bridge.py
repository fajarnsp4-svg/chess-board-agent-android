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

import board_geom

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
# Quad otoritatif ter-normalisasi (0..1) — satu-satunya sumber kebenaran geometri
# papan iQOO, dipakai baik oleh gerbang FEN STB maupun kalibrasi di APK agen.
QUAD_N_STR = ",".join("%.6f" % v for v in board_geom.QUAD_N)


def calibrate_msg(fen, side):
    msg = {"type": "calibrate", "quad": QUAD_N_STR}
    if fen:
        msg["fen"] = fen
    if side in ("w", "b"):
        msg["side"] = side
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


def send_frame(sock, opcode, data=b""):
    header = bytes([0x80 | opcode])
    n = len(data)
    if n < 126:
        header += bytes([n])
    elif n < 65536:
        header += bytes([126]) + struct.pack("!H", n)
    else:
        header += bytes([127]) + struct.pack("!Q", n)
    sock.sendall(header + data)


def send_text(sock, obj):
    data = obj.encode("utf-8") if isinstance(obj, str) else json.dumps(obj)
    try:
        send_frame(sock, 0x1, data.encode("utf-8"))
    except OSError:
        pass


FRAME_PATH = "/root/opencode/chess-agent/last_frame.jpg"
try:
    import board_occ
except Exception as _e:
    board_occ = None
    print("[bridge] board_occ tak dimuat:", _e, flush=True)


def fresh_occupancy(b, timeout=3.0):
    """Minta frame baru dari agen lalu baca okupansi 64 petak deterministik."""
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
    # JANGAN menolak karena frame lama basi: justru itulah alasan kita perlu
    # meminta frame baru. Penolakan pre-snapshot dulu menciptakan deadlock saat
    # bridge restart (bridge tak kirim snapshot → agen tak upload → tetap basi).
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
        time.sleep(0.05)
    if not fresh:
        print("[bridge] frame baru tak tiba dalam %.1f dtk" % timeout, flush=True)
        return None
    # cv2 diakses lewat board_occ agar modul ini tetap stdlib-only saat startup.
    img = board_occ.cv2.imread(FRAME_PATH)
    if img is None:
        return None
    return board_occ.occupancy(img)


def fen_matches(fen, obs):
    """(jumlah cocok 0..64, daftar petak beda) antara FEN dan okupansi fisik."""
    try:
        e = board_occ.expected(fen)
    except Exception:
        return 0, ["FEN_INVALID"]
    n = sum(a == c for a, c in zip(obs, e))
    return n, board_occ.diff(fen, obs)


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
        self.lock = threading.Lock()
        self.arena = None          # socket APK agen (pemain)
        self.engine_peer = None    # socket opsional peran engine
        self.state = {
            "fen": None, "last_opponent": None, "last_play": None,
            "clients": 0,
            "engine": args.sf or (args.sf_remote if args.adb else None) or "external"
        }
        self.uci = None
        if args.sf or (args.adb and args.sf_remote):
            if args.adb:
                cmd = ["adb", "-s", args.adb, "shell", "su", "-c", args.sf_remote]
            else:
                cmd = [args.sf]
            print("[bridge] starting UCI:", " ".join(cmd), flush=True)
            self.uci = UciEngine(cmd)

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
        else:
            reason = "mode eksternal: kirim POST /play atau ketik 'play <uci>' di stdin"
        if uci:
            self.send_play(uci, fen, source)
        else:
            print("[bridge] engine gagal:", reason, flush=True)
            self.broadcast({"type": "error", "message": reason})

    def send_play(self, uci, fen=None, source="external"):
        # state["fen"] HANYA diubah oleh authoritative_fen / POST /fen yang
        # dibuktikan okupansi fisik 64/64 — bukan oleh balasan engine/HTTP.
        with self.lock:
            self.state["last_play"] = uci
            target = self.arena
        if target is None:
            print("[bridge] belum ada agen arena terhubung; play", uci, "disimpan", flush=True)
            return
        send_text(target, {"type": "play", "uci": uci})
        print("[bridge] -> play", uci, "(from", source + ")", flush=True)

    def broadcast(self, obj):
        with self.lock:
            peers = [p for p in (self.arena, self.engine_peer) if p]
        for p in peers:
            send_text(p, obj)

    def request_resync(self, sock=None):
        with self.lock:
            fen = self.state.get("fen") or ""
            side = self.state.get("side")
            target = sock or self.arena
        if target is None:
            return
        msg = {"type": "resync", "fen": fen}
        if side in ("w", "b"):
            msg["side"] = side
        send_text(target, msg)
        print("[bridge] -> resync:", fen, flush=True)

    def authoritative_fen(self, claimed, source):
        """FEN otoritatif = SATU bukti unik dari frame fisik iQOO 64/64 + legalitas catur.

        Kumpulkan SEMUA kandidat yang dibuktikan oleh frame baru (claimed/state
        yang cocok 64/64, atau tepat satu transisi legal 1/2 ply dari state,
        claimed, maupun posisi awal). Terima HANYA bila tepat satu FEN unik;
        frame basi/ambigu → None (jangan pernah memakai FEN basi/tebakan).
        """
        if board_occ is None:
            return claimed
        obs = fresh_occupancy(self)
        if obs is None:
            print("[bridge] %s: frame baru tak tersedia, FEN ditahan" % source, flush=True)
            return None
        with self.lock:
            prev = self.state.get("fen")
        cands = {}
        for tag, base in (("state", prev), ("claimed", claimed),
                          ("posisi awal", board_occ.START_FEN)):
            if not base:
                continue
            n, bad = fen_matches(base, obs)
            if n == 64:
                cands[base] = tag + " (64/64)"
                continue
            tr = board_occ.unique_transition(base, obs, max_ply=2)
            if tr:
                ucis, derived = tr
                cands[derived] = "%s + %s" % (tag, ",".join(ucis))
        if len(cands) == 1:
            fen, proof = next(iter(cands.items()))
            vs = board_occ.orientation_from_obs(obs, fen)
            if vs:
                with self.lock:
                    self.state["viewSide"] = vs
            print("[bridge] %s: FEN otoritatif [%s, %s bawah] -> %s"
                  % (source, proof, "Putih" if vs == 'w' else "Hitam", fen), flush=True)
            return fen
        for tag, f in (("state", prev), ("claimed", claimed)):
            if f:
                n, bad = fen_matches(f, obs)
                print("[bridge] %s: %s tak cocok (%d/64, %s): %s"
                      % (source, tag, n, ", ".join(bad[:6]), f), flush=True)
        print("[bridge] %s: %d kandidat FEN (ambigu/tak ada bukti unik); "
              "minta FEN otoritatif" % (source, len(cands)), flush=True)
        return None

    def self_heal_calibration(self, reason):
        """Perbaiki otomatis FEN + quad bila agen melaporkan kalibrasi gagal."""
        with self.lock:
            arena = self.arena
        if arena is None:
            return
        derived = self.authoritative_fen(None, "self-heal:" + reason)
        if not derived:
            return
        with self.lock:
            changed = derived != self.state.get("fen")
            self.state["fen"] = derived
            side = self.state.get("side")
            now = time.time()
            due = changed or (now - getattr(self, "last_self_heal_ts", 0) >= 5)
            if due:
                self.last_self_heal_ts = now
        if changed:
            print("[bridge] self-heal: FEN state basi diganti ->", derived, flush=True)
        if due:
            self.request_resync()
            send_text(arena, calibrate_msg(derived, side))
            print("[bridge] -> calibrate (self-heal, quad otoritatif)", flush=True)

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
                adopted = self.authoritative_fen(obj["fen"], "hello")
                if adopted:
                    with self.lock:
                        changed = adopted != self.state.get("fen")
                        self.state["fen"] = adopted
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
            if r != "engine" and self.state.get("side") in ("w", "b") \
                    and self.state["side"] != obj.get("side"):
                send_text(sock, {"type": "side", "side": self.state["side"]})
                print("[bridge] -> side saat hello:", self.state["side"], flush=True)
            # Agen belum terkalibrasi ATAU menyimpan quad lama/meleset dari versi
            # sebelumnya → kirim quad + FEN otoritatif (satu sumber kebenaran).
            uncalibrated = not is_cal
            stale_quad = not quad_is_authoritative(obj.get("quad", ""))
            if r != "engine" and (uncalibrated or stale_quad) and self.state.get("fen"):
                send_text(sock, calibrate_msg(self.state["fen"], self.state.get("side")))
                print("[bridge] -> calibrate (quad otoritatif) saat hello: %s"
                      % ("belum kalibrasi" if uncalibrated else "quad lama diganti"), flush=True)
            side = self.state.get("side")
            if obj.get("fen") and side in ("w", "b"):
                print("[bridge] agen sebagai", "putih" if side == "w" else "hitam",
                      "; FEN awal:", obj["fen"], flush=True)
            print("[bridge] hello role=", r, "from", sock.getpeername(), flush=True)
        elif typ == "opponent_move":
            uci = obj.get("uci")
            fen = self.authoritative_fen(obj.get("fen"), "opponent_move")
            if not fen:
                print("[bridge] lawan", uci, "DITOLAK (tak ada bukti 64/64); minta resync", flush=True)
                self.request_resync(sock)
                return
            with self.lock:
                self.state["last_opponent"] = uci
                self.state["fen"] = fen
            print("[bridge] lawan:", uci, "conf", obj.get("confidence"), "fen:", fen, flush=True)
            self.play_for(fen, "opponent_move")
        elif typ == "desync":
            now = time.time()
            with self.lock:
                fen = self.state["fen"] or ""
                if now - getattr(self, "last_resync_ts", 0) < 8 and fen == getattr(self, "last_resync_fen", None):
                    return
                self.last_resync_ts = now
                self.last_resync_fen = fen
            print("[bridge] DESYNC dari agen: observed=", obj.get("observed"), flush=True)
            msg = {"type": "resync", "fen": fen}
            if self.state.get("side") in ("w", "b"):
                msg["side"] = self.state["side"]
            send_text(sock, msg)
        elif typ == "bestmove" and sock is self.engine_peer:
            uci = obj.get("uci")
            if uci:
                self.send_play(uci, obj.get("fen"), "engine_peer")
        elif typ == "get_fen":
            send_text(sock, {"type": "fen", "fen": self.state["fen"] or ""})
        elif typ in ("played", "status", "error"):
            if typ == "played":
                fen = self.authoritative_fen(obj.get("fen"), "played")
                if fen:
                    with self.lock:
                        self.state["fen"] = fen
                else:
                    self.request_resync(sock)
            msg = obj.get("message") or ""
            print("[bridge]", typ, obj.get("uci") or msg, flush=True)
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
                body = json.dumps(self.server.bridge.state).encode()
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
                    with open("/root/opencode/chess-agent/last_frame.jpg", "wb") as f:
                        f.write(body[:length])
                    print("[bridge] frame disimpan:", len(body[:length]), "byte", flush=True)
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
                if uci:
                    # FEN dari caller eksternal (mis. WebView Mi 17) TIDAK boleh
                    # menimpa state otoritatif iQOO; satu-satunya pembaruan FEN
                    # lewat bukti okupansi fisik 64/64.
                    self.server.bridge.send_play(uci, None, "http")
                resp = json.dumps({"ok": bool(uci)}).encode()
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
                if ok and arena is not None:
                    try:
                        send_text(arena, {"type": "side", "side": side})
                        print("[bridge] -> side", side, flush=True)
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
                    msg = calibrate_msg(fen, side)
                    try:
                        send_text(arena, msg)
                        sent = True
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
                    occ_match, bad = fen_matches(fen, obs)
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
                    vs = board_occ.orientation_from_obs(obs, fen) if obs else None
                    if vs:
                        b.state["viewSide"] = vs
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
            sock.settimeout(5)
            key = headers.get("sec-websocket-key", "")
            accept = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
            sock.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                         b"Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept.encode() + b"\r\n\r\n")

            role = "engine" if "role=engine" in req else "arena"
            with self.server.bridge.lock:
                self.server.bridge.state["clients"] += 1
            try:
                while True:
                    opcode, payload = recv_frame(sock)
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
                    self.server.bridge.handle_json(sock, role, obj)
            finally:
                with self.server.bridge.lock:
                    self.server.bridge.state["clients"] -= 1
                    if self.server.bridge.arena is sock:
                        self.server.bridge.arena = None
                    if self.server.bridge.engine_peer is sock:
                        self.server.bridge.engine_peer = None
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
