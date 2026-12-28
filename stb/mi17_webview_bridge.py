#!/usr/bin/env python3
"""Kontrol APK `com.fajar.catur` (WebView + Stockfish 19 Full) di Mi 17 root lewat CDP.

Tanpa rebuild APK: memanfaatkan WebView remote debugging yang aktif otomatis pada
build DEBUGGABLE (com.fajar.catur v2.0.17 terpasang punya flag DEBUGGABLE).
STB jadi orkestrator: dari langkah yang terdeteksi di iQOO, feed ke WebView Mi 17,
lalu baca balasan Stockfish dari state JS/localStorage — tanpa vision di Mi 17.

Penting: MainActivity.onPause() mengirim `stop` ke Stockfish & window.onAppPause()
membatalkan pencarian saat app masuk background. Jadi app harus tetap foreground
saat menunggu bestmove (opsi --launch bila perlu).

Jalur kontrol = WS CDP langsung ke modul KernelSU `mi17_cdp_direct` di Mi 17
(TCP :9239 -> @webview_devtools_remote_<pid>), TANPA ADB / adb forward.

Pakai:
  python3 stb/mi17_webview_bridge.py --direct auto state
  python3 stb/mi17_webview_bridge.py --direct auto setup --side b
  python3 stb/mi17_webview_bridge.py --direct auto feed e7e5 --timeout 15
  python3 stb/mi17_webview_bridge.py --direct auto serve   # stdin JSON per baris
"""

import argparse
import base64
import json
import os
import socket
import struct
import subprocess
import sys
import time
import urllib.request

from bridge import recv_frame  # helper baca frame WebSocket stdlib


def send_masked_text(sock, obj):
    """Client -> server WS frame wajib di-mask (RFC 6455)."""
    data = (obj if isinstance(obj, str) else json.dumps(obj)).encode("utf-8")
    n = len(data)
    hdr = bytes([0x81])
    if n < 126:
        hdr += bytes([0x80 | n])
    elif n < 65536:
        hdr += bytes([0x80 | 126]) + struct.pack("!H", n)
    else:
        hdr += bytes([0x80 | 127]) + struct.pack("!Q", n)
    mask = os.urandom(4)
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    sock.sendall(hdr + mask + masked)

PKG = "com.fajar.catur"
DIRECT_PORT = 9239
MI17_MAC = "ba:fc:09:00:7a:8b"  # wlan0 Mi 17, untuk discovery via ARP
DIRECT_CANDIDATES = ("100.102.251.34", "192.168.50.218")


def direct_urlopen(host, port, path, timeout=5):
    """Request ke cdp_direct di HP; Host header dipaksa 127.0.0.1 agar
    pemeriksaan Host dari WebView DevTools selalu lolos.
    """
    host = host.split(":")[0]
    req = urllib.request.Request("http://%s:%d%s" % (host, port, path),
                                 headers={"Host": "127.0.0.1:%d" % port})
    return urllib.request.urlopen(req, timeout=timeout).read().decode("utf-8", "replace")


def discover_direct_host(port=DIRECT_PORT, verbose=False):
    """Cari Mi 17 yang menjalankan cdp_direct tanpa ADB.

    Urutan: env MI17_CDP_HOST > cache > Tailscale > ARP (MAC wlan0) > IP lama.
    """
    def probe(h):
        try:
            return direct_urlopen(h, port, "/__ctl/ping", timeout=1.2).strip() == "ok"
        except Exception:
            return False

    candidates = []
    env = os.environ.get("MI17_CDP_HOST", "").strip()
    if env:
        candidates.append(env.split(":")[0])
    try:
        c = open(os.path.join(os.path.dirname(__file__), ".cdp_direct_host")).read().strip()
        if c:
            candidates.append(c.split(":")[0])
    except Exception:
        pass
    candidates += list(DIRECT_CANDIDATES)
    try:
        for line in subprocess.check_output(["ip", "neigh"], timeout=3).decode().splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[2] == "lladdr" and parts[3].lower() == MI17_MAC:
                candidates.append(parts[0])
    except Exception:
        pass
    seen = set()
    for h in candidates:
        if h in seen:
            continue
        seen.add(h)
        if probe(h):
            if verbose:
                print("[cdp] direct host:", h, flush=True)
            try:
                open(os.path.join(os.path.dirname(__file__), ".cdp_direct_host"), "w").write(h + "\n")
            except Exception:
                pass
            return h
    return None


def ctl_fg(direct):
    try:
        return direct_urlopen(direct, DIRECT_PORT, "/__ctl/fg", timeout=4).strip()
    except Exception:
        return None


def ctl_act_count(direct):
    try:
        return int(direct_urlopen(direct, DIRECT_PORT, "/__ctl/act_count", timeout=4).strip() or 0)
    except Exception:
        return 0


def ctl_launch(direct, act=0, force=False):
    return direct_urlopen(direct, DIRECT_PORT,
                          "/__ctl/launch?act=%d&force=%d" % (act, 1 if force else 0),
                          timeout=6).strip()


class Cdp:
    def __init__(self, direct=None, launch=False):
        """direct = host[:port] modul cdp_direct di Mi 17; None = auto-discover."""
        if not direct:
            direct = discover_direct_host()
        if not direct:
            raise RuntimeError("cdp_direct di Mi 17 tak ditemukan; start modul KernelSU mi17_cdp_direct")
        self.direct = direct
        host, port = direct.split(":")[0], int(direct.split(":")[1]) if ":" in direct else DIRECT_PORT
        self.host, self.port = host, port
        fg = ctl_fg(host)
        act_n = ctl_act_count(host)
        if launch and fg != PKG:
            # JANGAN `am start -n` (standard): tiap background→foreground
            # membuat Activity + WebView + Stockfish WASM baru yang berbagi
            # localStorage 'caturLive' dan saling menimpa → papan membeku.
            ctl_launch(host, act_n)
            time.sleep(1.5)
            fg = ctl_fg(host)
        if fg and fg != PKG:
            print("[cdp] PERINGATAN: " + PKG + " di background; onPause() akan menghentikan Stockfish.",
                  file=sys.stderr, flush=True)
        pages = json.loads(direct_urlopen(host, port, "/json", timeout=5))
        app_pages = [p for p in pages
                     if "appassets.androidplatform.net" in p.get("url", "")]
        if len(app_pages) > 1:
            print("[cdp] PERINGATAN: %d halaman %s pada satu WebView; pilih yang visible"
                  % (len(app_pages), PKG), file=sys.stderr, flush=True)
        def is_visible(p):
            try:
                return bool(json.loads(p.get("description") or "{}").get("visible"))
            except Exception:
                return False
        page = next((p for p in app_pages if is_visible(p)), None)
        if page is None:
            page = next((p for p in app_pages if p.get("type") == "page"), None)
        if page is None:
            page = next((p for p in pages if p.get("type") == "page"), None)
        if not page:
            raise RuntimeError("Halaman WebView tak ditemukan di /json")
        url = page["webSocketDebuggerUrl"]
        token = "/devtools/page/" + page["id"]
        query = url.split(token, 1)[1] if token in url else ""
        path = token + query
        self.sock = socket.create_connection((host, port), timeout=8)
        key = base64.b64encode(os.urandom(16)).decode()
        req = ("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nUpgrade: websocket\r\n"
               "Connection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n"
               % (port, key))
        self.sock.sendall(req.encode())
        head = b""
        while b"\r\n\r\n" not in head:
            head += self.sock.recv(4096)
        if b"101" not in head.split(b"\r\n")[0]:
            raise RuntimeError("CDP handshake gagal: " + head[:200].decode("latin1"))
        self.seq = 0

    def eval(self, expr):
        self.seq += 1
        mid = self.seq
        send_masked_text(self.sock, {"id": mid, "method": "Runtime.evaluate",
                              "params": {"expression": expr, "returnByValue": True,
                                         "awaitPromise": True}})
        self.sock.settimeout(20)
        while True:
            op, payload = recv_frame(self.sock)
            if op != 0x1:
                continue
            msg = json.loads(payload.decode("utf-8"))
            if msg.get("id") != mid:
                continue
            if "error" in msg:
                raise RuntimeError("CDP error: " + str(msg["error"]))
            res = msg.get("result", {}).get("result", {})
            if "exceptionDetails" in msg.get("result", {}):
                raise RuntimeError("JS exception: " + str(msg["result"]["exceptionDetails"]))
            return res.get("value")

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


STATE_JS = """(()=>{
  let games=[]; try{games=JSON.parse(localStorage.getItem('caturGames')||'[]');}catch(e){}
  const last = games.length && games[0].moves ? games[0].moves[games[0].moves.length-1] : null;
  return JSON.stringify({
    fen: boardToFen(), turn, playerSide, cpuSide, viewSide, gameOver,
    lastMove, thinking: (document.getElementById('thinking')||{}).textContent||'',
    status: (document.getElementById('status')||{}).textContent||'',
    lastRecordedUci: last ? last.uci : null,
    lastRecordedMover: last ? last.mover : null,
    moveCount: games.length ? games[0].moves.length : 0,
    moves: games.length ? games[0].moves.slice(-8).map(x=>({uci:x.uci,mover:x.mover})) : []
  });
})()"""


def cmd_state(c):
    return json.loads(c.eval(STATE_JS))


def cmd_setup(c, side, view_side=None):
    """Set sisi 'pemain' (= lawan yang langkahnya terdeteksi di iQOO) lalu reset papan.

    `resetGame()` di WebView menyetel viewSide = playerSide; bila agen iQOO Putih
    (playerSide='b' di Mi 17) orientasi jadi Hitam bawah / kebalik dari iQOO.
    `view_side` (otoritatif dari bridge) langsung diterapkan setelah reset agar
    tidak ada jeda papan terbalik saat menunggu pembuka CPU.
    """
    side = side.lower()
    if side not in ("w", "b"):
        raise ValueError("side harus w atau b")
    vs = (view_side or side).lower()
    if vs not in ("w", "b"):
        raise ValueError("viewSide harus w atau b")
    return c.eval("""(()=>{
      window.__fenPly = 0;  // partai baru: profil pembukaan dihitung dari 0
      const sel=document.getElementById('side');
      if(sel){ sel.value='%s'; sel.dispatchEvent(new Event('change',{bubbles:true})); }
      else { playerSide='%s'; cpuSide=playerSide==='w'?'b':'w'; viewSide=playerSide; resetGame(); }
      viewSide='%s'; render(); updateStatus(); saveLive();
      return JSON.stringify({playerSide, cpuSide, viewSide, fen: boardToFen()});
    })()""" % (side, side, vs))


def cmd_view_side(c, side):
    """Set orientasi tampilan papan (warna bidak di baris bawah) tanpa reset partai."""
    side = side.lower()
    if side not in ("w", "b"):
        raise ValueError("viewSide harus w atau b")
    cur = cmd_state(c)
    if cur.get("viewSide") != side:
        c.eval("""(()=>{ viewSide='%s'; render(); updateStatus(); saveLive();
          return JSON.stringify({viewSide}); })()""" % side)
    return cmd_state(c)


def cmd_set_fen(c, fen, player_side, view_side=None):
    """Sinkronkan posisi papan WebView ke FEN (tanpa reset playerSide/cpuSide)."""
    import chess
    b = chess.Board(fen)
    rows = []
    for r in range(8):
        row = []
        for col in range(8):
            # python-chess: a1=0; JS board: baris 0 = rank 8 (a8=56)
            p = b.piece_at(chess.square(col, 7 - r))
            row.append(((("w" if p.color == chess.WHITE else "b")
                         + p.symbol().upper()) if p else None))
        rows.append(row)
    ep = None
    if b.ep_square is not None:
        ep = {"r": 7 - chess.square_rank(b.ep_square), "c": chess.square_file(b.ep_square)}
    cpu_side = "b" if player_side == "w" else "w"
    vs = view_side or player_side
    # sfPlan() di index.html memakai moveHistory.length < 6 untuk memilih
    # profil opening 6 langkah pertama. Sinkron FEN dari iQOO TIDAK boleh
    # mengisi moveHistory dengan state palsu: restoreLive() → restoreState() →
    # rebuildSeenPositions() akan menghitung posisi yang sama berkali-kali
    # dan menyatakan "Remis (pengulangan 3x)" (gameOver=true → Stockfish &
    # pondering berhenti). Jadi moveHistory tetap jujur (kosong), sedangkan
    # jumlah ply dari fullmove_number disimpan di window.__fenPly dan
    # dipakai sementara HANYA di dalam sfPlan() lewat wrapper di bawah.
    plies = min(12, (b.fullmove_number - 1) * 2 + (0 if b.turn == chess.WHITE else 1))
    st_turn = "w" if b.turn else "b"
    castling = {"wK": b.has_kingside_castling_rights(chess.WHITE),
                "wQ": b.has_queenside_castling_rights(chess.WHITE),
                "bK": b.has_kingside_castling_rights(chess.BLACK),
                "bQ": b.has_queenside_castling_rights(chess.BLACK)}
    st = {
        "board": rows,
        "turn": st_turn,
        "castling": castling,
        "ep": ep,
        "halfmove": b.halfmove_clock,
        "fullmove": b.fullmove_number,
        "lastMove": None,
        "prevCpuMove": None,
        "gameOver": b.is_game_over(),
        "moveList": [],
        "moveHistory": [],
        "playerSide": player_side,
        "cpuSide": cpu_side,
        "viewSide": vs,
        "sideSel": player_side,
    }
    out = json.loads(c.eval("""(()=>{
      // Fase partai (ply) berasal dari FEN otoritatif, BUKAN dari state palsu:
      // sfPlan() hanya membaca moveHistory.length, jadi pinjam panjangnya
      // sementara selama pemanggilan sfPlan() lalu kembalikan segera.
      window.__fenPly = %d;
      if(!window.__sfPlanWrapped && typeof sfPlan==='function'){
        const _sfPlanOrig = sfPlan;
        sfPlan = function(){
          const saved = moveHistory;
          if(saved.length < window.__fenPly) moveHistory = new Array(window.__fenPly);
          try { return _sfPlanOrig(); } finally { moveHistory = saved; }
        };
        window.__sfPlanWrapped = true;
      }
      // Batalkan pencarian Stockfish yang masih berjalan pada posisi lama.
      // Tanpa gameToken++ bestmove basi bisa menimpa FEN baru beberapa detik
      // kemudian (papan Mi17 tampak 'mundur'/beku).
      gameToken++;
      if(typeof sfCancel==='function') sfCancel();
      if(typeof stopPonderTicker==='function') stopPonderTicker();
      // Hapus riwayat partai lama agar lastRecordedUci/moveCount tidak
      // memicu bestmove basi setelah sinkronisasi FEN dari iQOO.
      localStorage.removeItem('caturGames');
      localStorage.setItem('caturLive', %s);
      const ok = restoreLive();
      // restoreLive() menjadwalkan setTimeout(()=>cpuMove(tok), 300) bila
      // turn===cpuSide (mode agen Putih). Batalkan token itu SEGERA setelah
      // restoreLive(): Stockfish hanya boleh jalan lewat cmd_cpu_move()
      // SETELAH engine-loop memverifikasi FEN sinkron. Tanpa ini WebView
      // melangkah 1 ply lebih dulu, engine-loop mengira sinkron gagal lalu
      // mengulang cmd_set_fen terus-menerus → Stockfish tak pernah selesai
      // → kalah timeout.
      gameToken++;
      if(typeof sfCancel==='function') sfCancel();
      if(typeof stopPonderTicker==='function') stopPonderTicker();
      return JSON.stringify({ok, fen: boardToFen(), playerSide, cpuSide, viewSide});
    })()""" % (plies, json.dumps(json.dumps(st)))))
    if not out.get("ok") or out.get("fen") != fen:
        raise RuntimeError("restoreLive gagal/salah FEN: %s (target %s)" % (out, fen))
    return cmd_state(c)


def cmd_cpu_move(c, timeout=20, start=True, base_fen=None):
    """Jalankan/lanjutkan menunggu Stockfish di WebView saat giliran cpuSide.

    `start=False` = JANGAN memanggil cpuMove() lagi (cpuMove() memanggil
    sfCancel() → membatalkan pencarian yang sedang berjalan!). Dipakai untuk
    menunggu hasil pencarian yang sudah dimulai tanpa mengulangnya.
    """
    before = cmd_state(c)
    if start:
        c.eval("(()=>{ if(typeof cpuMove==='function') cpuMove(); return true; })()")
    ref = base_fen or before["fen"]
    deadline = time.time() + timeout
    st = before
    while time.time() < deadline:
        time.sleep(0.25)
        st = cmd_state(c)
        if (st["lastRecordedMover"] == st["cpuSide"]
                and st["lastRecordedUci"]
                and (st["fen"] != ref or st["moveCount"] > before.get("moveCount", 0))):
            return {"bestmove": st["lastRecordedUci"], "fen": st["fen"], "state": st}
        if st["gameOver"]:
            return {"bestmove": None, "fen": st["fen"], "gameOver": True, "state": st}
    raise TimeoutError("Stockfish belum selesai dalam %d dtk; status=%s"
                       % (timeout, st["thinking"]))


def cmd_feed(c, uci, timeout=20):
    """Masukkan langkah lawan (UCI) sebagai langkah 'pemain', tunggu balasan Stockfish."""
    before = cmd_state(c)
    moved = c.eval("""(()=>{
      const uci=%s.toLowerCase();
      const all=legalMoves(board, turn, {castling, ep, halfmove, fullmove});
      const m=all.find(x=>moveLabel(x).toLowerCase().replace('=','')===uci);
      if(!m) return 'ILLEGAL';
      doPlayerMove(m);
      return 'OK';
    })()""" % json.dumps(uci))
    if moved != "OK":
        raise RuntimeError("langkah %s illegal untuk FEN %s" % (uci, before["fen"]))
    deadline = time.time() + timeout
    while time.time() < deadline:
        time.sleep(0.25)
        st = cmd_state(c)
        # Balasan CPU sudah tercatat di caturGames dengan mover == cpuSide
        if (st["lastRecordedMover"] == st["cpuSide"]
                and st["lastRecordedUci"]
                and st["moveCount"] > before.get("moveCount", 0)):
            return {"opponent": uci, "bestmove": st["lastRecordedUci"], "fen": st["fen"], "state": st}
        if st["gameOver"]:
            return {"opponent": uci, "bestmove": None, "fen": st["fen"], "gameOver": True, "state": st}
    raise TimeoutError("Stockfish belum selesai dalam %d dtk; status=%s" % (timeout, st["thinking"]))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--direct", default="auto",
                    help="host[:port] cdp_direct di Mi 17; 'auto' = cari otomatis")
    ap.add_argument("--launch", action="store_true", help="bawa com.fajar.catur ke foreground bila belum")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("state")
    p_setup = sub.add_parser("setup"); p_setup.add_argument("--side", default="w")
    p_feed = sub.add_parser("feed"); p_feed.add_argument("uci"); p_feed.add_argument("--timeout", type=int, default=20)
    sub.add_parser("serve")
    args = ap.parse_args()
    if not args.cmd:
        ap.print_help()
        sys.exit(1)

    direct = None
    if args.direct != "auto":
        direct = args.direct if ":" in args.direct else args.direct + ":" + str(DIRECT_PORT)
    c = Cdp(direct, args.launch)
    try:
        if args.cmd == "state":
            print(json.dumps(cmd_state(c)))
        elif args.cmd == "setup":
            print(cmd_setup(c, args.side))
        elif args.cmd == "feed":
            print(json.dumps(cmd_feed(c, args.uci, args.timeout)))
        elif args.cmd == "serve":
            print("[cdp] siap: kirim JSON per baris {\"cmd\":\"setup\",\"side\":\"b\"} / "
                  "{\"cmd\":\"feed\",\"uci\":\"e7e5\"} / {\"cmd\":\"state\"}", flush=True)
            for line in sys.stdin:
                try:
                    obj = json.loads(line)
                    cmd = obj.get("cmd")
                    if cmd == "state":
                        out = cmd_state(c)
                    elif cmd == "setup":
                        out = json.loads(cmd_setup(c, obj.get("side", "w")))
                    elif cmd == "feed":
                        out = cmd_feed(c, obj["uci"], obj.get("timeout", 20))
                    else:
                        out = {"error": "unknown cmd"}
                except Exception as e:
                    out = {"error": str(e)}
                print(json.dumps(out), flush=True)
    finally:
        c.close()


if __name__ == "__main__":
    main()
