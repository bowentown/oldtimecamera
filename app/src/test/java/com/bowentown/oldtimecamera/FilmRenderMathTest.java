package com.bowentown.oldtimecamera;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Guards the invariant that the live preview and the developed print produce grain of the
 * same physical size. The two passes run at different resolutions, so grain must be
 * defined relative to the frame, with a one-device-pixel floor.
 */
public class FilmRenderMathTest {

    @Test
    public void grainNeverFallsBelowOneDevicePixel() {
        assertEquals(1f, FilmRenderMath.grainCellSize(480), 1e-4f);
        assertEquals(1f, FilmRenderMath.grainCellSize(720), 1e-4f);
        assertEquals(1f, FilmRenderMath.grainCellSize(1080), 1e-4f);
        assertEquals(2560f / 1180f, FilmRenderMath.grainCellSize(2560), 1e-4f);
        assertEquals(1f / 1180f, FilmRenderMath.grainRelativeSize(1180), 1e-6f);
        assertEquals(1f / 1180f, FilmRenderMath.grainRelativeSize(0), 1e-6f);
    }

    @Test
    public void previewAndPrintGrainAgreeWithinOneDevicePixel() {
        // A 1080p viewfinder and a 2560px print must land within ~10% of each other.
        assertTrue(FilmRenderMath.grainScalesAgree(1080, 2560));
        assertTrue(FilmRenderMath.grainScalesAgree(1440, 1920));
        assertTrue(FilmRenderMath.grainScalesAgree(1920, 2560));
        // Identical targets are trivially identical.
        assertEquals(FilmRenderMath.grainRelativeSize(1920),
                FilmRenderMath.grainRelativeSize(1920), 0f);
        // A deliberately tiny preview cannot match a huge print, and we must notice.
        assertFalse(FilmRenderMath.grainScalesAgree(360, 4096));
    }

    @Test
    public void zoomStops_includeUltrawideAndTelephotoWhenSupported() {
        float[] multiLens = FilmRenderMath.buildZoomStops(0.6f, 5.0f);
        assertEquals(5, multiLens.length);
        assertEquals(0.6f, multiLens[0], 0.01f);
        assertEquals(1.0f, multiLens[1], 0.01f);
        assertEquals(1.5f, multiLens[2], 0.01f);
        assertEquals(2.0f, multiLens[3], 0.01f);
        assertEquals(3.0f, multiLens[4], 0.01f);

        assertEquals(1.0f, FilmRenderMath.nextZoomStop(0.6f, 0.6f, 5.0f), 0.01f);
        assertEquals(3.0f, FilmRenderMath.nextZoomStop(2.0f, 0.6f, 5.0f), 0.01f);
        assertEquals(0.6f, FilmRenderMath.nextZoomStop(3.0f, 0.6f, 5.0f), 0.01f);

        // Front / single-lens camera without ultra-wide or 3x telephoto stays clean.
        float[] singleLens = FilmRenderMath.buildZoomStops(1.0f, 2.0f);
        assertEquals(3, singleLens.length);
        assertEquals(1.0f, singleLens[0], 0.01f);
        assertEquals(2.0f, singleLens[2], 0.01f);
    }

    @Test
    public void verticalDragToEvIndex_mapsUpwardDragToBrighterAndClamps() {
        assertEquals(0, FilmRenderMath.verticalDragToEvIndex(0, 0f, 1000f, -6, 6));
        assertTrue(FilmRenderMath.verticalDragToEvIndex(0, -260f, 1000f, -6, 6) > 0);
        assertTrue(FilmRenderMath.verticalDragToEvIndex(0, 260f, 1000f, -6, 6) < 0);
        assertEquals(6, FilmRenderMath.verticalDragToEvIndex(0, -1500f, 1000f, -6, 6));
        assertEquals(-6, FilmRenderMath.verticalDragToEvIndex(0, 1500f, 1000f, -6, 6));
    }

    @Test
    public void parseStockIdFromUserComment_extractsAndNormalizesLegacyIds() {
        assertEquals("kd100", FilmRenderMath.parseStockIdFromUserComment(
                "OTC|stock=kd100|grain=normal|leak=on|roll=01|frame=04|rot=000"));
        assertEquals("fxn400", FilmRenderMath.parseStockIdFromUserComment(
                "OTC|stock=coolcast400|grain=boost|leak=off"));
        assertEquals("hardbw400", FilmRenderMath.parseStockIdFromUserComment(
                "OTC|stock=softbw400|roll=02"));
        assertEquals("", FilmRenderMath.parseStockIdFromUserComment("no stock here"));
        assertEquals("", FilmRenderMath.parseStockIdFromUserComment(null));
    }
}
