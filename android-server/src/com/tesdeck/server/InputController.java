package com.tesdeck.server;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Injects multi-touch, scroll, and key events directly into a target displayId
 * via InputManagerGlobal + InputEvent.setDisplayId (Android 14-17 compatible).
 */
public final class InputController {
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private static final class PointerState {
        final int pointerId;
        float x;
        float y;
        float pressure;

        PointerState(int pointerId, float x, float y, float pressure) {
            this.pointerId = pointerId;
            this.x = x;
            this.y = y;
            this.pressure = pressure;
        }
    }

    private final Object inputManagerGlobal;
    private final Method injectInputEventMethod;
    private final Method setDisplayIdMethod;

    private final Map<Integer, PointerState> pointers = new LinkedHashMap<>();
    private long downTimeMs = 0L;

    public InputController() {
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = imgClass.getDeclaredMethod("getInstance");
            this.inputManagerGlobal = getInstance.invoke(null);
            this.injectInputEventMethod =
                    imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
            this.setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable t) {
            throw new RuntimeException("Failed to initialize InputController reflection", t);
        }
    }

    public synchronized void handleTouch(
            int displayId,
            int displayWidth,
            int displayHeight,
            String action,
            int pointerId,
            float normX,
            float normY
    ) {
        float x = clamp(normX, 0f, 1f) * displayWidth;
        float y = clamp(normY, 0f, 1f) * displayHeight;
        long now = SystemClock.uptimeMillis();

        switch (action) {
            case "down": {
                boolean first = pointers.isEmpty();
                if (first) {
                    downTimeMs = now;
                }
                pointers.put(pointerId, new PointerState(pointerId, x, y, 1.0f));
                int idx = indexOfPointer(pointerId);
                int motionAction = first
                        ? MotionEvent.ACTION_DOWN
                        : (MotionEvent.ACTION_POINTER_DOWN | (idx << MotionEvent.ACTION_POINTER_INDEX_SHIFT));
                dispatchMotion(displayId, motionAction, now);
                break;
            }
            case "move": {
                PointerState state = pointers.get(pointerId);
                if (state == null) {
                    return;
                }
                state.x = x;
                state.y = y;
                dispatchMotion(displayId, MotionEvent.ACTION_MOVE, now);
                break;
            }
            case "up": {
                PointerState state = pointers.get(pointerId);
                if (state == null) {
                    return;
                }
                state.x = x;
                state.y = y;
                state.pressure = 0.0f;
                int idx = indexOfPointer(pointerId);
                boolean last = pointers.size() == 1;
                int motionAction = last
                        ? MotionEvent.ACTION_UP
                        : (MotionEvent.ACTION_POINTER_UP | (idx << MotionEvent.ACTION_POINTER_INDEX_SHIFT));
                dispatchMotion(displayId, motionAction, now);
                pointers.remove(pointerId);
                break;
            }
            case "cancel": {
                if (pointers.isEmpty()) {
                    return;
                }
                dispatchMotion(displayId, MotionEvent.ACTION_CANCEL, now);
                pointers.clear();
                break;
            }
            default:
                break;
        }
    }

    public synchronized void handleScroll(
            int displayId,
            int displayWidth,
            int displayHeight,
            float normX,
            float normY,
            float vScroll,
            float hScroll
    ) {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = clamp(normX, 0f, 1f) * displayWidth;
        coords[0].y = clamp(normY, 0f, 1f) * displayHeight;
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);

        MotionEvent ev = MotionEvent.obtain(
                now, now, MotionEvent.ACTION_SCROLL,
                1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0
        );
        inject(ev, displayId);
        ev.recycle();
    }

    public void injectKey(int displayId, int keyCode) {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0, 0,
                -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        inject(down, displayId);
        inject(up, displayId);
    }

    /**
     * Navigates a VirtualDisplay to its real Android Secondary Home launcher activity
     * (e.g., SecondaryLauncher on One UI or AOSP SecondaryHome on Pixel/generic Android).
     */
    public boolean launchSecondaryHome(int displayId) {
        try {
            String component = resolveSecondaryHomeComponent();
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("--display");
            cmd.add(String.valueOf(displayId));
            if (component != null && component.contains("/")) {
                cmd.add("-n");
                cmd.add(component);
            } else {
                cmd.add("-a");
                cmd.add(Intent.ACTION_MAIN);
                cmd.add("-c");
                cmd.add(Intent.CATEGORY_SECONDARY_HOME);
            }
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    System.out.println("[tesdeck] home(display=" + displayId + "): " + line);
                }
            }
            return proc.waitFor() == 0;
        } catch (Throwable t) {
            System.err.println("[tesdeck] launchSecondaryHome error: " + t.getMessage());
            return false;
        }
    }

    private String resolveSecondaryHomeComponent() {
        try {
            PackageManager pm = FakeContext.get().getPackageManager();
            Intent secHome = new Intent(Intent.ACTION_MAIN);
            secHome.addCategory(Intent.CATEGORY_SECONDARY_HOME);
            List<ResolveInfo> infos = pm.queryIntentActivities(secHome, 0);
            String fallback = null;
            for (ResolveInfo ri : infos) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                String cls = ri.activityInfo.name;
                String comp = pkg + "/" + cls;
                // Skip cover/subscreen SystemUI activities; prefer real launcher package
                if (!"com.android.systemui".equals(pkg)) {
                    return comp;
                }
                if (fallback == null) {
                    fallback = comp;
                }
            }
            if (fallback != null) {
                return fallback;
            }
            // Fallback to default HOME launcher if no SECONDARY_HOME exists
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName + "/" + ri.activityInfo.name;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public boolean launchApp(String packageName, int displayId) {
        if (packageName == null || packageName.isEmpty() || !packageName.matches("[a-zA-Z0-9._]+")) {
            return false;
        }
        try {
            String component = resolveLauncherComponent(packageName);
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("--display");
            cmd.add(String.valueOf(displayId));
            cmd.add("--windowingMode");
            cmd.add("1");
            if (component != null && component.contains("/")) {
                cmd.add("-n");
                cmd.add(component);
            } else {
                cmd.add("-a");
                cmd.add(Intent.ACTION_MAIN);
                cmd.add("-c");
                cmd.add(Intent.CATEGORY_LAUNCHER);
                cmd.add("-p");
                cmd.add(packageName);
            }
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    System.out.println("[tesdeck] launch(" + packageName + "): " + line);
                }
            }
            int rc = proc.waitFor();
            return rc == 0;
        } catch (Throwable t) {
            System.err.println("[tesdeck] launchApp error: " + t.getMessage());
            return false;
        }
    }

    private String resolveLauncherComponent(String packageName) {
        try {
            Context ctx = FakeContext.get();
            PackageManager pm = ctx.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(packageName);
            if (intent != null && intent.getComponent() != null) {
                return intent.getComponent().flattenToShortString();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public JSONArray listLaunchableApps() {
        JSONArray result = new JSONArray();
        try {
            Context ctx = FakeContext.get();
            PackageManager pm = ctx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> infos = pm.queryIntentActivities(main, 0);
            infos.sort(Comparator.comparing(ri -> {
                CharSequence label = ri.loadLabel(pm);
                return label != null ? label.toString().toLowerCase() : ri.activityInfo.packageName;
            }));
            for (ResolveInfo ri : infos) {
                if (ri.activityInfo == null) continue;
                JSONObject item = new JSONObject();
                CharSequence label = ri.loadLabel(pm);
                item.put("package", ri.activityInfo.packageName);
                item.put("label", label != null ? label.toString() : ri.activityInfo.packageName);
                result.put(item);
            }
        } catch (Throwable t) {
            System.err.println("[tesdeck] listLaunchableApps error: " + t.getMessage());
        }
        return result;
    }

    private int indexOfPointer(int pointerId) {
        int i = 0;
        for (Integer id : pointers.keySet()) {
            if (id == pointerId) {
                return i;
            }
            i++;
        }
        return 0;
    }

    private void dispatchMotion(int displayId, int action, long eventTimeMs) {
        int count = pointers.size();
        if (count == 0) {
            return;
        }
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        int i = 0;
        for (PointerState ps : pointers.values()) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = ps.pointerId;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;

            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = ps.x;
            coords[i].y = ps.y;
            coords[i].pressure = ps.pressure;
            coords[i].size = 1.0f;
            i++;
        }

        MotionEvent ev = MotionEvent.obtain(
                downTimeMs, eventTimeMs, action,
                count, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        inject(ev, displayId);
        ev.recycle();
    }

    private void inject(InputEvent event, int displayId) {
        try {
            setDisplayIdMethod.invoke(event, displayId);
            injectInputEventMethod.invoke(inputManagerGlobal, event, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable t) {
            System.err.println("[tesdeck] injectInputEvent error: " + t.getMessage());
        }
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
