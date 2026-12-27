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
}
