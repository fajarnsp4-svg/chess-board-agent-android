package com.fajar.chessagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Aturan catur lengkap (tanpa engine pencarian): FEN, legal moves, rokade,
 * en passant, promosi, skak/skakmat, remis, dan perft untuk verifikasi.
 * Board: index = rank*8 + file; row 0 = rank 8, col 0 = file a.
 * Bidak putih huruf besar, hitam huruf kecil, 0 = kosong.
 */
public final class ChessRules {
    public static final char EMPTY = 0;

    public static final class Move {
        public final int from;
        public final int to;
        public final char promo; // 'q','r','b','n' atau 0

        public Move(int from, int to, char promo) {
            this.from = from;
            this.to = to;
            this.promo = promo;
        }

        public String uci() {
            return sqName(from) + sqName(to) + (promo == 0 ? "" : String.valueOf(promo));
        }

        @Override
        public String toString() {
            return uci();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Move)) return false;
            Move m = (Move) o;
            return from == m.from && to == m.to && promo == m.promo;
        }

        @Override
        public int hashCode() {
            return (from * 64 + to) * 7 + promo;
        }
    }

    public char[] board = new char[64];
    public char turn = 'w';
    public boolean wK = true, wQ = true, bK = true, bQ = true;
    public int ep = -1;
    public int halfmove = 0;
    public int fullmove = 1;
    private final List<String> posHistory = new ArrayList<>();

    public static ChessRules start() {
        return fromFen("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1");
    }

    public static ChessRules fromFen(String fen) {
        ChessRules c = new ChessRules();
        String[] parts = fen.trim().split("\\s+");
        if (parts.length < 4) throw new IllegalArgumentException("FEN terlalu pendek: " + fen);
        int idx = 0;
        for (String row : parts[0].split("/")) {
            int col = 0;
            for (int i = 0; i < row.length(); i++) {
                char ch = row.charAt(i);
                if (ch >= '1' && ch <= '8') {
                    col += ch - '0';
                } else if (isPiece(ch)) {
                    if (col > 7) throw new IllegalArgumentException("FEN baris kelebihan: " + row);
                    c.board[idx * 8 + col] = ch;
                    col++;
                } else {
                    throw new IllegalArgumentException("Karakter FEN tak dikenal: " + ch);
                }
            }
            if (col != 8) throw new IllegalArgumentException("FEN baris tak penuh: " + row);
            idx++;
        }
        if (idx != 8) throw new IllegalArgumentException("FEN harus 8 baris");
        c.turn = parts[1].charAt(0);
        if (c.turn != 'w' && c.turn != 'b') throw new IllegalArgumentException("Warna giliran invalid");
        String cr = parts[2];
        c.wK = cr.contains("K");
        c.wQ = cr.contains("Q");
        c.bK = cr.contains("k");
        c.bQ = cr.contains("q");
        c.ep = cr(parts[3]);
        if (parts.length > 4) c.halfmove = Integer.parseInt(parts[4]);
        if (parts.length > 5) c.fullmove = Integer.parseInt(parts[5]);
        c.posHistory.add(c.positionKey());
        return c;
    }

    public String toFen() {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < 8; r++) {
            int empty = 0;
            for (int f = 0; f < 8; f++) {
                char p = board[r * 8 + f];
                if (p == EMPTY) {
                    empty++;
                } else {
                    if (empty > 0) { sb.append(empty); empty = 0; }
                    sb.append(p);
                }
            }
            if (empty > 0) sb.append(empty);
            if (r < 7) sb.append('/');
        }
        sb.append(' ').append(turn).append(' ').append(castlingString()).append(' ')
          .append(ep < 0 ? "-" : sqName(ep)).append(' ').append(halfmove).append(' ').append(fullmove);
        return sb.toString();
    }

    private String castlingString() {
        String s = (wK ? "K" : "") + (wQ ? "Q" : "") + (bK ? "k" : "") + (bQ ? "q" : "");
        return s.isEmpty() ? "-" : s;
    }

    public String positionKey() {
        StringBuilder sb = new StringBuilder(80);
        for (char p : board) sb.append(p == EMPTY ? '.' : p);
        sb.append(turn).append(castlingString()).append(ep < 0 ? '-' : sqName(ep));
        return sb.toString();
    }

    public ChessRules copy() {
        ChessRules c = new ChessRules();
        System.arraycopy(board, 0, c.board, 0, 64);
        c.turn = turn;
        c.wK = wK; c.wQ = wQ; c.bK = bK; c.bQ = bQ;
        c.ep = ep;
        c.halfmove = halfmove;
        c.fullmove = fullmove;
        c.posHistory.addAll(posHistory);
        return c;
    }

    public static boolean isPiece(char p) {
        return p != EMPTY && ("pnbrqkPNBRQK".indexOf(p) >= 0);
    }

    public static boolean isWhite(char p) {
        return p >= 'A' && p <= 'Z';
    }

    public static char opposite(char color) {
        return color == 'w' ? 'b' : 'w';
    }

    public static String sqName(int sq) {
        return "" + (char) ('a' + (sq % 8)) + (8 - (sq / 8));
    }

    public static int square(String alg) {
        if (alg == null || alg.length() < 2) return -1;
        int f = alg.charAt(0) - 'a';
        int r = 8 - (alg.charAt(1) - '0');
        if (f < 0 || f > 7 || r < 0 || r > 7) return -1;
        return r * 8 + f;
    }

    private static int cr(String s) {
        return "-".equals(s) ? -1 : square(s);
    }

    public int kingSquare(char color) {
        char k = color == 'w' ? 'K' : 'k';
        for (int i = 0; i < 64; i++) if (board[i] == k) return i;
        return -1;
    }

    public boolean inCheck(char color) {
        int k = kingSquare(color);
        return k >= 0 && isAttacked(k, opposite(color));
    }

    public boolean isAttacked(int sq, char by) {
        int r = sq / 8, f = sq % 8;
        // Pawn
        int pr = by == 'w' ? r + 1 : r - 1;
        char pawn = by == 'w' ? 'P' : 'p';
        if (pr >= 0 && pr < 8) {
            if (f > 0 && board[pr * 8 + f - 1] == pawn) return true;
            if (f < 7 && board[pr * 8 + f + 1] == pawn) return true;
        }
        // Knight
        char knight = by == 'w' ? 'N' : 'n';
        int[] kr = {-2, -2, -1, -1, 1, 1, 2, 2};
        int[] kf = {-1, 1, -2, 2, -2, 2, -1, 1};
        for (int i = 0; i < 8; i++) {
            int nr = r + kr[i], nf = f + kf[i];
            if (nr >= 0 && nr < 8 && nf >= 0 && nf < 8 && board[nr * 8 + nf] == knight) return true;
        }
        // King
        char king = by == 'w' ? 'K' : 'k';
        for (int dr = -1; dr <= 1; dr++) for (int df = -1; df <= 1; df++) {
            if (dr == 0 && df == 0) continue;
            int nr = r + dr, nf = f + df;
            if (nr >= 0 && nr < 8 && nf >= 0 && nf < 8 && board[nr * 8 + nf] == king) return true;
        }
        // Rook / Queen (orthogonal)
        char rook = by == 'w' ? 'R' : 'r';
        char queen = by == 'w' ? 'Q' : 'q';
        int[] dr4 = {-1, 1, 0, 0}, df4 = {0, 0, -1, 1};
        for (int i = 0; i < 4; i++) {
            int nr = r + dr4[i], nf = f + df4[i];
            while (nr >= 0 && nr < 8 && nf >= 0 && nf < 8) {
                char p = board[nr * 8 + nf];
                if (p != EMPTY) {
                    if (p == rook || p == queen) return true;
                    break;
                }
                nr += dr4[i]; nf += df4[i];
            }
        }
        // Bishop / Queen (diagonal)
        char bishop = by == 'w' ? 'B' : 'b';
        int[] dr8 = {-1, -1, 1, 1}, df8 = {-1, 1, -1, 1};
        for (int i = 0; i < 4; i++) {
            int nr = r + dr8[i], nf = f + df8[i];
            while (nr >= 0 && nr < 8 && nf >= 0 && nf < 8) {
                char p = board[nr * 8 + nf];
                if (p != EMPTY) {
                    if (p == bishop || p == queen) return true;
                    break;
                }
                nr += dr8[i]; nf += df8[i];
            }
        }
        return false;
    }

    public List<Move> legalMoves() {
        List<Move> pseudo = pseudoLegal();
        List<Move> out = new ArrayList<>(pseudo.size());
        for (Move m : pseudo) {
            ChessRules n = copy();
            n.apply(m);
            if (!n.inCheck(turn)) out.add(m);
        }
        return out;
    }

    private List<Move> pseudoLegal() {
        List<Move> out = new ArrayList<>();
        boolean white = turn == 'w';
        char color = turn;
        for (int from = 0; from < 64; from++) {
            char p = board[from];
            if (p == EMPTY || isWhite(p) != white) continue;
            int r = from / 8, f = from % 8;
            char type = Character.toUpperCase(p);

            switch (type) {
                case 'P': {
                    int dir = white ? -8 : 8;
                    int startRank = white ? 6 : 1;
                    int promoRank = white ? 0 : 7;
                    int one = from + dir;
                    if (one >= 0 && one < 64 && board[one] == EMPTY) {
                        if (one / 8 == promoRank) addPromos(out, from, one);
                        else {
                            out.add(new Move(from, one, (char) 0));
                            if (r == startRank) {
                                int two = from + 2 * dir;
                                if (board[two] == EMPTY) out.add(new Move(from, two, (char) 0));
                            }
                        }
                    }
                    for (int df : new int[]{-1, 1}) {
                        int nf = f + df;
                        if (nf < 0 || nf > 7) continue;
                        int to = one + df;
                        if (to < 0 || to >= 64) continue;
                        char target = board[to];
                        if (target != EMPTY && isWhite(target) != white) {
                            if (to / 8 == promoRank) addPromos(out, from, to);
                            else out.add(new Move(from, to, (char) 0));
                        } else if (to == ep) {
                            out.add(new Move(from, to, (char) 0));
                        }
                    }
                    break;
                }
                case 'N': {
                    int[] dr = {-2, -2, -1, -1, 1, 1, 2, 2};
                    int[] df = {-1, 1, -2, 2, -2, 2, -1, 1};
                    for (int i = 0; i < 8; i++) step(out, from, r + dr[i], f + df[i], color);
                    break;
                }
                case 'K': {
                    for (int dr = -1; dr <= 1; dr++) for (int df = -1; df <= 1; df++) {
                        if (dr != 0 || df != 0) step(out, from, r + dr, f + df, color);
                    }
                    if (white) {
                        if (wK && from == 60 && board[61] == EMPTY && board[62] == EMPTY
                                && board[63] == 'R' && !inCheck('w')
                                && !isAttacked(61, 'b') && !isAttacked(62, 'b')) {
                            out.add(new Move(60, 62, (char) 0));
                        }
                        if (wQ && from == 60 && board[59] == EMPTY && board[58] == EMPTY
                                && board[57] == EMPTY && board[56] == 'R' && !inCheck('w')
                                && !isAttacked(59, 'b') && !isAttacked(58, 'b')) {
                            out.add(new Move(60, 58, (char) 0));
                        }
                    } else {
                        if (bK && from == 4 && board[5] == EMPTY && board[6] == EMPTY
                                && board[7] == 'r' && !inCheck('b')
                                && !isAttacked(5, 'w') && !isAttacked(6, 'w')) {
                            out.add(new Move(4, 6, (char) 0));
                        }
                        if (bQ && from == 4 && board[3] == EMPTY && board[2] == EMPTY
                                && board[1] == EMPTY && board[0] == 'r' && !inCheck('b')
                                && !isAttacked(3, 'w') && !isAttacked(2, 'w')) {
                            out.add(new Move(4, 2, (char) 0));
                        }
                    }
                    break;
                }
                case 'B': slide(out, from, r, f, color, new int[]{-1,-1,1,1}, new int[]{-1,1,-1,1}); break;
                case 'R': slide(out, from, r, f, color, new int[]{-1,1,0,0}, new int[]{0,0,-1,1}); break;
                case 'Q': slide(out, from, r, f, color, new int[]{-1,-1,-1,1,1,1,0,0}, new int[]{-1,0,1,-1,0,1,-1,1}); break;
                default: break;
            }
        }
        return out;
    }

    private static void addPromos(List<Move> out, int from, int to) {
        out.add(new Move(from, to, 'q'));
        out.add(new Move(from, to, 'r'));
        out.add(new Move(from, to, 'b'));
        out.add(new Move(from, to, 'n'));
    }

    private void step(List<Move> out, int from, int nr, int nf, char color) {
        if (nr < 0 || nr > 7 || nf < 0 || nf > 7) return;
        int to = nr * 8 + nf;
        char target = board[to];
        if (target == EMPTY || isWhite(target) != (color == 'w')) out.add(new Move(from, to, (char) 0));
    }

    private void slide(List<Move> out, int from, int r, int f, char color, int[] dr, int[] df) {
        for (int i = 0; i < dr.length; i++) {
            int nr = r + dr[i], nf = f + df[i];
            while (nr >= 0 && nr < 8 && nf >= 0 && nf < 8) {
                int to = nr * 8 + nf;
                char target = board[to];
                if (target == EMPTY) {
                    out.add(new Move(from, to, (char) 0));
                } else {
                    if (isWhite(target) != (color == 'w')) out.add(new Move(from, to, (char) 0));
                    break;
                }
                nr += dr[i]; nf += df[i];
            }
        }
    }

    public void apply(Move m) {
        char moving = board[m.from];
        boolean white = turn == 'w';
        char captured = board[m.to];
        int capSquare = m.to;

        if (Character.toUpperCase(moving) == 'P' && m.to == ep && captured == EMPTY) {
            capSquare = (m.from & ~7) + (m.to & 7); // baris asal, kolom tujuan
            captured = board[capSquare];
            board[capSquare] = EMPTY;
        }
        board[m.from] = EMPTY;
        board[m.to] = (m.promo == 0) ? moving : (white ? Character.toUpperCase(m.promo) : m.promo);

        // Rokade: pindahkan benteng
        if (Character.toUpperCase(moving) == 'K' && Math.abs(m.to - m.from) == 2) {
            int rookFrom = m.to > m.from ? m.from + 3 : m.from - 4;
            int rookTo = m.to > m.from ? m.to - 1 : m.to + 1;
            board[rookTo] = board[rookFrom];
            board[rookFrom] = EMPTY;
        }

        // Castling rights
        if (m.from == 60 || m.to == 60) { wK = false; wQ = false; }
        if (m.from == 4 || m.to == 4) { bK = false; bQ = false; }
        if (m.from == 63 || m.to == 63) wK = false;
        if (m.from == 56 || m.to == 56) wQ = false;
        if (m.from == 7 || m.to == 7) bK = false;
        if (m.from == 0 || m.to == 0) bQ = false;

        ep = (Character.toUpperCase(moving) == 'P' && Math.abs(m.to - m.from) == 16)
                ? (m.from + m.to) / 2 : -1;
        if (captured != EMPTY || Character.toUpperCase(moving) == 'P') halfmove = 0;
        else halfmove++;
        if (!white) fullmove++;
        turn = opposite(turn);
        posHistory.add(positionKey());
    }

    public Move parseUci(String uci) {
        if (uci == null || uci.length() < 4) return null;
        String u = uci.trim().toLowerCase(Locale.ROOT);
        for (Move m : legalMoves()) if (m.uci().equals(u)) return m;
        return null;
    }

    public boolean isThreefold() {
        String key = positionKey();
        int count = 0;
        for (String k : posHistory) if (k.equals(key)) count++;
        return count >= 3;
    }

    public boolean insufficientMaterial() {
        int minors = 0;
        for (char p : board) {
            if (p == EMPTY || Character.toUpperCase(p) == 'K') continue;
            char t = Character.toUpperCase(p);
            if (t == 'P' || t == 'R' || t == 'Q') return false;
            minors++;
        }
        return minors <= 1;
    }

    public String gameResult() {
        if (legalMoves().isEmpty()) return inCheck(turn) ? (turn == 'w' ? "0-1" : "1-0") : "1/2-1/2";
        if (isThreefold() || halfmove >= 100 || insufficientMaterial()) return "1/2-1/2";
        return "*";
    }

    public long perft(int depth) {
        if (depth == 0) return 1;
        long nodes = 0;
        for (Move m : legalMoves()) {
            ChessRules next = copy();
            next.apply(m);
            nodes += next.perft(depth - 1);
        }
        return nodes;
    }
}
