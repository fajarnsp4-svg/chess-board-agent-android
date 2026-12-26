package com.fajar.chessagent;

import org.junit.Test;
import static org.junit.Assert.*;

public class ChessRulesTest {
    private static final String KIWIPETE =
            "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1";
    private static final String EP_POS =
            "8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - - 0 1";

    @Test public void startFenRoundtrip() {
        ChessRules c = ChessRules.start();
        assertEquals("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", c.toFen());
    }

    @Test public void perftStart() {
        assertEquals(20, ChessRules.start().perft(1));
        assertEquals(400, ChessRules.start().perft(2));
        assertEquals(8902, ChessRules.start().perft(3));
    }

    @Test public void perftKiwipete() {
        ChessRules c = ChessRules.fromFen(KIWIPETE);
        assertEquals(48, c.perft(1));
        assertEquals(2039, c.perft(2));
    }

    @Test public void perftEnPassantAndPromotion() {
        ChessRules c = ChessRules.fromFen(EP_POS);
        assertEquals(14, c.perft(1));
        assertEquals(191, c.perft(2));
        assertEquals(2812, c.perft(3));
    }

    @Test public void uciCastlingAndPromotion() {
        ChessRules c = ChessRules.fromFen("r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1");
        ChessRules.Move m = c.parseUci("e1g1");
        assertNotNull(m);
        c.apply(m);
        assertEquals("r3k2r/8/8/8/8/8/8/R4RK1 b kq - 1 1", c.toFen());

        ChessRules p = ChessRules.fromFen("4k3/P7/8/8/8/8/8/4K3 w - - 0 1");
        ChessRules.Move pm = p.parseUci("a7a8q");
        assertNotNull(pm);
        p.apply(pm);
        assertEquals("Q3k3/8/8/8/8/8/8/4K3 b - - 0 1", p.toFen());
    }

    @Test public void foolsMate() {
        ChessRules c = ChessRules.start();
        for (String u : new String[]{"f2f3", "e7e5", "g2g4", "d8h4"}) {
            ChessRules.Move m = c.parseUci(u);
            assertNotNull("Illegal: " + u, m);
            c.apply(m);
        }
        assertEquals("0-1", c.gameResult());
        assertTrue(c.inCheck('w'));
    }
}
