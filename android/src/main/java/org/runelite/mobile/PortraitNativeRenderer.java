package org.runelite.mobile;

import android.util.Log;
import java.lang.reflect.Method;

/**
 * App-dex entry to the asset-dex native portrait renderer. The renderer needs the
 * RuneLite API/jar types, so it lives in the host shims (asset dex) and is called
 * through the client's own class loader.
 */
final class PortraitNativeRenderer {
    private static final String TAG = "RuneLiteMobile";
    private static final String CLASS_NAME = "org.runelite.mobile.asset.PortraitUiRenderer";
    private static ClassLoader resolvedLoader;
    private static Method renderMethod;
    private static boolean failureLogged;

    private PortraitNativeRenderer() {
    }

    static boolean render(Object client, ClassLoader cl, int[] source, int frameW, int frameH,
                          int bandTop, int contentTop, int tab, int[] sideRect, int[] out) {
        if (client == null || cl == null || source == null || out == null) {
            return false;
        }
        try {
            if (resolvedLoader != cl || renderMethod == null) {
                Class<?> cls = cl.loadClass(CLASS_NAME);
                Class<?> clientIface = cl.loadClass("net.runelite.api.Client");
                renderMethod = cls.getMethod("render", clientIface, int[].class, int.class,
                    int.class, int.class, int.class, int.class, int[].class, int[].class);
                renderMethod.setAccessible(true);
                resolvedLoader = cl;
                failureLogged = false;
            }
            Object ok = renderMethod.invoke(null, client, source, frameW, frameH, bandTop,
                contentTop, tab, sideRect, out);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            if (!failureLogged) {
                failureLogged = true;
                Log.w(TAG, "portrait native render failed; using bitmap fallback: " + t, t);
            }
            return false;
        }
    }
}
