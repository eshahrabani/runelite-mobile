package org.runelite.mobile.asset;

import java.awt.Rectangle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.FontTypeFace;
import net.runelite.api.IndexDataBase;
import net.runelite.api.MenuEntry;
import net.runelite.api.SpritePixels;
import net.runelite.api.widgets.Widget;
import org.runelite.mobile.bridge.PortraitBridge;

/**
 * Native reconstruction of the portrait HUD band (Chat and Side panel).
 *
 * <p>The chatbox is redrawn from its live widget tree at native canvas resolution
 * using the client's own font rasteriser and sprite cache. The side panel is
 * reconstructed as a responsive layout: its tab buttons become a single touch row
 * and the active interface's visible components are re-flowed into the wide band;
 * each component's pixels come from the client's own rendered frame (so models,
 * fonts, sprites, hover/alt states and plugin overlays keep exact visual parity).
 * Every mapped destination rect is published to {@link PortraitBridge} with its
 * source rect in client-frame coordinates, so existing touch forwarding still
 * drives the hidden native widgets and context menus.
 */
public final class PortraitUiRenderer {
    private static final int GROUP_CHAT = 162;
    private static final int GROUP_VIEWPORT = 161;
    private static final int CHAT_ROOT_CHILD = 0;
    private static final int MAX_DEPTH = 32;

    private PortraitUiRenderer() {
    }

    // ── Client-internal resources (resolved once per client classloader) ──
    private static ClassLoader sLoader;
    private static Field fZkAu, fZkAk, fZkAs, fZkAr, fZkAv, fZkAd, fZkAe;
    private static Method mZkDb;
    private static Object sJr;
    private static Method mAltAo;
    private static Field fAltText, fAltColor, fAltSprite, fAltHoverColor, fHoverColor;
    private static Field fTruncate;
    private static boolean sAltBroken;
    private static boolean sFailureLogged;

    // ── Asset caches (asset-dex static state is per client classloader) ──
    private static final Map<Integer, SpriteData> sSprites = new HashMap<>();
    private static final Map<TextKey, TextTile> sTexts =
        new LinkedHashMap<TextKey, TextTile>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<TextKey, TextTile> eldest) {
                return size() > 512;
            }
        };
    private static int[] sTextScratch = new int[0];
    /** Last clean side-panel pixels, so an open context menu is not baked into the tiles. */
    private static int[] sCleanSidePixels;
    private static int sCleanSideX, sCleanSideY, sCleanSideW, sCleanSideH;
    /** Last clean chatbox pixels, same purpose for chat fallbacks/redraws. */
    private static int[] sCleanChatPixels;
    private static int sCleanChatX, sCleanChatY, sCleanChatW, sCleanChatH;
    /** Cached viewport child hosting the nested chatbox interface (161:96 on 1.13.x). */
    private static int sChatHostChild = -1;

    public static final class SpriteData {
        final int width, height, offsetX, offsetY;
        final int[] pixels;

        SpriteData(int width, int height, int offsetX, int offsetY, int[] pixels) {
            this.width = width;
            this.height = height;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.pixels = pixels;
        }
    }

    private static final class TextKey {
        final int fontId;
        final String text;
        final int color, shadow, alpha, xAlign, yAlign, lineHeight, width, height;
        final boolean truncate;

        TextKey(int fontId, String text, int color, int shadow, int alpha, int xAlign,
                int yAlign, int lineHeight, int width, int height, boolean truncate) {
            this.fontId = fontId;
            this.text = text;
            this.color = color;
            this.shadow = shadow;
            this.alpha = alpha;
            this.xAlign = xAlign;
            this.yAlign = yAlign;
            this.lineHeight = lineHeight;
            this.width = width;
            this.height = height;
            this.truncate = truncate;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof TextKey)) return false;
            TextKey k = (TextKey) o;
            return fontId == k.fontId && color == k.color && shadow == k.shadow
                && alpha == k.alpha && xAlign == k.xAlign && yAlign == k.yAlign
                && lineHeight == k.lineHeight && width == k.width && height == k.height
                && truncate == k.truncate && text.equals(k.text);
        }

        @Override
        public int hashCode() {
            int h = fontId;
            h = 31 * h + text.hashCode();
            h = 31 * h + color;
            h = 31 * h + shadow;
            h = 31 * h + alpha;
            h = 31 * h + xAlign;
            h = 31 * h + yAlign;
            h = 31 * h + lineHeight;
            h = 31 * h + width;
            h = 31 * h + height;
            h = 31 * h + (truncate ? 1 : 0);
            return h;
        }
    }

    private static final class TextTile {
        final int width, height;
        final int[] pixels;

        TextTile(int width, int height, int[] pixels) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }
    }

    private static final class R {
        final int x, y, w, h;

        R(int x, int y, int w, int h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        int right() {
            return x + w;
        }

        int bottom() {
            return y + h;
        }

        boolean same(R o) {
            return x == o.x && y == o.y && w == o.w && h == o.h;
        }
    }

    private static R rectOf(Widget w) {
        if (w == null) return null;
        try {
            Rectangle r = w.getBounds();
            if (r == null || r.width <= 0 || r.height <= 0) return null;
            return new R(r.x, r.y, r.width, r.height);
        } catch (Throwable t) {
            return null;
        }
    }

    private static R intersect(R a, R b) {
        if (a == null || b == null) return null;
        int x0 = Math.max(a.x, b.x), y0 = Math.max(a.y, b.y);
        int x1 = Math.min(a.right(), b.right()), y1 = Math.min(a.bottom(), b.bottom());
        if (x1 <= x0 || y1 <= y0) return null;
        return new R(x0, y0, x1 - x0, y1 - y0);
    }

    private static R clipFrame(R r, int frameW, int frameH) {
        if (r == null) return null;
        int x0 = Math.max(0, r.x), y0 = Math.max(0, r.y);
        int x1 = Math.min(frameW, r.right()), y1 = Math.min(frameH, r.bottom());
        if (x1 <= x0 || y1 <= y0) return null;
        return new R(x0, y0, x1 - x0, y1 - y0);
    }

    private static long area(R r) {
        return r == null ? 0L : (long) r.w * r.h;
    }

    // ── Reflection setup ──
    private static synchronized void init(Client client) {
        ClassLoader cl = client.getClass().getClassLoader();
        if (sLoader == cl) {
            return;
        }
        sLoader = cl;
        sSprites.clear();
        sTexts.clear();
        sTextScratch = new int[0];
        sCleanSidePixels = null;
        sCleanSideX = sCleanSideY = sCleanSideW = sCleanSideH = 0;
        sCleanChatPixels = null;
        sCleanChatX = sCleanChatY = sCleanChatW = sCleanChatH = 0;
        sChatHostChild = -1;
        sAltBroken = false;
        sFailureLogged = false;
        sJr = null;
        mAltAo = null;
        fAltText = fAltColor = fAltSprite = fAltHoverColor = fHoverColor = fTruncate = null;
        try {
            Class<?> zk = Class.forName("zk", true, cl);
            fZkAu = field(zk, "au");
            fZkAk = field(zk, "ak");
            fZkAs = field(zk, "as");
            fZkAr = field(zk, "ar");
            fZkAv = field(zk, "av");
            fZkAd = field(zk, "ad");
            fZkAe = field(zk, "ae");
            mZkDb = zk.getMethod("db", int.class, int.class, int.class, int.class);
        } catch (Throwable t) {
            fZkAu = null;
        }
        try {
            Class<?> lw = Class.forName("lw", true, cl);
            fAltText = field(lw, "es");
            fAltColor = field(lw, "cj");
            fAltSprite = field(lw, "dg");
            fAltHoverColor = field(lw, "cv");
            fHoverColor = field(lw, "cq");
            fTruncate = field(lw, "ha");
        } catch (Throwable ignored) {
        }
        try {
            Class<?> mj = Class.forName("mj", true, cl);
            Field cb = field(mj, "cb");
            Object gh = cb.get(null);
            if (gh != null) {
                Field at = field(gh.getClass(), "at");
                sJr = at.get(gh);
                Class<?> jz = Class.forName("jz", true, cl);
                for (Method m : jz.getDeclaredMethods()) {
                    if (m.getName().equals("ao") && m.getParameterCount() == 3
                        && m.getReturnType() == boolean.class) {
                        m.setAccessible(true);
                        mAltAo = m;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            sAltBroken = true;
        }
    }

    private static Field field(Class<?> c, String name) throws Throwable {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static boolean altState(Widget w) {
        if (sAltBroken || mAltAo == null || sJr == null) {
            return false;
        }
        try {
            Object v = mAltAo.invoke(null, w, sJr, 1069286873);
            return Boolean.TRUE.equals(v);
        } catch (Throwable t) {
            sAltBroken = true;
            return false;
        }
    }

    private static boolean truncate(Widget w) {
        if (fTruncate == null) return false;
        try {
            return fTruncate.getBoolean(w);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int intField(Field f, Widget w, int fallback) {
        if (f == null) return fallback;
        try {
            return f.getInt(w);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static String altText(Widget w, boolean alt) {
        String base = w.getText();
        if (!alt || fAltText == null) return base;
        try {
            Object v = fAltText.get(w);
            if (v instanceof String) {
                String s = (String) v;
                if (!s.isEmpty()) return s;
            }
        } catch (Throwable ignored) {
        }
        return base;
    }

    private static int colorOf(Widget w, boolean alt, boolean hovered, boolean text) {
        int base = w.getTextColor();
        if (alt) {
            int c = intField(fAltColor, w, base);
            if (hovered) {
                int hc = intField(fAltHoverColor, w, 0);
                if (hc != 0) return hc;
            }
            return c;
        }
        if (hovered) {
            int hc = intField(fHoverColor, w, 0);
            if (hc != 0) return hc;
        }
        return base;
    }

    private static boolean hovered(Client client, Widget w) {
        try {
            return client.getSelectedWidget() == w;
        } catch (Throwable t) {
            return false;
        }
    }

    private static SpriteData sprite(Client client, Widget w, int spriteId) {
        if (spriteId < 0) return null;
        try {
            SpritePixels sp = null;
            Map<Integer, SpritePixels> wo = client.getWidgetSpriteOverrides();
            if (wo != null) sp = wo.get(w.getId());
            if (sp == null) {
                Map<Integer, SpritePixels> so = client.getSpriteOverrides();
                if (so != null) sp = so.get(spriteId);
            }
            if (sp != null) {
                return new SpriteData(sp.getWidth(), sp.getHeight(), sp.getOffsetX(),
                    sp.getOffsetY(), sp.getPixels());
            }
        } catch (Throwable ignored) {
        }
        SpriteData cached = sSprites.get(spriteId);
        if (cached != null) return cached;
        try {
            IndexDataBase idx = client.getIndexSprites();
            SpritePixels[] arr = client.getSprites(idx, spriteId, 0);
            if (arr != null) {
                for (SpritePixels sp : arr) {
                    if (sp != null) {
                        SpriteData sd = new SpriteData(sp.getWidth(), sp.getHeight(),
                            sp.getOffsetX(), sp.getOffsetY(), sp.getPixels());
                        if (sSprites.size() < 1024) {
                            sSprites.put(spriteId, sd);
                        }
                        return sd;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ── Text rasterisation through the client's own font/rasterizer ──
    private static final class RasterState {
        Object au;
        int ak, as, ar, av, ad, ae;
    }

    private static RasterState saveRaster() {
        if (fZkAu == null) return null;
        try {
            RasterState st = new RasterState();
            st.au = fZkAu.get(null);
            st.ak = fZkAk.getInt(null);
            st.as = fZkAs.getInt(null);
            st.ar = fZkAr.getInt(null);
            st.av = fZkAv.getInt(null);
            st.ad = fZkAd.getInt(null);
            st.ae = fZkAe.getInt(null);
            return st;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void restoreRaster(RasterState st) {
        if (st == null || fZkAu == null) return;
        try {
            fZkAu.set(null, st.au);
            fZkAk.setInt(null, st.ak);
            fZkAs.setInt(null, st.as);
            fZkAr.setInt(null, st.ar);
            fZkAv.setInt(null, st.av);
            fZkAd.setInt(null, st.ad);
            fZkAe.setInt(null, st.ae);
        } catch (Throwable ignored) {
        }
    }

    private static TextTile textTile(FontTypeFace font, TextKey key) {
        if (font == null || key.width <= 0 || key.height <= 0 || fZkAu == null || mZkDb == null) {
            return null;
        }
        TextTile cached = sTexts.get(key);
        if (cached != null) return cached;
        int need = key.width * key.height;
        if (sTextScratch.length < need) sTextScratch = new int[need];
        Arrays.fill(sTextScratch, 0, need, 0);
        try {
            fZkAu.set(null, sTextScratch);
            fZkAk.setInt(null, key.width);
            fZkAs.setInt(null, key.height);
            mZkDb.invoke(null, 0, 0, key.width, key.height);
            font.drawWidgetText(key.text, 0, 0, key.width, key.height, key.color,
                key.shadow, key.alpha, key.xAlign, key.yAlign, key.lineHeight, key.truncate);
            TextTile tile = new TextTile(key.width, key.height,
                Arrays.copyOf(sTextScratch, need));
            sTexts.put(key, tile);
            return tile;
        } catch (Throwable t) {
            return null;
        }
    }

    // ── Public entry point ──
    public static boolean render(Client client, int[] source, int frameW, int frameH,
                                 int bandTop, int contentTop, int tab, int[] sideRect,
                                 int[] out) {
        if (client == null || source == null || out == null || frameW <= 0 || frameH <= 0
            || contentTop <= 0 || contentTop >= frameH) {
            PortraitBridge.clearLayout();
            return false;
        }
        int outH = frameH - contentTop;
        if (out.length < frameW * outH || source.length < frameW * frameH) {
            PortraitBridge.clearLayout();
            return false;
        }
        init(client);
        Renderer r = new Renderer(client, source, out, frameW, frameH, bandTop, contentTop,
            outH, sideRect);
        try {
            boolean ok = tab == 0 ? r.renderChat() : r.renderSide();
            if (!ok) {
                PortraitBridge.clearLayout();
                return false;
            }
            r.renderMenu();
            r.publish();
            return true;
        } catch (Throwable t) {
            PortraitBridge.clearLayout();
            if (!sFailureLogged) {
                sFailureLogged = true;
                System.err.println("PortraitUiRenderer failed: " + t);
                t.printStackTrace();
            }
            return false;
        } finally {
            r.restoreRaster();
        }
    }

    // ── One frame's renderer ──
    private static final class Renderer {
        final Client client;
        final int[] source;
        final int[] out;
        final int frameW, frameH, bandTop, contentTop, outH;
        final int[] sideRectArr;
        final R content;
        final R sidePanel;
        final List<R> mappedDst = new ArrayList<>();
        final List<R> mappedSrc = new ArrayList<>();
        int[] sideSource;
        int sideSourceW, sideSourceH, sideSourceX, sideSourceY;
        R chatSource;
        int[] chatSourcePixels;
        int chatSourceW, chatSourceH, chatSourceX, chatSourceY;
        int drawnLeaves;
        IdentityHashMap<Widget, Boolean> drawnWidgets;
        RasterState rasterState;
        boolean rasterSaved;

        Renderer(Client client, int[] source, int[] out, int frameW, int frameH,
                 int bandTop, int contentTop, int outH, int[] sideRect) {
            this.client = client;
            this.source = source;
            this.out = out;
            this.frameW = frameW;
            this.frameH = frameH;
            this.bandTop = bandTop;
            this.contentTop = contentTop;
            this.outH = outH;
            this.content = new R(0, contentTop, frameW, outH);
            this.sideRectArr = sideRect;
            this.sidePanel = sideRect != null && sideRect.length >= 4
                ? new R(sideRect[0], sideRect[1], sideRect[2], sideRect[3]) : null;
            this.sideSource = source;
            this.sideSourceW = frameW;
            this.sideSourceH = frameH;
            this.chatSourcePixels = source;
            this.chatSourceW = frameW;
            this.chatSourceH = frameH;
            Arrays.fill(out, 0, frameW * outH, 0xFF000000);
        }

        void saveRasterOnce() {
            if (!rasterSaved) {
                rasterSaved = true;
                rasterState = saveRaster();
            }
        }

        void restoreRaster() {
            if (rasterSaved) {
                PortraitUiRenderer.restoreRaster(rasterState);
                rasterSaved = false;
            }
        }

        void publish() {
            int n = mappedDst.size();
            int[] dst = new int[n * 4];
            int[] src = new int[n * 4];
            for (int i = 0; i < n; i++) {
                R d = mappedDst.get(i), s = mappedSrc.get(i);
                dst[i * 4] = d.x;
                dst[i * 4 + 1] = d.y;
                dst[i * 4 + 2] = d.w;
                dst[i * 4 + 3] = d.h;
                src[i * 4] = s.x;
                src[i * 4 + 1] = s.y;
                src[i * 4 + 2] = s.w;
                src[i * 4 + 3] = s.h;
            }
            PortraitBridge.setLayout(dst, src);
        }

        void addMapping(R target, R sourceRect) {
            if (target == null || sourceRect == null || target.w <= 0 || target.h <= 0
                || sourceRect.w <= 0 || sourceRect.h <= 0) {
                return;
            }
            mappedDst.add(target);
            mappedSrc.add(sourceRect);
        }

        void prependMapping(R target, R sourceRect) {
            if (target == null || sourceRect == null || target.w <= 0 || target.h <= 0
                || sourceRect.w <= 0 || sourceRect.h <= 0) {
                return;
            }
            mappedDst.add(0, target);
            mappedSrc.add(0, sourceRect);
        }

        // ── Pixel primitives (all coordinates in frame space) ──
        private int idx(int x, int y) {
            return (y - contentTop) * frameW + x;
        }

        private static int blend(int dst, int rgb, int alpha) {
            if (alpha <= 0) return dst;
            if (alpha >= 255) return 0xFF000000 | (rgb & 0xFFFFFF);
            int dr = (dst >> 16) & 0xFF, dg = (dst >> 8) & 0xFF, db = dst & 0xFF;
            int sr = (rgb >> 16) & 0xFF, sg = (rgb >> 8) & 0xFF, sb = rgb & 0xFF;
            int r = (sr * alpha + dr * (255 - alpha) + 127) / 255;
            int g = (sg * alpha + dg * (255 - alpha) + 127) / 255;
            int b = (sb * alpha + db * (255 - alpha) + 127) / 255;
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        void fillRect(R r, int rgb, int alpha, R clip) {
            if (r == null) return;
            R q = intersect(r, clip);
            if (q == null) return;
            q = clipFrame(q, frameW, frameH);
            if (q == null) return;
            int y0 = Math.max(q.y, contentTop), y1 = Math.min(q.bottom(), frameH);
            int x0 = Math.max(q.x, 0), x1 = Math.min(q.right(), frameW);
            if (x0 >= x1 || y0 >= y1) return;
            for (int y = y0; y < y1; y++) {
                int row = idx(x0, y);
                for (int x = x0; x < x1; x++, row++) {
                    out[row] = blend(out[row], rgb, alpha);
                }
            }
        }

        void outlineRect(R r, int thickness, int rgb, int alpha, R clip) {
            if (r == null) return;
            int t = Math.max(1, thickness);
            fillRect(new R(r.x, r.y, r.w, t), rgb, alpha, clip);
            fillRect(new R(r.x, r.bottom() - t, r.w, t), rgb, alpha, clip);
            fillRect(new R(r.x, r.y + t, t, Math.max(0, r.h - 2 * t)), rgb, alpha, clip);
            fillRect(new R(r.right() - t, r.y + t, t, Math.max(0, r.h - 2 * t)), rgb, alpha, clip);
        }

        /** Blits opaque client-frame pixels (nearest-neighbour) from src to dst. */
        void blitFrameCrop(R src, R dst, R clip) {
            blitCrop(source, frameW, frameH, 0, 0, src, dst, clip);
        }

        /** Blits a side-panel crop from the clean side source (menu pixels excluded). */
        void blitSideCrop(R src, R dst, R clip) {
            blitCrop(sideSource, sideSourceW, sideSourceH, sideSourceX, sideSourceY,
                src, dst, clip);
        }

        /** Blits a chat crop from the clean chat source (menu pixels excluded). */
        void blitChatCrop(R src, R dst, R clip) {
            blitCrop(chatSourcePixels, chatSourceW, chatSourceH, chatSourceX, chatSourceY,
                src, dst, clip);
        }

        void blitCrop(int[] arr, int arrW, int arrH, int originX, int originY,
                      R src, R dst, R clip) {
            if (src == null || dst == null) return;
            R q = intersect(dst, clip);
            if (q == null) return;
            q = clipFrame(q, frameW, frameH);
            if (q == null) return;
            R valid = new R(originX, originY, arrW, arrH);
            R srcClip = intersect(src, valid);
            if (srcClip == null) return;
            int y0 = Math.max(q.y, contentTop), y1 = Math.min(q.bottom(), frameH);
            int x0 = Math.max(q.x, 0), x1 = Math.min(q.right(), frameW);
            for (int y = y0; y < y1; y++) {
                int sy = srcClip.y + (int) ((long) (y - dst.y) * srcClip.h / dst.h);
                int syIdx = sy - originY;
                if (syIdx < 0 || syIdx >= arrH) continue;
                int srow = syIdx * arrW;
                int drow = idx(x0, y);
                for (int x = x0; x < x1; x++, drow++) {
                    int sx = srcClip.x + (int) ((long) (x - dst.x) * srcClip.w / dst.w);
                    int sxIdx = sx - originX;
                    if (sxIdx < 0 || sxIdx >= arrW) continue;
                    out[drow] = 0xFF000000 | arr[srow + sxIdx];
                }
            }
        }

        /**
         * Blits a raw sprite (0 = transparent, else opaque 0xRRGGBB) into dst,
         * scaling nearest-neighbour and applying optional flips/opacity.
         */
        void blitSprite(int[] pixels, int sw, int sh, R dst, R clip, int alpha,
                        boolean flipH, boolean flipV) {
            if (pixels == null || sw <= 0 || sh <= 0 || dst == null) return;
            R q = intersect(dst, clip);
            if (q == null) return;
            q = clipFrame(q, frameW, frameH);
            if (q == null) return;
            int y0 = Math.max(q.y, contentTop), y1 = Math.min(q.bottom(), frameH);
            int x0 = Math.max(q.x, 0), x1 = Math.min(q.right(), frameW);
            for (int y = y0; y < y1; y++) {
                int sy = (int) ((long) (y - dst.y) * sh / dst.h);
                if (flipV) sy = sh - 1 - sy;
                if (sy < 0 || sy >= sh) continue;
                int srow = sy * sw;
                int drow = idx(x0, y);
                for (int x = x0; x < x1; x++, drow++) {
                    int sx = (int) ((long) (x - dst.x) * sw / dst.w);
                    if (flipH) sx = sw - 1 - sx;
                    if (sx < 0 || sx >= sw) continue;
                    int p = pixels[srow + sx];
                    if (p == 0) continue;
                    out[drow] = blend(out[drow], p, alpha);
                }
            }
        }

        /** Blits ARGB text tile pixels, skipping transparent pixels. */
        void blitArgbScaled(int[] pixels, int sw, int sh, R dst, R clip, int alpha) {
            if (pixels == null || sw <= 0 || sh <= 0 || dst == null) return;
            R q = intersect(dst, clip);
            if (q == null) return;
            q = clipFrame(q, frameW, frameH);
            if (q == null) return;
            int y0 = Math.max(q.y, contentTop), y1 = Math.min(q.bottom(), frameH);
            int x0 = Math.max(q.x, 0), x1 = Math.min(q.right(), frameW);
            for (int y = y0; y < y1; y++) {
                int sy = (int) ((long) (y - dst.y) * sh / dst.h);
                if (sy < 0 || sy >= sh) continue;
                int srow = sy * sw;
                int drow = idx(x0, y);
                for (int x = x0; x < x1; x++, drow++) {
                    int sx = (int) ((long) (x - dst.x) * sw / dst.w);
                    if (sx < 0 || sx >= sw) continue;
                    int p = pixels[srow + sx];
                    int a = (p >>> 24) & 0xFF;
                    if (a == 0) continue;
                    int eff = a * alpha / 255;
                    if (eff <= 0) continue;
                    if (eff >= 255) {
                        out[drow] = 0xFF000000 | (p & 0xFFFFFF);
                    } else {
                        out[drow] = blend(out[drow], p, eff);
                    }
                }
            }
        }

        // ── Chat: native widget-tree render ──
        boolean renderChat() {
            Widget root;
            try {
                root = client.getWidget(GROUP_CHAT, CHAT_ROOT_CHILD);
            } catch (Throwable t) {
                return false;
            }
            R src = rectOf(root);
            if (src == null) return false;
            src = intersect(src, new R(0, 0, frameW, frameH));
            if (src == null) return false;
            float s = Math.min(content.w / (float) src.w, content.h / (float) src.h);
            if (!(s > 0f)) return false;
            int tw = Math.max(1, Math.round(src.w * s));
            int th = Math.max(1, Math.round(src.h * s));
            int tx = content.x + (content.w - tw) / 2;
            int ty = content.y + (content.h - th) / 2;
            R target = new R(tx, ty, tw, th);
            chatSource = src;
            prepareChatSource(src);
            Xform xf = new Xform(s, s, tx - src.x * s, ty - src.y * s);
            drawnWidgets = new IdentityHashMap<>();
            int before = drawnLeaves;
            try {
                saveRasterOnce();
                // The nested chatbox interface is hosted by a viewport child (161:96);
                // its nested children are the group-162 top-level widgets. Prefer those
                // so both the normal tree and a flattened/sibling layout render, with
                // the identity map preventing duplicate draws when they overlap root.
                Widget[] tops = null;
                Widget host = findChatHost(src);
                if (host != null) {
                    try {
                        tops = host.getNestedChildren();
                    } catch (Throwable ignored) {
                        tops = null;
                    }
                }
                if (tops != null && tops.length > 0) {
                    for (Widget top : tops) {
                        if (top != null) drawWidget(top, xf, target, 0);
                    }
                } else {
                    drawWidget(root, xf, target, 0);
                }
                if (drawnLeaves == before) {
                    // The widget API exposed no drawable descendants (e.g. a flattened
                    // nested interface or children hidden from the API). Show the client's
                    // own rendered chatbox in the uniformly scaled target instead of a
                    // blank band. Do not mix this with a native overlay: independent
                    // nearest-neighbour rounding would double edges by a pixel.
                    blitChatCrop(src, target, content);
                }
            } catch (Throwable t) {
                return false;
            }
            addMapping(target, src);
            return true;
        }

        final class Xform {
            final float sx, sy, tx, ty;

            Xform(float sx, float sy, float tx, float ty) {
                this.sx = sx;
                this.sy = sy;
                this.tx = tx;
                this.ty = ty;
            }

            R map(R s) {
                int x = Math.round(tx + s.x * sx);
                int y = Math.round(ty + s.y * sy);
                int w = Math.max(1, Math.round(s.w * sx));
                int h = Math.max(1, Math.round(s.h * sy));
                return new R(x, y, w, h);
            }
        }

        void drawWidget(Widget w, Xform xf, R clip, int depth) {
            if (w == null || depth > MAX_DEPTH) return;
            if (drawnWidgets != null && drawnWidgets.put(w, Boolean.TRUE) != null) return;
            boolean selfHidden;
            try {
                selfHidden = w.isSelfHidden();
            } catch (Throwable t) {
                return;
            }
            if (selfHidden) return;
            R src = rectOf(w);
            if (src == null) return;
            R dst = xf.map(src);
            if (intersect(dst, clip) == null) return;
            boolean alt = altState(w);
            int type = w.getType();
            int ct = w.getContentType();
            if (type == 0) {
                if (ct != 0) {
                    blitChatCrop(src, dst, clip);
                    drawnLeaves++;
                    return;
                }
                R childClip = intersect(clip, dst);
                if (childClip == null) return;
                drawChildren(w, xf, childClip, depth + 1);
                return;
            }
            switch (type) {
                case 3:
                    drawRectangle(w, alt, xf, dst, clip);
                    drawnLeaves++;
                    break;
                case 4:
                    drawText(w, alt, xf, dst, clip);
                    drawnLeaves++;
                    break;
                case 5:
                    if (!drawGraphic(w, alt, xf, src, dst, clip)) {
                        blitChatCrop(src, dst, clip);
                    }
                    drawnLeaves++;
                    break;
                default:
                    blitChatCrop(src, dst, clip);
                    drawnLeaves++;
                    break;
            }
        }

        void drawChildren(Widget w, Xform xf, R clip, int depth) {
            IdentityHashMap<Widget, Boolean> seen = null;
            Widget[] a;
            try {
                a = w.getStaticChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null && a.length > 0) {
                seen = new IdentityHashMap<>();
                for (Widget ch : a) {
                    if (ch == null) continue;
                    seen.put(ch, Boolean.TRUE);
                    drawWidget(ch, xf, clip, depth);
                }
            }
            try {
                a = w.getDynamicChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null && a.length > 0) {
                if (seen == null) seen = new IdentityHashMap<>();
                for (Widget ch : a) {
                    if (ch == null || seen.put(ch, Boolean.TRUE) != null) continue;
                    drawWidget(ch, xf, clip, depth);
                }
            }
            try {
                a = w.getNestedChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null && a.length > 0) {
                if (seen == null) seen = new IdentityHashMap<>();
                for (Widget ch : a) {
                    if (ch == null || seen.put(ch, Boolean.TRUE) != null) continue;
                    drawWidget(ch, xf, clip, depth);
                }
            }
        }

        void drawRectangle(Widget w, boolean alt, Xform xf, R dst, R clip) {
            boolean hovered = hovered(client, w);
            int color = colorOf(w, alt, hovered, true);
            int opacity = w.getOpacity();
            int alpha = 255 - (opacity & 255);
            if (alpha <= 0) return;
            if (w.isFilled()) {
                fillRect(dst, color, alpha, clip);
            } else {
                outlineRect(dst, Math.max(1, Math.round(xf.sx)), color, alpha, clip);
            }
        }

        void drawText(Widget w, boolean alt, Xform xf, R dst, R clip) {
            FontTypeFace font;
            String text;
            try {
                font = w.getFont();
                text = altText(w, alt);
            } catch (Throwable t) {
                return;
            }
            if (font == null || text == null || text.isEmpty()) return;
            boolean hovered = hovered(client, w);
            int color = colorOf(w, alt, hovered, true);
            boolean shadowed = w.getTextShadowed();
            int shadowColor = shadowed ? 0 : -1;
            int alpha = 255 - (w.getOpacity() & 255);
            if (alpha <= 0) return;
            int xAlign, yAlign, lineHeight;
            try {
                xAlign = w.getXTextAlignment();
                yAlign = w.getYTextAlignment();
                lineHeight = w.getLineHeight();
            } catch (Throwable t) {
                return;
            }
            int fontId = w.getFontId();
            if (fontId < 0) fontId = System.identityHashCode(font);
            R src = rectOf(w);
            if (src == null) return;
            // Draw the glyphs at full alpha into the cache tile (so the client font
            // rasteriser composites markup/shadow cleanly against transparency) and
            // apply the widget opacity as an overlay blend.
            TextKey key = new TextKey(fontId, text, color, shadowColor, 255, xAlign, yAlign,
                lineHeight, src.w, src.h, truncate(w));
            TextTile tile = textTile(font, key);
            if (tile == null) {
                blitChatCrop(src, dst, clip);
                return;
            }
            blitArgbScaled(tile.pixels, tile.width, tile.height, dst, clip, alpha);
        }

        boolean drawGraphic(Widget w, boolean alt, Xform xf, R src, R dst, R clip) {
            int spriteId = alt ? intField(fAltSprite, w, -1) : -1;
            if (spriteId < 0) {
                try {
                    spriteId = w.getSpriteId();
                } catch (Throwable t) {
                    return false;
                }
            }
            SpriteData sp = sprite(client, w, spriteId);
            if (sp == null || sp.pixels == null || sp.width <= 0 || sp.height <= 0) {
                return false;
            }
            boolean flipH = false, flipV = false, tiling = false;
            try {
                flipH = w.isFlippedHorizontally();
                flipV = w.isFlippedVertically();
                tiling = w.getSpriteTiling();
            } catch (Throwable ignored) {
            }
            int alpha = 255 - (w.getOpacity() & 255);
            if (alpha <= 0) return true;
            if (tiling) {
                int tw = Math.max(1, Math.round(sp.width * xf.sx));
                int th = Math.max(1, Math.round(sp.height * xf.sy));
                R region = intersect(dst, clip);
                if (region == null) return true;
                for (int ty = region.y; ty < region.bottom(); ty += th) {
                    for (int tx = region.x; tx < region.right(); tx += tw) {
                        R cell = new R(tx, ty, tw, th);
                        blitSprite(sp.pixels, sp.width, sp.height, cell, clip, alpha, flipH, flipV);
                    }
                }
                return true;
            }
            R origin = new R(src.x + sp.offsetX, src.y + sp.offsetY, sp.width, sp.height);
            R target = xf.map(origin);
            blitSprite(sp.pixels, sp.width, sp.height, target, clip, alpha, flipH, flipV);
            return true;
        }

        /** Finds the viewport child that hosts the nested chatbox interface. */
        Widget findChatHost(R src) {
            try {
                if (sChatHostChild >= 0) {
                    Widget cached = client.getWidget(GROUP_VIEWPORT, sChatHostChild);
                    if (cached != null) {
                        R r = rectOf(cached);
                        if (r != null && Math.abs(r.x - src.x) <= 2 && Math.abs(r.y - src.y) <= 2
                            && Math.abs(r.w - src.w) <= 2 && Math.abs(r.h - src.h) <= 2) {
                            return cached;
                        }
                    }
                }
                for (int c = 0; c < 128; c++) {
                    Widget w;
                    try {
                        w = client.getWidget(GROUP_VIEWPORT, c);
                    } catch (Throwable t) {
                        continue;
                    }
                    R r = rectOf(w);
                    if (r == null) continue;
                    if (Math.abs(r.x - src.x) <= 2 && Math.abs(r.y - src.y) <= 2
                        && Math.abs(r.w - src.w) <= 2 && Math.abs(r.h - src.h) <= 2) {
                        sChatHostChild = c;
                        return w;
                    }
                }
                sChatHostChild = -1;
            } catch (Throwable ignored) {
            }
            return null;
        }

        boolean menuTouchesChat(R area) {
            if (area == null) return false;
            try {
                if (!client.isMenuOpen()) return false;
                int mx = client.getMenuX(), my = client.getMenuY();
                int mw = client.getMenuWidth(), mh = client.getMenuHeight();
                if (mw > 0 && mh > 0
                    && intersect(new R(mx, my, mw, mh), area) != null) {
                    return true;
                }
                MenuEntry[] entries = client.getMenuEntries();
                if (entries != null) {
                    for (MenuEntry e : entries) {
                        Widget ew = e.getWidget();
                        if (ew == null) continue;
                        if ((ew.getId() >>> 16) == GROUP_CHAT) return true;
                        R er = rectOf(ew);
                        if (er != null && intersect(er, area) != null) return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        void prepareChatSource(R src) {
            if (src == null || src.w <= 0 || src.h <= 0) return;
            boolean dirty = menuTouchesChat(src);
            int need = src.w * src.h;
            if (!dirty) {
                if (sCleanChatPixels == null || sCleanChatPixels.length < need
                    || sCleanChatX != src.x || sCleanChatY != src.y
                    || sCleanChatW != src.w || sCleanChatH != src.h) {
                    sCleanChatPixels = new int[need];
                    sCleanChatX = src.x;
                    sCleanChatY = src.y;
                    sCleanChatW = src.w;
                    sCleanChatH = src.h;
                }
                for (int row = 0; row < src.h; row++) {
                    int sy = src.y + row;
                    if (sy < 0 || sy >= frameH) continue;
                    int x0 = Math.max(0, src.x);
                    int len = Math.min(frameW, src.right()) - x0;
                    if (len <= 0) continue;
                    System.arraycopy(source, sy * frameW + x0, sCleanChatPixels,
                        row * src.w + (x0 - src.x), len);
                }
                chatSourcePixels = source;
                chatSourceW = frameW;
                chatSourceH = frameH;
                chatSourceX = 0;
                chatSourceY = 0;
            } else if (sCleanChatPixels != null && sCleanChatPixels.length >= need
                && sCleanChatX == src.x && sCleanChatY == src.y
                && sCleanChatW == src.w && sCleanChatH == src.h) {
                chatSourcePixels = sCleanChatPixels;
                chatSourceW = src.w;
                chatSourceH = src.h;
                chatSourceX = src.x;
                chatSourceY = src.y;
            } else {
                chatSourcePixels = source;
                chatSourceW = frameW;
                chatSourceH = frameH;
                chatSourceX = 0;
                chatSourceY = 0;
            }
        }

        // ── Side panel: responsive reconstruction from rendered components ──
        boolean renderSide() {
            R panel = sidePanel != null ? clipFrame(sidePanel, frameW, frameH) : null;
            prepareSideSource(panel);
            Widget sideRoot = findSideRoot(panel);
            if (panel == null) {
                R b = rectOf(sideRoot);
                panel = b == null ? null : clipFrame(b, frameW, frameH);
            }
            if (panel == null) return false;
            int bg = backgroundSample(panel);
            // Fill the whole content area with the side panel's background tone.
            fillRect(content, 0xFFFFFF & bg, 255, content);

            List<R> tabCells = sideRoot == null ? new ArrayList<R>() : findTabCells(sideRoot, panel);
            int pad = 4;
            int tabH = 0;
            int activeTop = contentTop;
            if (!tabCells.isEmpty()) {
                int gap = 4;
                long sumW = 0;
                int maxH = 0;
                for (R c : tabCells) {
                    sumW += c.w;
                    if (c.h > maxH) maxH = c.h;
                }
                long avail = Math.max(1, content.w - 2L * pad - (long) gap * (tabCells.size() - 1));
                double scale = sumW <= 0 ? 1.0 : (double) avail / (double) sumW;
                if (scale > 2.5) scale = 2.5;
                if (scale > 0.15) {
                    int cellH = Math.max(1, (int) Math.round(maxH * scale));
                    tabH = cellH + 2 * pad;
                    int usedW = 0;
                    List<Integer> ws = new ArrayList<>();
                    for (R c : tabCells) {
                        int w = Math.max(1, (int) Math.round(c.w * scale));
                        ws.add(w);
                        usedW += w;
                    }
                    int extra = content.w - 2 * pad - usedW;
                    int gapX = gap;
                    if (tabCells.size() > 1 && extra > gap * (tabCells.size() - 1)) {
                        gapX = Math.min(28, Math.max(gap, extra / (tabCells.size() - 1)));
                    }
                    int rowW = usedW + gapX * (tabCells.size() - 1);
                    int x = pad + Math.max(0, (content.w - 2 * pad - rowW) / 2);
                    int rowY = contentTop + pad;
                    for (int i = 0; i < tabCells.size(); i++) {
                        R c = tabCells.get(i);
                        int tw = ws.get(i);
                        int th = Math.max(1, (int) Math.round(c.h * scale));
                        int y = rowY + (cellH - th) / 2;
                        R target = new R(x, y, tw, th);
                        blitSideCrop(c, target, content);
                        addMapping(target, c);
                        x += tw + gapX;
                    }
                    activeTop = contentTop + tabH + pad;
                }
            }

            int ax = pad;
            int ay = activeTop;
            int aw = Math.max(1, content.w - 2 * pad);
            int ah = Math.max(1, frameH - pad - ay);
            if (ah < 8) {
                ax = 0;
                ay = contentTop;
                aw = content.w;
                ah = content.h;
            }

            Widget activeRoot = findActiveRoot(sideRoot, panel);
            if (activeRoot != null) {
                R rootRect = rectOf(activeRoot);
                rootRect = rootRect == null ? null : clipFrame(intersect(rootRect, panel), frameW, frameH);
                if (rootRect != null && rootRect.w >= 8 && rootRect.h >= 8) {
                    List<R> comps = new ArrayList<>();
                    collectComponents(activeRoot, rootRect, comps, 0);
                    if (comps.isEmpty()) {
                        comps.add(rootRect);
                    }
                    if (hasBadOverlap(comps)) {
                        comps.clear();
                        comps.add(rootRect);
                    }
                    if (comps.size() == 1) {
                        R s = comps.get(0);
                        double sc = Math.min((double) aw / s.w, (double) ah / s.h);
                        int tw = Math.max(1, Math.min(aw, (int) Math.round(s.w * sc)));
                        int th = Math.max(1, Math.min(ah, (int) Math.round(s.h * sc)));
                        R target = new R(ax + (aw - tw) / 2, ay + (ah - th) / 2, tw, th);
                        blitSideCrop(s, target, content);
                        addMapping(target, s);
                        return true;
                    }
                    List<R> targets = flowLayout(comps, new R(ax, ay, aw, ah), 5);
                    if (targets == null) {
                        R s = rootRect;
                        double sc = Math.min((double) aw / s.w, (double) ah / s.h);
                        int tw = Math.max(1, Math.min(aw, (int) Math.round(s.w * sc)));
                        int th = Math.max(1, Math.min(ah, (int) Math.round(s.h * sc)));
                        R target = new R(ax + (aw - tw) / 2, ay + (ah - th) / 2, tw, th);
                        blitSideCrop(s, target, content);
                        addMapping(target, s);
                        return true;
                    }
                    for (int i = 0; i < comps.size(); i++) {
                        R src = comps.get(i);
                        R target = targets.get(i);
                        blitSideCrop(src, target, content);
                        addMapping(target, src);
                    }
                    return true;
                }
            }
            // Fallback: fit the whole side panel uniformly (visual parity; no native widgets).
            R src = panel;
            double sc = Math.min((double) content.w / src.w, (double) content.h / src.h);
            int tw = Math.max(1, Math.min(content.w, (int) Math.round(src.w * sc)));
            int th = Math.max(1, Math.min(content.h, (int) Math.round(src.h * sc)));
            R target = new R((content.w - tw) / 2, contentTop + (content.h - th) / 2, tw, th);
            blitSideCrop(src, target, content);
            addMapping(target, src);
            return true;
        }

        boolean menuTouchesPanel(R panel) {
            if (panel == null) return false;
            try {
                if (!client.isMenuOpen()) return false;
                int mx = client.getMenuX(), my = client.getMenuY();
                int mw = client.getMenuWidth(), mh = client.getMenuHeight();
                if (mw <= 0 || mh <= 0) return false;
                if (intersect(new R(mx, my, mw, mh), panel) != null) return true;
                MenuEntry[] entries = client.getMenuEntries();
                if (entries != null) {
                    for (MenuEntry e : entries) {
                        Widget ew = e.getWidget();
                        R er = rectOf(ew);
                        if (er != null && intersect(er, panel) != null) return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        void prepareSideSource(R panel) {
            if (panel == null || panel.w <= 0 || panel.h <= 0) return;
            boolean dirty = menuTouchesPanel(panel);
            int need = panel.w * panel.h;
            if (!dirty) {
                if (sCleanSidePixels == null || sCleanSidePixels.length < need
                    || sCleanSideX != panel.x || sCleanSideY != panel.y
                    || sCleanSideW != panel.w || sCleanSideH != panel.h) {
                    sCleanSidePixels = new int[need];
                    sCleanSideX = panel.x;
                    sCleanSideY = panel.y;
                    sCleanSideW = panel.w;
                    sCleanSideH = panel.h;
                }
                for (int row = 0; row < panel.h; row++) {
                    int sy = panel.y + row;
                    if (sy < 0 || sy >= frameH) continue;
                    int x0 = Math.max(0, panel.x);
                    int len = Math.min(frameW, panel.right()) - x0;
                    if (len <= 0) continue;
                    System.arraycopy(source, sy * frameW + x0, sCleanSidePixels,
                        row * panel.w + (x0 - panel.x), len);
                }
                sideSource = source;
                sideSourceW = frameW;
                sideSourceH = frameH;
                sideSourceX = 0;
                sideSourceY = 0;
            } else if (sCleanSidePixels != null && sCleanSidePixels.length >= need
                && sCleanSideX == panel.x && sCleanSideY == panel.y
                && sCleanSideW == panel.w && sCleanSideH == panel.h) {
                sideSource = sCleanSidePixels;
                sideSourceW = panel.w;
                sideSourceH = panel.h;
                sideSourceX = panel.x;
                sideSourceY = panel.y;
            } else {
                sideSource = source;
                sideSourceW = frameW;
                sideSourceH = frameH;
                sideSourceX = 0;
                sideSourceY = 0;
            }
        }

        int backgroundSample(R panel) {
            int[] xs = {panel.x + 4, panel.right() - 5, panel.x + panel.w / 2};
            int[] ys = {panel.y + panel.h / 2, panel.y + 5, panel.bottom() - 6};
            long r = 0, g = 0, b = 0;
            int n = 0;
            for (int i = 0; i < xs.length; i++) {
                int x = xs[i], y = ys[i];
                if (x < 0 || y < 0 || x >= frameW || y >= frameH) continue;
                int p = source[y * frameW + x];
                int pr = (p >> 16) & 0xFF, pg = (p >> 8) & 0xFF, pb = p & 0xFF;
                r += pr;
                g += pg;
                b += pb;
                n++;
            }
            if (n == 0) return 0xFF140F0B;
            int rr = (int) (r / n), gg = (int) (g / n), bb = (int) (b / n);
            if (rr + gg + bb < 24) return 0x140F0B;
            return (rr << 16) | (gg << 8) | bb;
        }

        Widget findSideRoot(R panel) {
            Widget best = null;
            long bestScore = Long.MAX_VALUE;
            try {
                for (int c = 0; c < 128; c++) {
                    Widget w;
                    try {
                        w = client.getWidget(GROUP_VIEWPORT, c);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (w == null) continue;
                    R r = rectOf(w);
                    if (r == null) continue;
                    R clipped = intersect(r, panel);
                    if (clipped == null) continue;
                    // Prefer the 241x335 side column (exact panel-extent match).
                    if (r.same(panel) || (clipped.w >= panel.w * 0.9 && clipped.h >= panel.h * 0.9)) {
                        long diff = Math.abs(area(r) - area(panel));
                        if (diff < bestScore) {
                            boolean hidden;
                            try {
                                hidden = w.isHidden();
                            } catch (Throwable t) {
                                hidden = true;
                            }
                            if (!hidden) {
                                bestScore = diff;
                                best = w;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return best;
        }

        List<R> findTabCells(Widget sideRoot, R panel) {
            List<R> rowRects = new ArrayList<>();
            List<Widget> all = new ArrayList<>();
            collectWidgets(sideRoot, all, 0, false);
            for (Widget w : all) {
                R r = rectOf(w);
                if (r == null) continue;
                if (r.x < panel.x - 2 || r.right() > panel.right() + 2) continue;
                if (r.w < panel.w * 0.65) continue;
                if (r.h < 24 || r.h > 52) continue;
                boolean top = Math.abs(r.y - panel.y) <= 12;
                boolean bottom = Math.abs(r.bottom() - panel.bottom()) <= 12;
                if (!top && !bottom) continue;
                boolean dup = false;
                for (R o : rowRects) {
                    if (o.same(r) || (Math.abs(o.y - r.y) <= 3 && Math.abs(o.w - r.w) <= 4
                        && Math.abs(o.h - r.h) <= 4)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) rowRects.add(r);
            }
            if (rowRects.isEmpty()) return new ArrayList<>();
            rowRects.sort((a, b) -> Integer.compare(a.y, b.y));
            List<R> cells = new ArrayList<>();
            for (R row : rowRects) {
                List<R> rowCells = cellsForRow(all, row);
                cells.addAll(rowCells);
            }
            return cells;
        }

        List<R> cellsForRow(List<Widget> all, R row) {
            List<R> cand = new ArrayList<>();
            IdentityHashMap<Widget, Boolean> seen = new IdentityHashMap<>();
            for (Widget w : all) {
                R r = rectOf(w);
                if (r == null) continue;
                if (r.x < row.x - 1 || r.right() > row.right() + 1) continue;
                if (r.y < row.y - 1 || r.bottom() > row.bottom() + 1) continue;
                if (r.w < 22 || r.w > 48 || r.h < 26 || r.h > 46) continue;
                boolean hidden;
                try {
                    hidden = w.isHidden();
                } catch (Throwable t) {
                    hidden = true;
                }
                if (hidden) continue;
                String[] actions;
                try {
                    actions = w.getActions();
                } catch (Throwable t) {
                    actions = null;
                }
                boolean hasAction = false;
                if (actions != null) {
                    for (String a : actions) {
                        if (a != null && !a.isEmpty()) {
                            hasAction = true;
                            break;
                        }
                    }
                }
                if (!hasAction) continue;
                boolean dup = false;
                for (R o : cand) {
                    if (o.same(r)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) cand.add(r);
            }
            if (cand.size() >= 2) {
                cand.sort((a, b) -> a.x != b.x ? Integer.compare(a.x, b.x)
                    : Integer.compare(b.w, a.w));
                List<R> cells = new ArrayList<>();
                int cur = row.x;
                while (cur < row.right() - 2) {
                    R pick = null;
                    for (R c : cand) {
                        if (Math.abs(c.x - cur) <= 1 && c.w >= 22 && c.w <= 48
                            && c.right() <= row.right() + 1) {
                            if (pick == null || c.w > pick.w) pick = c;
                        }
                    }
                    if (pick == null) break;
                    cells.add(pick);
                    cur = pick.right();
                    if (cells.size() > 32) break;
                }
                if (cells.size() >= 2 && cur >= row.right() - 2) {
                    return cells;
                }
            }
            int n = Math.max(1, Math.round(row.w / 34f));
            List<R> outCells = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int x0 = row.x + (int) ((long) row.w * i / n);
                int x1 = row.x + (int) ((long) row.w * (i + 1) / n);
                outCells.add(new R(x0, row.y, Math.max(1, x1 - x0), row.h));
            }
            return outCells;
        }

        void collectWidgets(Widget w, List<Widget> out, int depth, boolean nested) {
            if (w == null || depth > 12) return;
            boolean hidden;
            try {
                hidden = w.isHidden();
            } catch (Throwable t) {
                return;
            }
            if (hidden) return;
            out.add(w);
            Widget[] a;
            try {
                a = w.getStaticChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null) for (Widget c : a) collectWidgets(c, out, depth + 1, nested);
            try {
                a = w.getDynamicChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null) for (Widget c : a) collectWidgets(c, out, depth + 1, nested);
            if (nested) {
                try {
                    a = w.getNestedChildren();
                } catch (Throwable t) {
                    a = null;
                }
                if (a != null) for (Widget c : a) collectWidgets(c, out, depth + 1, true);
            }
        }

        Widget findActiveRoot(Widget sideRoot, R panel) {
            // 1. Check nested interface children under the side column.
            List<Widget> nestedWidgets = new ArrayList<>();
            if (sideRoot != null) {
                IdentityHashMap<Widget, Boolean> seen = new IdentityHashMap<>();
                collectNested(sideRoot, nestedWidgets, seen, 0);
            }
            expandZeroSizeRoots(nestedWidgets, panel);
            Widget best = chooseContentRoot(nestedWidgets, panel);
            if (best != null) return best;

            // 2. Known active side-panel interface roots.
            int[] groups = {149, 320, 387, 541, 218, 593, 429, 432, 182, 134, 116,
                216, 239, 7, 701, 702, 84, 85, 77, 715, 712, 163, 389, 115, 167,
                187, 326, 644, 105, 231, 949, 120, 742, 850};
            List<Widget> candidates = new ArrayList<>();
            for (int g : groups) {
                try {
                    Widget w = client.getWidget(g, 0);
                    if (w != null) candidates.add(w);
                } catch (Throwable ignored) {
                }
            }
            expandZeroSizeRoots(candidates, panel);
            best = chooseContentRoot(candidates, panel);
            if (best != null) return best;

            // 3. Last resort: the largest child container inside the side column's content area.
            if (sideRoot != null) {
                List<Widget> all = new ArrayList<>();
                collectWidgets(sideRoot, all, 0, false);
                Widget fallback = null;
                long fallbackArea = 0;
                for (Widget w : all) {
                    if (w == sideRoot) continue;
                    R r = rectOf(w);
                    if (r == null) continue;
                    R q = intersect(r, panel);
                    if (q == null) continue;
                    if (q.w < 100 || q.h < 140) continue;
                    if (q.w > panel.w * 0.9 && q.h > panel.h * 0.9) continue;
                    long a = area(q);
                    if (a > fallbackArea) {
                        fallbackArea = a;
                        fallback = w;
                    }
                }
                return fallback;
            }
            return null;
        }

        void collectNested(Widget w, List<Widget> out, IdentityHashMap<Widget, Boolean> seen,
                           int depth) {
            if (w == null || depth > 12 || seen.put(w, Boolean.TRUE) != null) return;
            Widget[] nested;
            try {
                nested = w.getNestedChildren();
            } catch (Throwable t) {
                nested = null;
            }
            if (nested != null) {
                // One level is enough: the active side interface root is a candidate
                // itself, and descending into its whole widget tree every frame would
                // duplicate the decomposition work. Zero-sized roots are expanded by
                // expandZeroSizeRoots instead.
                for (Widget n : nested) {
                    if (n == null) continue;
                    out.add(n);
                }
            }
            Widget[] a;
            try {
                a = w.getStaticChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null) for (Widget c : a) collectNested(c, out, seen, depth + 1);
            try {
                a = w.getDynamicChildren();
            } catch (Throwable t) {
                a = null;
            }
            if (a != null) for (Widget c : a) collectNested(c, out, seen, depth + 1);
        }


        void expandZeroSizeRoots(List<Widget> roots, R panel) {
            int base = roots.size();
            for (int i = 0; i < base; i++) {
                Widget w = roots.get(i);
                if (w == null) continue;
                R r = rectOf(w);
                if (r != null && r.w >= 40 && r.h >= 40) continue;
                addDescendantCandidates(w, panel, roots, 0,
                    new IdentityHashMap<Widget, Boolean>());
            }
        }

        void addDescendantCandidates(Widget w, R panel, List<Widget> out, int depth,
                                     IdentityHashMap<Widget, Boolean> seen) {
            if (w == null || depth > 4 || seen.put(w, Boolean.TRUE) != null) return;
            Widget[] a;
            try {
                a = w.getStaticChildren();
            } catch (Throwable t) {
                a = null;
            }
            addDescendantArray(a, panel, out, depth, seen);
            try {
                a = w.getDynamicChildren();
            } catch (Throwable t) {
                a = null;
            }
            addDescendantArray(a, panel, out, depth, seen);
            try {
                a = w.getNestedChildren();
            } catch (Throwable t) {
                a = null;
            }
            addDescendantArray(a, panel, out, depth, seen);
        }

        void addDescendantArray(Widget[] arr, R panel, List<Widget> out, int depth,
                                IdentityHashMap<Widget, Boolean> seen) {
            if (arr == null) return;
            for (Widget ch : arr) {
                if (ch == null) continue;
                boolean hidden;
                try {
                    hidden = ch.isHidden();
                } catch (Throwable t) {
                    hidden = true;
                }
                if (hidden) continue;
                R r = rectOf(ch);
                if (r != null && r.w >= 40 && r.h >= 40 && intersect(r, panel) != null) {
                    out.add(ch);
                }
                addDescendantCandidates(ch, panel, out, depth + 1, seen);
            }
        }

        Widget chooseContentRoot(List<Widget> candidates, R panel) {
            Widget best = null;
            long bestArea = 0;
            for (Widget w : candidates) {
                if (w == null) continue;
                boolean hidden;
                try {
                    hidden = w.isHidden();
                } catch (Throwable t) {
                    hidden = true;
                }
                if (hidden) continue;
                R r = rectOf(w);
                if (r == null) continue;
                R q = intersect(r, panel);
                if (q == null) continue;
                if (q.w < 100 || q.h < 120) continue;
                if (q.w > panel.w * 0.95 && q.h > panel.h * 0.95) continue;
                // Active interface roots are the 190x261-ish content panel; give
                // larger (but not full-side-column) candidates priority.
                long a = area(q);
                if (a > bestArea) {
                    bestArea = a;
                    best = w;
                }
            }
            return best;
        }

        void collectComponents(Widget parent, R parentRect, List<R> out, int depth) {
            if (parent == null || depth > 8) return;
            List<Widget> children = visibleChildren(parent);
            if (children.isEmpty()) {
                out.add(parentRect);
                return;
            }
            List<Widget> usable = new ArrayList<>();
            List<R> usableRects = new ArrayList<>();
            List<Widget> zeroWrappers = new ArrayList<>();
            for (Widget ch : children) {
                R r = rectOf(ch);
                if (r == null) {
                    // A script-sized wrapper can have zero bounds before its children
                    // are laid out; descend through it rather than dropping its subtree.
                    if (hasVisibleChildren(ch)) zeroWrappers.add(ch);
                    continue;
                }
                R q = intersect(r, parentRect);
                if (q == null) continue;
                if (q.w < 2 || q.h < 2) continue;
                if (area(q) < 4) continue;
                usable.add(ch);
                usableRects.add(q);
            }
            if (usable.isEmpty()) {
                if (!zeroWrappers.isEmpty() && depth < 6) {
                    int before = out.size();
                    for (Widget zw : zeroWrappers) {
                        if (out.size() > before) break;
                        collectComponents(zw, parentRect, out, depth + 1);
                    }
                    if (out.size() > before) return;
                }
                out.add(parentRect);
                return;
            }
            long parentArea = area(parentRect);
            List<Integer> nonBg = new ArrayList<>();
            List<Integer> big = new ArrayList<>();
            Widget bigWrapper = null;
            long bigWrapperArea = 0;
            for (int i = 0; i < usable.size(); i++) {
                Widget ch = usable.get(i);
                R q = usableRects.get(i);
                if (area(q) >= parentArea * 0.68) {
                    big.add(i);
                    if (hasVisibleChildren(ch)) {
                        long a = area(q);
                        if (a > bigWrapperArea) {
                            int type;
                            try {
                                type = ch.getType();
                            } catch (Throwable t) {
                                type = -1;
                            }
                            if (type == 0 || hasVisibleChildren(ch)) {
                                bigWrapperArea = a;
                                bigWrapper = ch;
                            }
                        }
                    }
                } else {
                    nonBg.add(i);
                }
            }
            if (nonBg.isEmpty()) {
                if (bigWrapper != null) {
                    R wr = rectOf(bigWrapper);
                    wr = wr == null ? null : intersect(wr, parentRect);
                    if (wr != null && wr.w >= 8 && wr.h >= 8) {
                        collectComponents(bigWrapper, wr, out, depth + 1);
                        return;
                    }
                }
                out.add(parentRect);
                return;
            }
            // A full-size layer wrapper is the real content panel (possibly stacked
            // over a full-size background layer). Descend into every such wrapper and
            // keep the sibling header/chrome tiles, instead of dropping the content
            // when a non-tiny header also exists.
            if (depth < 6) {
                List<R> sub = new ArrayList<>();
                boolean recursed = false;
                for (int i : big) {
                    Widget ch = usable.get(i);
                    int type;
                    try {
                        type = ch.getType();
                    } catch (Throwable t) {
                        type = -1;
                    }
                    if (type != 0 || !hasVisibleChildren(ch)) continue;
                    R wr = usableRects.get(i);
                    if (wr.w < 8 || wr.h < 8) continue;
                    collectComponents(ch, wr, sub, depth + 1);
                    recursed = true;
                }
                if (recursed && !sub.isEmpty()) {
                    out.addAll(sub);
                    for (int i : nonBg) out.add(usableRects.get(i));
                    return;
                }
            }
            if (nonBg.size() == 1) {
                Widget only = usable.get(nonBg.get(0));
                R q = usableRects.get(nonBg.get(0));
                if (area(q) >= parentArea * 0.85 && hasVisibleChildren(only)) {
                    collectComponents(only, q, out, depth + 1);
                    return;
                }
            }
            for (int i : nonBg) {
                out.add(usableRects.get(i));
            }
        }

        List<Widget> visibleChildren(Widget w) {
            List<Widget> res = new ArrayList<>();
            IdentityHashMap<Widget, Boolean> seen = new IdentityHashMap<>();
            Widget[] a;
            try {
                a = w.getStaticChildren();
            } catch (Throwable t) {
                a = null;
            }
            addVisible(a, res, seen);
            try {
                a = w.getDynamicChildren();
            } catch (Throwable t) {
                a = null;
            }
            addVisible(a, res, seen);
            try {
                a = w.getNestedChildren();
            } catch (Throwable t) {
                a = null;
            }
            addVisible(a, res, seen);
            return res;
        }

        void addVisible(Widget[] arr, List<Widget> res, IdentityHashMap<Widget, Boolean> seen) {
            if (arr == null) return;
            for (Widget ch : arr) {
                if (ch == null || seen.put(ch, Boolean.TRUE) != null) continue;
                boolean hidden;
                try {
                    hidden = ch.isHidden();
                } catch (Throwable t) {
                    hidden = true;
                }
                if (hidden) continue;
                res.add(ch);
            }
        }

        boolean hasVisibleChildren(Widget w) {
            if (w == null) return false;
            try {
                Widget[] a = w.getStaticChildren();
                if (a != null && a.length > 0) return true;
            } catch (Throwable ignored) {
            }
            try {
                Widget[] a = w.getDynamicChildren();
                if (a != null && a.length > 0) return true;
            } catch (Throwable ignored) {
            }
            try {
                Widget[] a = w.getNestedChildren();
                if (a != null && a.length > 0) return true;
            } catch (Throwable ignored) {
            }
            return false;
        }

        boolean hasBadOverlap(List<R> comps) {
            for (int i = 0; i < comps.size(); i++) {
                for (int j = i + 1; j < comps.size(); j++) {
                    R a = comps.get(i), b = comps.get(j);
                    R q = intersect(a, b);
                    if (q == null) continue;
                    long min = Math.min(area(a), area(b));
                    if (min > 0 && area(q) * 100 / min >= 15) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Shelf-wrap layout: choose the largest uniform scale for which every source
         * component fits in the target rect, preserving order and aspect.
         */
        List<R> flowLayout(List<R> comps, R target, int gap) {
            if (comps.isEmpty()) return null;
            comps.sort((a, b) -> a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x));
            double lo = 0.0, hi = 8.0;
            for (int it = 0; it < 36; it++) {
                double mid = (lo + hi) * 0.5;
                if (fitsFlow(comps, target.w, target.h, gap, mid)) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            if (lo <= 0.01) return null;
            // Build rows at the chosen scale.
            List<List<Integer>> rows = new ArrayList<>();
            List<Integer> curRow = new ArrayList<>();
            int curW = 0;
            for (int i = 0; i < comps.size(); i++) {
                int tw = Math.max(1, (int) Math.round(comps.get(i).w * lo));
                if (!curRow.isEmpty() && curW + gap + tw > target.w) {
                    rows.add(curRow);
                    curRow = new ArrayList<>();
                    curW = 0;
                }
                curRow.add(i);
                curW += tw + (curRow.size() > 1 ? gap : 0);
            }
            if (!curRow.isEmpty()) rows.add(curRow);
            // Compute row heights.
            int[] rowH = new int[rows.size()];
            int totalH = 0;
            for (int ri = 0; ri < rows.size(); ri++) {
                int maxH = 1;
                for (int idx : rows.get(ri)) {
                    int th = Math.max(1, (int) Math.round(comps.get(idx).h * lo));
                    if (th > maxH) maxH = th;
                }
                rowH[ri] = maxH;
                totalH += maxH + (ri > 0 ? gap : 0);
            }
            if (totalH > target.h) return null;
            int extraY = Math.max(0, target.h - totalH);
            int gapY = gap;
            if (rows.size() > 1) {
                gapY = Math.min(32, gap + extraY / (rows.size() - 1));
            }
            int placedH = 0;
            for (int ri = 0; ri < rows.size(); ri++) {
                placedH += rowH[ri] + (ri > 0 ? gapY : 0);
            }
            int y = target.y + Math.max(0, (target.h - placedH) / 2);
            List<R> out = new ArrayList<>(comps.size());
            for (int i = 0; i < comps.size(); i++) out.add(null);
            for (int ri = 0; ri < rows.size(); ri++) {
                List<Integer> row = rows.get(ri);
                int sumW = 0;
                for (int idx : row) sumW += Math.max(1, (int) Math.round(comps.get(idx).w * lo));
                int gapX = gap;
                if (row.size() > 1) {
                    int extra = target.w - sumW;
                    if (extra > gap * (row.size() - 1)) {
                        gapX = Math.min(40, Math.max(gap, extra / (row.size() - 1)));
                    }
                }
                int rowW = sumW + gapX * Math.max(0, row.size() - 1);
                int x = target.x + Math.max(0, (target.w - rowW) / 2);
                for (int idx : row) {
                    R c = comps.get(idx);
                    int tw = Math.max(1, (int) Math.round(c.w * lo));
                    int th = Math.max(1, (int) Math.round(c.h * lo));
                    int ty = y + Math.max(0, (rowH[ri] - th) / 2);
                    out.set(idx, new R(x, ty, tw, th));
                    x += tw + gapX;
                }
                y += rowH[ri] + gapY;
            }
            return out;
        }

        boolean fitsFlow(List<R> comps, int W, int H, int gap, double scale) {
            int x = 0, y = 0, rowH = 0;
            for (R c : comps) {
                int tw = Math.max(1, (int) Math.round(c.w * scale));
                int th = Math.max(1, (int) Math.round(c.h * scale));
                if (tw > W || th > H) return false;
                if (x > 0 && x + gap + tw > W) {
                    y += rowH + gap;
                    x = 0;
                    rowH = 0;
                }
                x += tw + (x > 0 ? gap : 0);
                if (th > rowH) rowH = th;
                if (y + rowH > H) return false;
            }
            return y + rowH <= H;
        }

        // ── Context-menu overlay (client-rendered menu, repositioned into the band) ──
        void renderMenu() {
            try {
                if (!client.isMenuOpen()) return;
                int mx = client.getMenuX(), my = client.getMenuY();
                int mw = client.getMenuWidth(), mh = client.getMenuHeight();
                if (mw <= 0 || mh <= 0 || mx < 0 || my < 0 || mx + mw > frameW || my + mh > frameH) {
                    return;
                }
                // Only menus opened from the HUD panels belong in the band; a world
                // context menu stays in the game frame.
                R panelSource = chatSource != null ? chatSource : sidePanel;
                R menuRect = new R(mx, my, mw, mh);
                boolean fromPanel = false;
                int entryCount = 0;
                try {
                    MenuEntry[] entries = client.getMenuEntries();
                    if (entries != null) {
                        entryCount = entries.length;
                        for (MenuEntry e : entries) {
                            Widget ew = e.getWidget();
                            if (ew == null) continue;
                            R er = rectOf(ew);
                            int g = ew.getId() >>> 16;
                            if (g == GROUP_CHAT) {
                                fromPanel = true;
                                break;
                            }
                            if (er != null && panelSource != null
                                && intersect(er, panelSource) != null) {
                                fromPanel = true;
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!fromPanel) {
                    if (entryCount > 0) return;
                    if (panelSource == null || intersect(menuRect, panelSource) == null) return;
                }
                // Find the mapping entry the menu was opened from. Prefer the entry
                // whose source rect contains the menu anchor, then the largest overlap
                // with the menu rect -- both stay stable while the pointer moves over
                // the menu entries.
                int bestIdx = -1;
                long bestScore = -1;
                R menuSrcRect = new R(mx, my, mw, mh);
                for (int i = 0; i < mappedDst.size(); i++) {
                    R s = mappedSrc.get(i), d = mappedDst.get(i);
                    if (s == null || d == null) continue;
                    long score = 0;
                    if (mx >= s.x && mx < s.right() && my >= s.y && my < s.bottom()) {
                        score += 1_000_000_000L;
                    }
                    if (mx + mw / 2 >= s.x && mx + mw / 2 < s.right()
                        && my + mh / 2 >= s.y && my + mh / 2 < s.bottom()) {
                        score += 500_000_000L;
                    }
                    R inter = intersect(s, menuSrcRect);
                    if (inter != null) score += area(inter);
                    if (score > bestScore) {
                        bestScore = score;
                        bestIdx = i;
                    }
                }
                if (bestIdx < 0) return;
                R s = mappedSrc.get(bestIdx), d = mappedDst.get(bestIdx);
                double sx = d.w / (double) s.w, sy = d.h / (double) s.h;
                double scale = Math.min(sx, sy);
                if (scale <= 0) return;
                int tw = Math.max(1, (int) Math.round(mw * scale));
                int th = Math.max(1, (int) Math.round(mh * scale));
                if (tw > content.w || th > content.h) {
                    double fit = Math.min(content.w / (double) mw, content.h / (double) mh);
                    scale = fit;
                    tw = Math.max(1, (int) Math.round(mw * scale));
                    th = Math.max(1, (int) Math.round(mh * scale));
                    sx = sy = scale;
                }
                int ax = d.x + (int) Math.round((mx - s.x) * sx);
                int ay = d.y + (int) Math.round((my - s.y) * sy);
                int dx = Math.max(0, Math.min(frameW - tw, ax));
                int dy = Math.max(contentTop, Math.min(frameH - th, ay));
                R menuSrc = new R(mx, my, mw, mh);
                R menuDst = new R(dx, dy, tw, th);
                blitFrameCrop(menuSrc, menuDst, content);
                prependMapping(menuDst, menuSrc);
            } catch (Throwable ignored) {
            }
        }
    }
}
