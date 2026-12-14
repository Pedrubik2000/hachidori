package org.cef.browser;

import org.cef.CefClient;
import org.cef.callback.CefDragData;
import org.cef.handler.CefRenderHandler;
import org.cef.handler.CefScreenInfo;

import java.awt.Canvas;
import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class CefImageBrowser extends CefBrowser_N implements CefRenderHandler {
    private final boolean transparent;
    private final CopyOnWriteArrayList<Consumer<CefPaintEvent>> listeners = new CopyOnWriteArrayList<>();
    private final Canvas ui = new Canvas();
    volatile Rectangle view = new Rectangle(0, 0, 1, 1);
    volatile IntConsumer cursor = type -> {};

    CefImageBrowser(CefClient client, String url, boolean transparent) {
        super(client, url, null, null, null, null);
        this.transparent = transparent;
    }

    @Override public void createImmediately() {
        if (getNativeRef("CefBrowser") == 0) createBrowser(getClient(), 0, getUrl(), true, transparent, null, getRequestContext());
    }

    @Override public Component getUIComponent() { return ui; }
    @Override public CefRenderHandler getRenderHandler() { return this; }
    @Override protected CefBrowser_N createDevToolsBrowser(CefClient client, String url, CefRequestContext context, CefBrowser_N parent, Point inspectAt) { return null; }
    @Override public CompletableFuture<BufferedImage> createScreenshot(boolean nativeResolution) { return CompletableFuture.failedFuture(new UnsupportedOperationException()); }

    void resize(int width, int height) { view = new Rectangle(0, 0, width, height); wasResized(width, height); }
    void repaint() { invalidate(); }
    void mouse(MouseEvent e) { if (e.getID() == MouseEvent.MOUSE_PRESSED) setFocus(true); sendMouseEvent(e); }
    void key(KeyEvent e) { sendKeyEvent(e); }

    @Override public Rectangle getViewRect(CefBrowser browser) { return view; }
    @Override public Point getScreenPoint(CefBrowser browser, Point viewPoint) { return new Point(viewPoint); }
    @Override public boolean getScreenInfo(CefBrowser browser, CefScreenInfo info) { info.Set(scale(), 32, 4, false, view, view); return true; }
    private static double scale() { return java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getDefaultTransform().getScaleX(); }
    @Override public void onPopupShow(CefBrowser browser, boolean show) {}
    @Override public void onPopupSize(CefBrowser browser, Rectangle size) {}
    @Override public void onPaint(CefBrowser browser, boolean popup, Rectangle[] dirty, ByteBuffer buffer, int width, int height) {
        if (popup || listeners.isEmpty()) return;
        CefPaintEvent e = new CefPaintEvent(browser, popup, dirty, buffer, width, height);
        for (Consumer<CefPaintEvent> l : listeners) l.accept(e);
    }
    @Override public void addOnPaintListener(Consumer<CefPaintEvent> l) { listeners.add(l); }
    @Override public void setOnPaintListener(Consumer<CefPaintEvent> l) { listeners.clear(); listeners.add(l); }
    @Override public void removeOnPaintListener(Consumer<CefPaintEvent> l) { listeners.remove(l); }
    @Override public boolean onCursorChange(CefBrowser browser, int type) { cursor.accept(type); return true; }
    @Override public boolean startDragging(CefBrowser browser, CefDragData data, int mask, int x, int y) { return false; }
    @Override public void updateDragCursor(CefBrowser browser, int operation) {}
}
