import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Agentr's virtual ("simulated") display, run as the ADB shell user through Shizuku:
 *   CLASSPATH=vdisp.dex app_process / VDisp <width> <height> <dpi> [name]
 * Prints "display=<id>", then keeps the display alive until its stdin closes (Agentr releases the process) or it
 * receives a line "quit". A line "resize <width> <height> <dpi>" resizes it in place (same id, apps stay open) and
 * prints "resized=<width>x<height>@<dpi>" (or "error=<message>"). Frames are discarded; screenshots are taken with
 * `screencap -d`.
 *
 * Flags: trusted and always unlocked (apps run there even while the phone is locked), own display group and own
 * focus, and STEAL_TOP_FOCUS_DISABLED so touching it never takes the input focus from the phone's screen (else the
 * phone's Back key would go to the virtual display).
 */
public class VDisp {
    private static final int PUBLIC = 1, PRESENTATION = 1 << 1, OWN_CONTENT_ONLY = 1 << 3, SUPPORTS_TOUCH = 1 << 6,
        ROTATES_WITH_CONTENT = 1 << 7, DESTROY_CONTENT_WHEN_REMOVED = 1 << 8, TRUSTED = 1 << 10,
        OWN_DISPLAY_GROUP = 1 << 11, ALWAYS_UNLOCKED = 1 << 12, TOUCH_FEEDBACK_DISABLED = 1 << 13, OWN_FOCUS = 1 << 14,
        STEAL_TOP_FOCUS_DISABLED = 1 << 16;

    /** A context that identifies as the shell package (uid 2000). */
    static class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
        }
        @Override public Context getApplicationContext() { return this; }
    }

    static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = at.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object thread = ctor.newInstance();
        Field current = at.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, thread);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        return (Context) getSystemContext.invoke(thread);
    }

    public static void main(String[] args) throws Exception {
        int w = Integer.parseInt(args[0]);
        int h = Integer.parseInt(args[1]);
        int dpi = Integer.parseInt(args[2]);
        String name = args.length > 3 ? args[3] : "agentr-vd";
        Looper.prepareMainLooper();
        Context ctx = new ShellContext(systemContext());
        Constructor<DisplayManager> dmCtor = DisplayManager.class.getDeclaredConstructor(Context.class);
        dmCtor.setAccessible(true);
        DisplayManager dm = dmCtor.newInstance(ctx);

        final ImageReader[] readerRef = { ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3) };
        ImageReader reader = readerRef[0];
        int flags = PUBLIC | PRESENTATION | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | ROTATES_WITH_CONTENT
            | DESTROY_CONTENT_WHEN_REMOVED | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED
            | OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED;
        VirtualDisplay vd = dm.createVirtualDisplay(name, w, h, dpi, reader.getSurface(), flags);
        System.out.println("display=" + vd.getDisplay().getDisplayId());
        System.out.flush();

        // Drain frames so the producer never blocks (from whichever reader is current: a resize swaps it).
        Thread drain = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                synchronized (readerRef) {
                    try {
                        Image img = readerRef[0].acquireLatestImage();
                        if (img != null) img.close();
                    } catch (RuntimeException ignored) { }
                }
                try { Thread.sleep(150); } catch (InterruptedException e) { return; }
            }
        });
        drain.setDaemon(true);
        drain.start();

        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            String cmd = line.trim();
            if (cmd.equals("quit")) break;
            if (cmd.startsWith("resize ")) {
                try {
                    String[] p = cmd.split("\\s+");
                    int nw = Integer.parseInt(p[1]), nh = Integer.parseInt(p[2]), nd = Integer.parseInt(p[3]);
                    // The surface must match the new size: a new reader, swapped in before the old one is closed.
                    ImageReader next = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 3);
                    vd.resize(nw, nh, nd);
                    vd.setSurface(next.getSurface());
                    synchronized (readerRef) {
                        readerRef[0].close();
                        readerRef[0] = next;
                    }
                    System.out.println("resized=" + nw + "x" + nh + "@" + nd);
                } catch (Exception e) {
                    System.out.println("error=" + e);
                }
                System.out.flush();
            }
        }
        drain.interrupt();
        vd.release();
        synchronized (readerRef) { readerRef[0].close(); }
        System.out.println("released");
        System.exit(0);
    }
}
