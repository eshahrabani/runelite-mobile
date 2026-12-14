package org.runelite.mobile.bridge;

/**
 * The portrait native HUD publisher: the asset-dex renderer writes the current
 * frame's display-to-source widget mappings here and the app-dex touch path reads
 * them. All coordinates are in the client frame's pixel space; every mapping is
 * an axis-aligned source rect and destination rect pair (four ints each).
 *
 * <p>Entries are ordered by hit-test priority: an open context menu first, then
 * tabs, then content tiles. The layout object is immutable and published by a
 * single volatile write, so the UI thread can map touches while the client thread
 * renders the next frame.
 */
public final class PortraitBridge {
    private PortraitBridge() {
    }

    private static final class Layout {
        final int[] dst;
        final int[] src;

        Layout(int[] dst, int[] src) {
            this.dst = dst;
            this.src = src;
        }
    }

    private static volatile Layout layout;

    /** Publishes the frame's mapping (flat quads, see class comment). */
    public static void setLayout(int[] dst, int[] src) {
        if (dst == null || src == null || dst.length < 4 || src.length < 4) {
            layout = null;
            return;
        }
        layout = new Layout(dst, src);
    }

    /** Removes the native layout (portrait inactive, unavailable or not rebuilt yet). */
    public static void clearLayout() {
        layout = null;
    }

    public static boolean isActive() {
        return layout != null;
    }

    /** True if the frame point falls in any mapped destination rect. */
    public static boolean inside(int x, int y) {
        Layout l = layout;
        if (l == null) {
            return false;
        }
        int[] d = l.dst;
        for (int i = 0; i + 3 < d.length; i += 4) {
            int w = d[i + 2], h = d[i + 3];
            if (w > 0 && h > 0 && x >= d[i] && x < d[i] + w && y >= d[i + 1] && y < d[i + 1] + h) {
                return true;
            }
        }
        return false;
    }

    /**
     * Maps a display/frame point to the client frame pixel it represents. Returns
     * false (leaving {@code out} untouched) when the point is outside every mapped
     * destination rect.
     */
    public static boolean mapPoint(int x, int y, int[] out) {
        Layout l = layout;
        if (l == null) {
            return false;
        }
        int[] d = l.dst, s = l.src;
        for (int i = 0; i + 3 < d.length && i + 3 < s.length; i += 4) {
            int dx = d[i], dy = d[i + 1], dw = d[i + 2], dh = d[i + 3];
            if (dw <= 0 || dh <= 0 || x < dx || x >= dx + dw || y < dy || y >= dy + dh) {
                continue;
            }
            int sx = s[i], sy = s[i + 1], sw = s[i + 2], sh = s[i + 3];
            if (sw <= 0 || sh <= 0) {
                continue;
            }
            int mx = sx + (int) ((long) (x - dx) * sw / dw);
            int my = sy + (int) ((long) (y - dy) * sh / dh);
            out[0] = Math.max(sx, Math.min(sx + sw - 1, mx));
            out[1] = Math.max(sy, Math.min(sy + sh - 1, my));
            return true;
        }
        return false;
    }

    /**
     * Maps a point, clamping it to the nearest mapped destination rect when it is
     * outside every entry (used for a gesture that starts in the world and reaches
     * the HUD band, so its release can never become a world click).
     */
    public static void mapPointClamped(int x, int y, int[] out) {
        if (mapPoint(x, y, out)) {
            return;
        }
        Layout l = layout;
        if (l == null) {
            return;
        }
        int[] d = l.dst, s = l.src;
        long bestDist = Long.MAX_VALUE;
        int bestI = -1, bestX = 0, bestY = 0;
        for (int i = 0; i + 3 < d.length && i + 3 < s.length; i += 4) {
            int dx = d[i], dy = d[i + 1], dw = d[i + 2], dh = d[i + 3];
            int sx = s[i], sy = s[i + 1], sw = s[i + 2], sh = s[i + 3];
            if (dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0) {
                continue;
            }
            int cx = Math.max(dx, Math.min(dx + dw - 1, x));
            int cy = Math.max(dy, Math.min(dy + dh - 1, y));
            long ddx = cx - x, ddy = cy - y;
            long dist = ddx * ddx + ddy * ddy;
            if (dist < bestDist) {
                bestDist = dist;
                bestI = i;
                bestX = cx;
                bestY = cy;
            }
        }
        if (bestI < 0) {
            return;
        }
        int dx = d[bestI], dy = d[bestI + 1], dw = d[bestI + 2], dh = d[bestI + 3];
        int sx = s[bestI], sy = s[bestI + 1], sw = s[bestI + 2], sh = s[bestI + 3];
        int mx = sx + (int) ((long) (bestX - dx) * sw / dw);
        int my = sy + (int) ((long) (bestY - dy) * sh / dh);
        out[0] = Math.max(sx, Math.min(sx + sw - 1, mx));
        out[1] = Math.max(sy, Math.min(sy + sh - 1, my));
    }
}
