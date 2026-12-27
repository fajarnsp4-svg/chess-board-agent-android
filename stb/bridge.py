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

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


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
        with self.lock:
            self.state["last_play"] = uci
            if fen:
                self.state["fen"] = fen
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
                with self.lock:
                    old_view = self.state.get("viewSide")
                    # Sisi agen adalah konfigurasi otoritatif STB (POST /side / setup).
                    # Hello dari agen yang baru install/restart tidak boleh menimpanya
                    # (auto-kalibrasi memakai giliran FEN sebagai fallback → salah sisi).
                    if not self.state.get("side") and obj.get("side") in ("w", "b"):
                        self.state["side"] = obj["side"]
                    if obj.get("viewSide") in ("w", "b"):
                        self.state["viewSide"] = obj["viewSide"]
                    if obj.get("fen") and not self.state.get("fen"):
                        # Bridge baru saja restart: adopsi FEN dari agen
                        self.state["fen"] = obj["fen"]
                    elif (obj.get("fen") and self.state.get("fen")
                          and obj["fen"] != self.state["fen"]):
                        resync_fen = self.state["fen"]
            if r != "engine" and obj.get("viewSide") and obj["viewSide"] != old_view:
                print("[bridge] orientasi papan iQOO:",
                      "Putih bawah" if obj["viewSide"] == "w" else "Hitam bawah (terbalik)",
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
            side = self.state.get("side")
            if obj.get("fen") and side in ("w", "b"):
                print("[bridge] agen sebagai", "putih" if side == "w" else "hitam",
                      "; FEN awal:", obj["fen"], flush=True)
            print("[bridge] hello role=", r, "from", sock.getpeername(), flush=True)
        elif typ == "opponent_move":
            fen = obj.get("fen")
            uci = obj.get("uci")
            with self.lock:
                self.state["last_opponent"] = uci
                self.state["fen"] = fen
            print("[bridge] lawan:", uci, "conf", obj.get("confidence"), "fen:", fen, flush=True)
            if fen:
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
            if typ == "played" and obj.get("fen"):
                with self.lock:
                    self.state["fen"] = obj["fen"]
            print("[bridge]", typ, obj.get("uci") or obj.get("message") or "", flush=True)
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
                    self.server.bridge.send_play(uci, obj.get("fen"), "http")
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
                if arena is not None:
                    msg = {"type": "calibrate"}
                    if obj.get("fen"):
                        msg["fen"] = obj["fen"]
                    if side in ("w", "b"):
                        msg["side"] = side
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
            if req.startswith("POST /fen HTTP"):
                length = int(headers.get("content-length", "0"))
                body = extra
                while len(body) < length:
                    body += recv_exact(sock, length - len(body))
                obj = json.loads(body.decode("utf-8") or "{}")
                fen = obj.get("fen", "")
                b = self.server.bridge
                with b.lock:
                    b.state["fen"] = fen
                    arena = b.arena
                if fen and arena is not None:
                    try:
                        msg = {"type": "resync", "fen": fen}
                        if b.state.get("side") in ("w", "b"):
                            msg["side"] = b.state["side"]
                        send_text(arena, msg)
                    except Exception:
                        pass
                resp = json.dumps({"ok": bool(fen)}).encode()
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                             + f"Content-Length: {len(resp)}\r\n\r\n".encode() + resp)
                return
            if "upgrade" not in headers or headers.get("upgrade", "").lower() != "websocket":
                sock.sendall(b"HTTP/1.1 400 Bad Request\r\n\r\n")
                return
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
