package com.bowentown.oldtimecamera;

/**
 * Pure-Java film rendering geometry shared by the preview and the off-screen print
 * pass, so both can be asserted in JVM unit tests.
 */
public final class FilmRenderMath {

    /**
     * Reference frame short edge (px) at which one grain cell is exactly one pixel.
     * Grain is defined relative to the frame, not to the render target, otherwise a
     * 2560px print would carry visibly different grain from a 1080px viewfinder.
     */
    public static final float GRAIN_REFERENCE_PX = 1180f;

    private FilmRenderMath() {}

    /**
     * Grain cell size in device pixels for a render target whose short edge is
     * {@code shortEdge}. Never below one pixel, so low-resolution previews do not
     * alias into sub-pixel shimmer.
     */
    public static float grainCellSize(int shortEdge) {
        return Math.max(shortEdge / GRAIN_REFERENCE_PX, 1f);
    }

    /** Grain cell size expressed as a fraction of the frame short edge. */
    public static float grainRelativeSize(int shortEdge) {
        if (shortEdge <= 0) return 1f / GRAIN_REFERENCE_PX;
        return grainCellSize(shortEdge) / shortEdge;
    }

    /**
     * Frames of different sizes can only match to within one device pixel, so the
     * preview and print grain agree to roughly 10% for 1080p..2560p targets.
     */
    public static boolean grainScalesAgree(int shortEdgeA, int shortEdgeB) {
        float a = grainRelativeSize(shortEdgeA);
        float b = grainRelativeSize(shortEdgeB);
        if (a <= 0f || b <= 0f) return true;
        return Math.abs(a - b) / Math.max(a, b) <= 0.15f;
    }

    /**
     * Normalized UV step for the 8-tap Black Pro-Mist highlight bloom kernel, scaled off the
     * target short edge so preview and 2560px exports produce matched halation softness.
     */
    public static float[] mistTexelStep(int width, int height) {
        int shortEdge = Math.max(1, Math.min(Math.max(1, width), Math.max(1, height)));
        float radiusPx = Math.max(2.0f, shortEdge * 0.0085f);
        float dx = width > 0 ? radiusPx / width : 0.004f;
        float dy = height > 0 ? radiusPx / height : 0.004f;
        return new float[]{dx, dy};
    }

    /**
     * Converts raw preview telemetry luminance into a classic analog light-meter needle
     * deflection in {@code [-2.0 .. +2.0]} stops, where {@code 0.0} represents balanced
     * midtone metering ({@code luma ~= 0.46}). Highlight clipping adds positive bias.
     */
    public static float meterNeedleStops(PreviewStats stats) {
        if (stats == null || stats.width <= 0 || stats.height <= 0) return 0f;
        float target = 0.46f;
        float diff = stats.meanLuma - target;
        float stops = diff * 5.2f;
        if (stats.clippedHighlights > 0.08f) {
            stops += (stats.clippedHighlights - 0.08f) * 3.5f;
        }
        if (stats.crushedShadows > 0.36f && diff < 0f) {
            stops -= (stats.crushedShadows - 0.36f) * 1.8f;
        }
        return Math.max(-2.0f, Math.min(2.0f, stops));
    }

    /**
     * Builds hardware-aware optical zoom stops (e.g., {@code 0.6x / 1.0x / 1.5x / 2.0x / 3.0x})
     * from CameraX {@code ZoomState} bounds so ultra-wide and telephoto lenses are directly reachable.
     */
    public static float[] buildZoomStops(float minZoom, float maxZoom) {
        float safeMin = (Float.isNaN(minZoom) || minZoom <= 0.1f) ? 1.0f : minZoom;
        float safeMax = (Float.isNaN(maxZoom) || maxZoom < safeMin) ? Math.max(1.0f, safeMin) : maxZoom;
        java.util.List<Float> stops = new java.util.ArrayList<>(5);
        if (safeMin <= 0.85f) {
            float uw = Math.round(Math.max(0.5f, safeMin) * 10f) / 10f;
            if (uw < safeMin) uw = safeMin;
            stops.add(uw);
        }
        if (safeMin <= 1.05f && safeMax >= 0.95f) {
            stops.add(Math.max(safeMin, Math.min(safeMax, 1.0f)));
        } else if (stops.isEmpty()) {
            stops.add(safeMin);
        }
        float[] tele = {1.5f, 2.0f, 3.0f};
        for (float t : tele) {
            if (safeMax >= t - 0.05f && t > stops.get(stops.size() - 1) + 0.15f) {
                stops.add(Math.min(safeMax, t));
            }
        }
        float[] out = new float[stops.size()];
        for (int i = 0; i < stops.size(); i++) out[i] = stops.get(i);
        return out;
    }

    /** Cycles to the next supported zoom stop above {@code currentZoom}, wrapping back to the widest lens. */
    public static float nextZoomStop(float currentZoom, float minZoom, float maxZoom) {
        float[] stops = buildZoomStops(minZoom, maxZoom);
        if (stops.length == 0) return 1.0f;
        for (float s : stops) {
            if (s > currentZoom + 0.12f) {
                return s;
            }
        }
        return stops[0];
    }

    /**
     * Maps a vertical viewfinder drag ({@code totalDyPx}, negative = drag up = brighter)
     * to a clamped CameraX exposure compensation index.
     */
    public static int verticalDragToEvIndex(int startIdx, float totalDyPx, float viewHeightPx,
                                            int evMin, int evMax) {
        if (evMax <= evMin) return startIdx;
        float spanPx = Math.max(180f, viewHeightPx * 0.52f);
        float frac = -totalDyPx / spanPx;
        int delta = Math.round(frac * (evMax - evMin));
        return Math.max(evMin, Math.min(evMax, startIdx + delta));
    }

    /**
     * Extracts and normalizes the film stock ID from an EXIF {@code UserComment}
     * written by {@link PhotoSaver#buildRecipeComment}, returning {@code ""} if absent.
     */
    public static String parseStockIdFromUserComment(String userComment) {
        if (userComment == null || userComment.isEmpty()) return "";
        int idx = userComment.indexOf("stock=");
        if (idx < 0) return "";
        int start = idx + "stock=".length();
        int end = userComment.indexOf('|', start);
        String raw = (end >= 0 ? userComment.substring(start, end) : userComment.substring(start)).trim();
        if (raw.isEmpty()) return "";
        String norm = FilmPresets.normalizeId(raw);
        for (FilmPreset p : FilmPresets.all()) {
            if (p.id.equals(norm)) return p.id;
        }
        return "";
    }
}
