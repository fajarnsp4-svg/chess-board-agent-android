package com.fajar.chessagent;

import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Regresi arah homografi kalibrasi: jendela terbaik di ruang warp (big)
 * HARUS dipetakan ke layar dengan h (big → layar), bukan inv (layar → big).
 * Koefisien diambil dari frame nyata iQOO 1080x2358 (preview 412x900).
 */
public class BoardDetectorMathTest {
    private static final double[] H_BIG_TO_SCREEN = {
        1.0218294, 0.0, -24.96183777,
        0.0, 1.02276692, 296.77099609,
        0.0, 0.0, 1.0
    };

    @Test public void mapQuadBigToScreen() {
        float[] q = BoardDetector.mapQuad(H_BIG_TO_SCREEN, 24, 16, 403);
        double[] expected = {-0.4, 313.1, 411.4, 313.1, 411.4, 725.3, -0.4, 725.3};
        for (int i = 0; i < 8; i++) {
            assertEquals("koordinat ke-" + i, expected[i], q[i], 1.0);
        }
        // Orientasi Hitam bawah: quad [TL,TR,BR,BL] + 180° → [BR,BL,TL,TR]
        float[] logical = {q[4], q[5], q[6], q[7], q[0], q[1], q[2], q[3]};
        assertArrayEquals(new float[]{
            q[4], q[5], q[6], q[7], q[0], q[1], q[2], q[3]
        }, AgentSettings.logicalCorners(q, false), 0f);
        assertEquals(logical[0], 411.4, 1.0);
        assertEquals(logical[1], 725.3, 1.0);
    }
}
