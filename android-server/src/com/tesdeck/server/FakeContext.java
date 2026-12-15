package com.tesdeck.server;

import android.annotation.TargetApi;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

import java.lang.reflect.Method;

/**
 * Provides a shell-attributed Context when running inside app_process (UID 2000).
 * Ensures DisplayManagerGlobal and other system services accept calls from com.android.shell.
 */
public final class FakeContext extends ContextWrapper {
    public static final String SHELL_PACKAGE = "com.android.shell";

    private static Context instance;

    private FakeContext(Context base) {
        super(base);
    }

    public static synchronized Context get() {
        if (instance != null) {
            return instance;
        }
        try {
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper();
            }
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method systemMain = activityThreadClass.getDeclaredMethod("systemMain");
            Object activityThread = systemMain.invoke(null);
            Method getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext");
            Context systemContext = (Context) getSystemContext.invoke(activityThread);
            instance = new FakeContext(systemContext);
            return instance;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to initialize FakeContext", t);
        }
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    @TargetApi(Build.VERSION_CODES.S)
    public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }
}
