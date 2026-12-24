package com.tesdeck.server;

import android.content.Context;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Privileged (UID 2000 shell) Galaxy/Android network controller invoked exclusively via
 * authenticated loopback control requests from the tesdeck app (e.g. Car Bluetooth Automation).
 *
 * Uses verified Android 14-17 APIs:
 * - Wi-Fi: cmd wifi set-wifi-enabled enabled|disabled
 * - Mobile Data: cmd phone data enable|disable
 * - Mobile Hotspot: android.net.TetheringManager (TETHER_PRIVILEGED)
 */
public final class DeviceNetworkController {
    private static final int TETHERING_WIFI = 0;

    private DeviceNetworkController() {
    }

    public static JSONObject apply(String wifiAction, String dataAction, String hotspotAction) {
        JSONObject res = new JSONObject();
        boolean overallOk = true;
        try {
            if ("off".equalsIgnoreCase(hotspotAction)) {
                String r = setHotspotEnabled(false);
                res.put("hotspot", r);
                if (!r.startsWith("ok")) overallOk = false;
            }

            if ("off".equalsIgnoreCase(wifiAction)) {
                String r = setWifiEnabled(false);
                res.put("wifi", r);
                if (!r.startsWith("ok")) overallOk = false;
            } else if ("on".equalsIgnoreCase(wifiAction)) {
                String r = setWifiEnabled(true);
                res.put("wifi", r);
                if (!r.startsWith("ok")) overallOk = false;
            }

            if ("on".equalsIgnoreCase(dataAction)) {
                String r = setMobileDataEnabled(true);
                res.put("data", r);
                if (!r.startsWith("ok")) overallOk = false;
            } else if ("off".equalsIgnoreCase(dataAction)) {
                String r = setMobileDataEnabled(false);
                res.put("data", r);
                if (!r.startsWith("ok")) overallOk = false;
            }

            if ("on".equalsIgnoreCase(hotspotAction)) {
                // Brief settle if Wi-Fi was just turned off
                if ("off".equalsIgnoreCase(wifiAction)) {
                    try {
                        Thread.sleep(350);
                    } catch (InterruptedException ignored) {
                    }
                }
                String r = setHotspotEnabled(true);
                res.put("hotspot", r);
                if (!r.startsWith("ok")) overallOk = false;
            }

            res.put("ok", overallOk);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    public static String setWifiEnabled(boolean enabled) {
        return runCmd("/system/bin/cmd", "wifi", "set-wifi-enabled", enabled ? "enabled" : "disabled");
    }

    public static String setMobileDataEnabled(boolean enabled) {
        return runCmd("/system/bin/cmd", "phone", "data", enabled ? "enable" : "disable");
    }

    private static Object obtainTetheringManager() throws Exception {
        Context ctx = FakeContext.get();
        // Construct TetheringManager directly with FakeContext so getOpPackageName() is "com.android.shell"
        // (matching UID 2000). ctx.getSystemService("tethering") delegates to systemContext ("android"),
        // which Android 14-17 TetheringService rejects with TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION (14).
        try {
            Class<?> tmClass = Class.forName("android.net.TetheringManager");
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getSvc = smClass.getMethod("getService", String.class);
            Supplier<IBinder> supplier = () -> {
                try {
                    return (IBinder) getSvc.invoke(null, "tethering");
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            };
            Constructor<?> ctor = tmClass.getDeclaredConstructor(Context.class, Supplier.class);
            ctor.setAccessible(true);
            return ctor.newInstance(ctx, supplier);
        } catch (Throwable ignored) {
            return ctx.getSystemService("tethering");
        }
    }

    public static String setHotspotEnabled(boolean enabled) {
        try {
            Object tm = obtainTetheringManager();
            if (tm == null) {
                return "error:tethering_service_null";
            }
            Class<?> tmClass = tm.getClass();

            if (!enabled) {
                Method stop = tmClass.getMethod("stopTethering", int.class);
                stop.invoke(tm, TETHERING_WIFI);
                return "ok:stopped";
            }

            // Build TetheringManager.TetheringRequest(TETHERING_WIFI) with entitlement check bypassed
            Class<?> reqClass = Class.forName("android.net.TetheringManager$TetheringRequest");
            Class<?> builderClass = Class.forName("android.net.TetheringManager$TetheringRequest$Builder");
            Constructor<?> ctor = builderClass.getConstructor(int.class);
            Object builder = ctor.newInstance(TETHERING_WIFI);
            try {
                Method noUi = builderClass.getMethod("setShouldShowEntitlementUi", boolean.class);
                noUi.invoke(builder, false);
            } catch (Throwable ignored) {
            }
            try {
                Method exempt = builderClass.getMethod("setExemptFromEntitlementCheck", boolean.class);
                exempt.invoke(builder, true);
            } catch (Throwable ignored) {
            }
            Object req = builderClass.getMethod("build").invoke(builder);

            Class<?> cbClass = Class.forName("android.net.TetheringManager$StartTetheringCallback");
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<String> cbResult = new AtomicReference<>("ok:requested");

            Object callback = Proxy.newProxyInstance(
                    cbClass.getClassLoader(),
                    new Class<?>[]{cbClass},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("onTetheringStarted".equals(name)) {
                            cbResult.set("ok:started");
                            latch.countDown();
                        } else if ("onTetheringFailed".equals(name)) {
                            Object code = (args != null && args.length > 0) ? args[0] : "?";
                            cbResult.set("error:tethering_failed_" + code);
                            latch.countDown();
                        }
                        return null;
                    }
            );

            Executor directExec = Runnable::run;
            Method start = tmClass.getMethod("startTethering", reqClass, Executor.class, cbClass);
            start.invoke(tm, req, directExec, callback);
            latch.await(5, TimeUnit.SECONDS);
            return cbResult.get();
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.err.println("[tesdeck] setHotspotEnabled(" + enabled + ") error: " + cause.getMessage());
            return "error:" + cause.getClass().getSimpleName() + ":" + cause.getMessage();
        }
    }

    private static String runCmd(String... args) {
        try {
            Process proc = new ProcessBuilder(args).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(line.trim());
                }
            }
            int code = proc.waitFor();
            return (code == 0) ? ("ok:" + sb) : ("error:exit_" + code + ":" + sb);
        } catch (Throwable t) {
            return "error:" + t.getMessage();
        }
    }
}
