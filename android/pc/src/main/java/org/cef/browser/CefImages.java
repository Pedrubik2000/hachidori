package org.cef.browser;

import org.cef.CefClient;

import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.nio.ByteBuffer;
import java.util.function.IntConsumer;

public final class CefImages {
    public interface Frames { void frame(ByteBuffer buffer, int width, int height); }

    private CefImages() {}

    public static CefBrowser create(CefClient client, String url, boolean transparent, Frames frames) {
        CefImageBrowser b = new CefImageBrowser(client, url, transparent);
        b.addOnPaintListener(e -> frames.frame(e.getRenderedFrame(), e.getWidth(), e.getHeight()));
        return b;
    }

    public static boolean owns(CefBrowser b) { return b instanceof CefImageBrowser; }
    public static void resize(CefBrowser b, int width, int height) { if (b instanceof CefImageBrowser i) i.resize(width, height); }
    public static void invalidate(CefBrowser b) { if (b instanceof CefImageBrowser i) i.repaint(); }
    public static void mouse(CefBrowser b, MouseEvent e) { if (b instanceof CefImageBrowser i) i.mouse(e); }
    public static void key(CefBrowser b, KeyEvent e) { if (b instanceof CefImageBrowser i) i.key(e); }
    public static void cursor(CefBrowser b, IntConsumer onChange) { if (b instanceof CefImageBrowser i) i.cursor = onChange; }
}
