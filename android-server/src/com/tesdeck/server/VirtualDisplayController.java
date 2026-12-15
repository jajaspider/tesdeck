package com.tesdeck.server;

import android.content.Context;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.projection.MediaProjection;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * Manages an independent Android VirtualDisplay (or physical display mirror)
 * using DisplayManagerGlobal + VirtualDisplayConfig.Builder (Android 14-17 compatible).
 */
public final class VirtualDisplayController {
    // android.hardware.display.DisplayManager virtual display flags
    private static final int VIRTUAL_DISPLAY_FLAG_PUBLIC = 1 << 0;
    private static final int VIRTUAL_DISPLAY_FLAG_PRESENTATION = 1 << 1;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR = 1 << 4;
    private static final int VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    private static final int VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 << 10;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 << 14;

    private VirtualDisplay virtualDisplay;
    private int displayId = Display.INVALID_DISPLAY;
    private int width;
    private int height;
    private int dpi;
    private boolean mirrorMode;
    private boolean showSystemDecorations;

    public synchronized void create(
            int width,
            int height,
            int dpi,
            float requestedFps,
            boolean mirrorMode,
            boolean showSystemDecorations,
            Surface surface
    ) {
        release();

        this.width = alignEven(width);
        this.height = alignEven(height);
        this.dpi = dpi;
        this.mirrorMode = mirrorMode;
        this.showSystemDecorations = showSystemDecorations;

        Context ctx = FakeContext.get();
        int flags;
        if (mirrorMode) {
            flags = VIRTUAL_DISPLAY_FLAG_PUBLIC | VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
        } else {
            flags = VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                    | VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
                    | VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
                    | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
                    | VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
                    | VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
            if (showSystemDecorations) {
                flags |= VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS
                        | VIRTUAL_DISPLAY_FLAG_PRESENTATION;
            }
        }

        try {
            VirtualDisplayConfig.Builder builder =
                    new VirtualDisplayConfig.Builder("tesdeck", this.width, this.height, this.dpi);
            builder.setFlags(flags);
            if (surface != null) {
                builder.setSurface(surface);
            }
            invokeOptionalBuilderMethod(builder, "setRequestedRefreshRate", float.class, requestedFps);
            if (mirrorMode) {
                invokeOptionalBuilderMethod(builder, "setDisplayIdToMirror", int.class, Display.DEFAULT_DISPLAY);
            }

            VirtualDisplayConfig config = builder.build();
            this.virtualDisplay = createViaDisplayManagerGlobal(ctx, config);
            if (this.virtualDisplay == null) {
                throw new IllegalStateException("createVirtualDisplay returned null");
            }
            Display display = this.virtualDisplay.getDisplay();
            this.displayId = (display != null) ? display.getDisplayId() : Display.INVALID_DISPLAY;
            System.out.println("[tesdeck] VirtualDisplay created: displayId=" + this.displayId
                    + " size=" + this.width + "x" + this.height
                    + " dpi=" + this.dpi
                    + " mirror=" + mirrorMode
                    + " decor=" + showSystemDecorations);
        } catch (Throwable t) {
            release();
            throw new RuntimeException("Failed to create VirtualDisplay", t);
        }
    }

    private static VirtualDisplay createViaDisplayManagerGlobal(Context ctx, VirtualDisplayConfig config) throws Exception {
        Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Method getInstance = dmgClass.getDeclaredMethod("getInstance");
        Object dmg = getInstance.invoke(null);

        // Android 14-17 signature:
        // createVirtualDisplay(Context, MediaProjection, VirtualDisplayConfig, VirtualDisplay.Callback, Executor)
        try {
            Method m = dmgClass.getDeclaredMethod(
                    "createVirtualDisplay",
                    Context.class,
                    MediaProjection.class,
                    VirtualDisplayConfig.class,
                    VirtualDisplay.Callback.class,
                    Executor.class
            );
            return (VirtualDisplay) m.invoke(dmg, ctx, null, config, null, null);
        } catch (NoSuchMethodException e) {
            // Fallback for older signature with Handler
            Method m = dmgClass.getDeclaredMethod(
                    "createVirtualDisplay",
                    Context.class,
                    MediaProjection.class,
                    VirtualDisplayConfig.class,
                    VirtualDisplay.Callback.class,
                    Executor.class,
                    Context.class
            );
            return (VirtualDisplay) m.invoke(dmg, ctx, null, config, null, null, null);
        }
    }

    private static void invokeOptionalBuilderMethod(
            VirtualDisplayConfig.Builder builder,
            String name,
            Class<?> paramType,
            Object value
    ) {
        try {
            Method m = VirtualDisplayConfig.Builder.class.getMethod(name, paramType);
            m.invoke(builder, value);
        } catch (Throwable t) {
            System.err.println("[tesdeck] Optional builder method " + name + " unavailable: " + t.getMessage());
        }
    }

    public synchronized void setSurface(Surface surface) {
        if (virtualDisplay != null) {
            virtualDisplay.setSurface(surface);
        }
    }

    public synchronized void resize(int width, int height, int dpi) {
        this.width = alignEven(width);
        this.height = alignEven(height);
        this.dpi = dpi;
        if (virtualDisplay != null) {
            virtualDisplay.resize(this.width, this.height, this.dpi);
            System.out.println("[tesdeck] VirtualDisplay resized: " + this.width + "x" + this.height + " dpi=" + this.dpi);
        }
    }

    public synchronized void release() {
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Throwable ignored) {
            }
            virtualDisplay = null;
        }
        displayId = Display.INVALID_DISPLAY;
    }

    public int getDisplayId() {
        return mirrorMode ? Display.DEFAULT_DISPLAY : displayId;
    }

    public int getVirtualDisplayId() {
        return displayId;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getDpi() {
        return dpi;
    }

    public boolean isMirrorMode() {
        return mirrorMode;
    }

    public boolean isShowSystemDecorations() {
        return showSystemDecorations;
    }

    public static int alignEven(int v) {
        int clamped = Math.max(320, Math.min(2560, v));
        return clamped & ~1;
    }
}
