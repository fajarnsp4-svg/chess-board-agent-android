package com.fajar.chessagent;

import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Regresi sumber kebenaran geometri: quad otoritatif ter-normalisasi dari STB
 * (board_geom.QUAD_N) harus menghasilkan sudut yang sama persis di frame preview
 * 412x900 maupun frame penuh 1080x2358, dan orientasi Hitam bawah memetakan
 * [TL,TR,BR,BL] → [BR,BL,TL,TR].
 */
public class BoardDetectorMathTest {
    private static final float[] QUAD_N = {
        0.000000f, 0.347778f, 0.995146f, 0.347778f,
        0.995146f, 0.804444f, 0.000000f, 0.804444f
    };

    @Test public void scaleNormalizedQuadPreviewAndFull() {
        float[] preview = AgentSettings.scaleNormalizedQuad(QUAD_N, 412, 900);
        double[] expPreview = {0, 313, 410, 313, 410, 724, 0, 724};
        for (int i = 0; i < 8; i++) assertEquals(expPreview[i], preview[i], 0.2);

        float[] full = AgentSettings.scaleNormalizedQuad(QUAD_N, 1080, 2358);
        for (int i = 0; i < 8; i += 2) {
            assertEquals(preview[i] * 1080f / 412f, full[i], 0.5);
            assertEquals(preview[i + 1] * 2358f / 900f, full[i + 1], 0.5);
        }
        // Batas frame: quad tidak boleh keluar layar
        for (int i = 0; i < 8; i += 2) {
            assertTrue(full[i] >= 0f && full[i] <= 1080f);
            assertTrue(full[i + 1] >= 0f && full[i + 1] <= 2358f);
        }
    }

    @Test public void parseNormalizedQuadRejectsInvalid() {
        String valid = "0.000000,0.347778,0.995146,0.347778,0.995146,0.804444,0.000000,0.804444";
        assertArrayEquals(QUAD_N, AgentSettings.parseNormalizedQuad(valid), 1e-6f);
        assertNull(AgentSettings.parseNormalizedQuad(null));
        assertNull(AgentSettings.parseNormalizedQuad(""));
        assertNull(AgentSettings.parseNormalizedQuad("0,0,1,1"));
        assertNull(AgentSettings.parseNormalizedQuad("0,0,1,1,1,1,0,1.0001"));
        assertNull(AgentSettings.parseNormalizedQuad("0,0,1,1,1,1,0,-0.0001"));
        assertNull(AgentSettings.parseNormalizedQuad("0,0,1,1,1,1,0,NaN"));
        assertNull(AgentSettings.scaleNormalizedQuad(null, 412, 900));
    }

    @Test public void normalizedQuadStringMatchesBridgeAutority() {
        float[] preview = {0, 313, 410, 313, 410, 724, 0, 724};
        assertEquals("0.000000,0.347778,0.995146,0.347778,"
                + "0.995146,0.804444,0.000000,0.804444",
                AgentSettings.normalizedQuadString(preview, 412, 900));
        // Quad lama yang meleset ~1% harus terdeteksi beda oleh bridge
        float[] drifted = {0, 843, 1090, 843, 1090, 1934, 0, 1934};
        assertNotEquals(AgentSettings.normalizedQuadString(preview, 412, 900),
                AgentSettings.normalizedQuadString(drifted, 1080, 2358));
        assertEquals("", AgentSettings.normalizedQuadString(null, 412, 900));
    }

    @Test public void normalizedQuadRoundTripStopsSelfHealing() {
        String authority = "0.000000,0.347778,0.995146,0.347778,"
                + "0.995146,0.804444,0.000000,0.804444";
        for (int[] wh : new int[][]{{412, 900}, {1080, 2358}}) {
            float[] scaled = AgentSettings.scaleNormalizedQuad(QUAD_N, wh[0], wh[1]);
            assertEquals(authority,
                    AgentSettings.normalizedQuadString(scaled, wh[0], wh[1]));
        }
    }

    @Test public void logicalCornersBlackBottom() {
        float[] q = AgentSettings.scaleNormalizedQuad(QUAD_N, 412, 900);
        float[] logical = AgentSettings.logicalCorners(q, false);
        assertArrayEquals(new float[]{
            q[4], q[5], q[6], q[7], q[0], q[1], q[2], q[3]
        }, logical, 0f);
        float[] white = AgentSettings.logicalCorners(q, true);
        assertArrayEquals(q, white, 0f);
    }

    @Test public void canonicalSizeMatchesPreviewDownscale() {
        assertArrayEquals(new int[]{412, 900}, AgentSettings.canonicalSize(1080, 2358));
        assertArrayEquals(new int[]{412, 900}, AgentSettings.canonicalSize(412, 900));
        assertArrayEquals(new int[]{506, 900}, AgentSettings.canonicalSize(720, 1280));
        assertNull(AgentSettings.canonicalSize(0, 0));
        // Quad yang disimpan di ruang kanonik menghasilkan normalized string otoritatif.
        String authority = "0.000000,0.347778,0.995146,0.347778,"
                + "0.995146,0.804444,0.000000,0.804444";
        float[] full = AgentSettings.scaleNormalizedQuad(QUAD_N, 1080, 2358);
        int[] canon = AgentSettings.canonicalSize(1080, 2358);
        float[] q = AgentSettings.scaleNormalizedQuad(QUAD_N, canon[0], canon[1]);
        assertEquals(authority, AgentSettings.normalizedQuadString(q, canon[0], canon[1]));
        for (int i = 0; i < 8; i += 2) {
            assertEquals(full[i] * canon[0] / 1080f, q[i], 0.5f);
            assertEquals(full[i + 1] * canon[1] / 2358f, q[i + 1], 0.5f);
        }
    }

    @Test public void occFromBlueDeterministic64() {
        // Sintetis 64 petak sesuai klasifier kanal B produksi:
        //   B = tepi 180, tengah 100 (delta -80 → bidak hitam),
        //   W = tepi 180, tengah bergaris 120/240 (edge > 20 → bidak putih),
        //   '.' = datar 180 (delta 0, edge 0).
        int CELL = BoardDetector.CELL, GRID = BoardDetector.GRID;
        float[] b = new float[GRID * GRID];
        float[] lap = new float[GRID * GRID];
        char[] exp = ChessRules.fromFen(
                "rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR b KQkq - 0 1").board;
        for (int r = 0; r < 8; r++) {
            for (int c = 0; c < 8; c++) {
                char p = exp[r * 8 + c];
                for (int y = 0; y < CELL; y++) {
                    for (int x = 0; x < CELL; x++) {
                        int i = (r * CELL + y) * GRID + c * CELL + x;
                        boolean border = x < 3 || x >= CELL - 3 || y < 3 || y >= CELL - 3;
                        boolean inner = x >= 8 && x < CELL - 8 && y >= 8 && y < CELL - 8;
                        if (inner && p != ChessRules.EMPTY) {
                            if (Character.isUpperCase(p)) {
                                b[i] = 180f;
                                lap[i] = ((x + y) % 2 == 0) ? 60f : -60f;
                            } else {
                                b[i] = 100f;
                                lap[i] = 0f;
                            }
                        } else {
                            b[i] = 180f;
                            lap[i] = 0f;
                        }
                    }
                }
            }
        }
        BoardDetector.OccMetrics m = BoardDetector.occFromBlue(b, lap);
        char[] expected = BoardDetector.expectedOccupancy(
                ChessRules.fromFen("rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR b KQkq - 0 1"));
        assertArrayEquals(expected, m.occ);
        assertEquals(64, BoardDetector.occupancyMatch(m.occ,
                ChessRules.fromFen("rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR b KQkq - 0 1")));
        assertEquals(-80.0, m.bg[0], 0.01); // a8 = 'r' (hitam)
        assertTrue(m.dark[56] > 20.0);      // a2 = 'P' (putih)
        assertTrue(m.dark[28] < 20.0);      // e5 = kosong
    }

    @Test public void occFromBlueDarkRConfirmRejectsWarmHighlightOnWhitePiece() {
        // Kasus nyata 2026-12-29 00:49:55: raja Putih berpindah f2->e2 pada
        // petak highlight last-move; kanal B turun < -40 sehingga terbaca 'B'
        // (e2:B/., f2:./W = 62/64) → highlight-tolerant 7 dtk → HOLD → Mi17 diam.
        // Konfirmasi kanal R membedakan bidak hitam asli (gelap di R & B)
        // dari bidak putih pada highlight hangat (B turun, R tetap terang).
        int CELL = BoardDetector.CELL, GRID = BoardDetector.GRID;
        float[] b = new float[GRID * GRID];
        float[] r = new float[GRID * GRID];
        float[] lap = new float[GRID * GRID];
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                int i = y * GRID + x;
                int lx = x % CELL, ly = y % CELL;
                boolean border = lx < 3 || lx >= CELL - 3 || ly < 3 || ly >= CELL - 3;
                boolean inner = lx >= 8 && lx < CELL - 8 && ly >= 8 && ly < CELL - 8;
                b[i] = 180f; r[i] = 180f;
                if (inner) {
                    int sq = (y / CELL) * 8 + (x / CELL);
                    if (sq == 0) {           // a8: bidak hitam asli
                        b[i] = 100f; r[i] = 100f;
                    } else if (sq == 1) {    // b8: highlight hangat di atas bidak putih
                        b[i] = 100f; r[i] = 220f;
                        lap[i] = ((lx + ly) % 2 == 0) ? 60f : -60f;
                    } else if (sq == 2) {    // c8: highlight hangat di atas petak kosong
                        b[i] = 100f; r[i] = 220f;
                    }
                }
            }
        }
        BoardDetector.OccMetrics m = BoardDetector.occFromBlue(b, r, lap);
        assertEquals('B', m.occ[0]);
        assertEquals(-80.0, m.bg[0], 0.01);
        assertEquals(-80.0, m.red[0], 0.01);
        assertEquals('W', m.occ[1]);  // dulu salah 'B' (deltaB -80, edge 45)
        assertEquals('.', m.occ[2]);  // highlight kosong tetap kosong
        assertEquals('.', m.occ[3]);
        // Mode warisan (r == null) tetap identik dengan klasifier lama:
        // highlight hangat membuat bidak putih (b8) DAN petak kosong (c8)
        // sama-sama salah terbaca 'B'.
        char[] legacy = BoardDetector.occFromBlue(b, lap).occ;
        assertEquals('B', legacy[0]);
        assertEquals('B', legacy[1]);
        assertEquals('B', legacy[2]);
    }

    @Test public void occFromBlueDarkRConfirmKeepsRealBlackPawns() {
        // Regresi v1.0.57 (DARK_R_CONFIRM = -18): pion hitam nyata di d6
        // ber-deltaB=-50, deltaR=-16, edge=19 (log 01:22:46, partai MACET)
        // dan e5/c7 ber-deltaR=-16/-17 → salah kelas '.' → STB 61/64,
        // resync ditahan, agen reconnect, Mi17 diam. v1.0.58 turun ke -12:
        // pion hitam tetap 'B', highlight hangat (R=+40) tetap bukan 'B'.
        int CELL = BoardDetector.CELL, GRID = BoardDetector.GRID;
        float[] b = new float[GRID * GRID];
        float[] r = new float[GRID * GRID];
        float[] lap = new float[GRID * GRID];
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                int i = y * GRID + x;
                int lx = x % CELL, ly = y % CELL;
                boolean border = lx < 3 || lx >= CELL - 3 || ly < 3 || ly >= CELL - 3;
                boolean inner = lx >= 8 && lx < CELL - 8 && ly >= 8 && ly < CELL - 8;
                b[i] = 180f; r[i] = 180f;
                if (inner) {
                    int sq = (y / CELL) * 8 + (x / CELL);
                    if (sq == 0) {           // a8: pion hitam nyata (B=-50, R=-16, edge=18)
                        b[i] = 130f; r[i] = 164f;
                        lap[i] = 40.5f;      // 1024 * 40.5 / 2304 = 18.0
                    } else if (sq == 1) {    // b8: bidak putih pada highlight hangat
                        b[i] = 100f; r[i] = 220f;
                        lap[i] = ((lx + ly) % 2 == 0) ? 60f : -60f;
                    }
                }
            }
        }
        BoardDetector.OccMetrics m = BoardDetector.occFromBlue(b, r, lap);
        assertEquals(-50.0, m.bg[0], 0.01);
        assertEquals(-16.0, m.red[0], 0.01);
        assertEquals('B', m.occ[0]);  // -18 salah '.', -12 / 0 benar 'B'
        assertEquals('W', m.occ[1]);
    }

    @Test public void occFromBlueDarkRZeroAndDeepBKeepBlackKingUnderCheckHighlight() {
        // Regresi v1.0.58 (DARK_R_CONFIRM = -12): 2026-12-29 01:38:31 Putih
        // main f1b5 (Bb5+); Checkmate menyorot raja Hitam e8 merah →
        // deltaB=-120, deltaR=-3, edge=42. Aturan -12 salah kelas 'W'
        // (61/64 e8:W/B, b5:W/., f1:./W → opponent_move f1b5 tak pernah
        // dikirim, Mi17 diam sampai kalah timeout). v1.0.59: R < 0 atau
        // B < -90 → 'B', sedangkan bidak putih highlight hangat (B=-80,R=+40)
        // tetap bukan 'B'.
        int CELL = BoardDetector.CELL, GRID = BoardDetector.GRID;
        float[] b = new float[GRID * GRID];
        float[] r = new float[GRID * GRID];
        float[] lap = new float[GRID * GRID];
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                int i = y * GRID + x;
                int lx = x % CELL, ly = y % CELL;
                boolean inner = lx >= 8 && lx < CELL - 8 && ly >= 8 && ly < CELL - 8;
                b[i] = 180f; r[i] = 180f;
                if (inner) {
                    int sq = (y / CELL) * 8 + (x / CELL);
                    if (sq == 0) {           // a8: raja Hitam di skak (B=-120, R=-3, E=42)
                        b[i] = 60f; r[i] = 177f; lap[i] = 94.5f;
                    } else if (sq == 1) {    // b8: bidak putih highlight hangat (B=-80, R=+40, E=45)
                        b[i] = 100f; r[i] = 220f;
                        lap[i] = ((lx + ly) % 2 == 0) ? 101.25f : -101.25f;
                    } else if (sq == 2) {    // c8: bidak hitam highlight merah sangat kuat (R=+50)
                        b[i] = 60f; r[i] = 230f; lap[i] = 94.5f;
                    }
                }
            }
        }
        BoardDetector.OccMetrics m = BoardDetector.occFromBlue(b, r, lap);
        assertEquals(-120.0, m.bg[0], 0.01);
        assertEquals(-3.0, m.red[0], 0.01);
        assertEquals(42.0, m.dark[0], 0.01);
        assertEquals('B', m.occ[0]);  // -12 salah 'W', R<0 benar 'B'
        assertEquals('W', m.occ[1]);
        assertEquals('B', m.occ[2]);  // override B<-90 menang atas R>=0
    }

    @Test public void occFromBlueSoftWarmHighlightKeepsBlackRook() {
        // Regresi v1.0.62 (10:13:00): iQOO melaporkan A8D8 64/64, tetapi
        // banteng Hitam di d8 pada highlight last-move hangat lembut ber-metrik
        // deltaB=-79.8, deltaR=+0.8, edge=27 → aturan v1.0.59 (R<0 atau B<-90)
        // salah kelas 'W' (63/64 d8:W/B), resync tertahan sampai STALL 25 dtk.
        // Skor B + 0.75*R < -65 menerima -79.2 sebagai 'B'; bidak putih pada
        // highlight hangat (B=-80, R=+40 → -50) tetap 'W'.
        int CELL = BoardDetector.CELL, GRID = BoardDetector.GRID;
        float[] b = new float[GRID * GRID];
        float[] r = new float[GRID * GRID];
        float[] lap = new float[GRID * GRID];
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                int i = y * GRID + x;
                int lx = x % CELL, ly = y % CELL;
                boolean inner = lx >= 8 && lx < CELL - 8 && ly >= 8 && ly < CELL - 8;
                b[i] = 180f; r[i] = 180f;
                if (inner) {
                    int sq = (y / CELL) * 8 + (x / CELL);
                    if (sq == 0) {           // a8: banteng Hitam di d8 (B=-79.8, R=+0.8, E=27)
                        b[i] = 100.2f; r[i] = 180.8f; lap[i] = 60.75f;
                    } else if (sq == 1) {    // b8: bidak putih highlight hangat (B=-80, R=+40, E=45)
                        b[i] = 100f; r[i] = 220f;
                        lap[i] = ((lx + ly) % 2 == 0) ? 101.25f : -101.25f;
                    } else if (sq == 2) {    // c8: bidak hitam highlight hangat log (B=-87, R=+4, E=38)
                        b[i] = 93f; r[i] = 184f; lap[i] = 85.5f;
                    }
                }
            }
        }
        BoardDetector.OccMetrics m = BoardDetector.occFromBlue(b, r, lap);
        assertEquals(-79.8, m.bg[0], 0.01);
        assertEquals(0.8, m.red[0], 0.01);
        assertEquals('B', m.occ[0]);
        assertEquals('W', m.occ[1]);
        assertEquals('B', m.occ[2]);
    }
}
