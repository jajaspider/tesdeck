package com.tesdeck.server;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Injects multi-touch, scroll, keyboard (ASCII + Unicode/Korean via clipboard paste),
 * app launch, app icon rendering, and recent-apps discovery for a target displayId
 * (Android 14-17 compatible).
 */
public final class InputController {
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static final int ICON_SIZE_PX = 96;
    private static final int MAX_RECENTS = 16;

    private static final Pattern ACTIVITY_RECORD_PKG =
            Pattern.compile("ActivityRecord\\{[^}]+\\s+u\\d+\\s+([a-zA-Z0-9._]+)/[^\\s}]+");

    private static final class PointerState {
        final int clientId;
        final int slotId;
        float x;
        float y;
        float pressure;

        PointerState(int clientId, int slotId, float x, float y, float pressure) {
            this.clientId = clientId;
            this.slotId = slotId;
            this.x = x;
            this.y = y;
            this.pressure = pressure;
        }
    }

    private final Object inputManagerGlobal;
    private final Method injectInputEventMethod;
    private final Method setDisplayIdMethod;
    private final KeyCharacterMap virtualKcm;

    private final Map<Integer, PointerState> pointers = new LinkedHashMap<>();
    private final Map<String, byte[]> iconCache = new ConcurrentHashMap<>();
    private final Map<String, String> labelCache = new ConcurrentHashMap<>();
    private final Map<String, Integer> launcherIconResCache = new ConcurrentHashMap<>();
    private final Object iconRenderLock = new Object();
    private final Deque<String> recentPackages = new ArrayDeque<>();
    private long downTimeMs = 0L;
    private long lastTouchUptimeMs = 0L;
    private static final int MAX_ANDROID_POINTERS = 10;
    private static final long STALE_POINTER_TIMEOUT_MS = 4000L;

    public InputController() {
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = imgClass.getDeclaredMethod("getInstance");
            this.inputManagerGlobal = getInstance.invoke(null);
            this.injectInputEventMethod =
                    imgClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
            this.setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            this.virtualKcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        } catch (Throwable t) {
            throw new RuntimeException("Failed to initialize InputController reflection", t);
        }
    }

    public synchronized void resetPointers(int displayId) {
        if (pointers.isEmpty()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        dispatchMotion(displayId, MotionEvent.ACTION_CANCEL, now);
        pointers.clear();
        lastTouchUptimeMs = 0L;
    }

    private int allocateSlotId() {
        boolean[] used = new boolean[MAX_ANDROID_POINTERS];
        for (PointerState ps : pointers.values()) {
            if (ps.slotId >= 0 && ps.slotId < MAX_ANDROID_POINTERS) {
                used[ps.slotId] = true;
            }
        }
        for (int i = 0; i < MAX_ANDROID_POINTERS; i++) {
            if (!used[i]) {
                return i;
            }
        }
        return -1;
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
                // Recover cleanly if a previous pointerup was lost (e.g., browser hijack or drop)
                if (!pointers.isEmpty() && (now - lastTouchUptimeMs > STALE_POINTER_TIMEOUT_MS
                        || pointers.containsKey(pointerId)
                        || pointers.size() >= MAX_ANDROID_POINTERS)) {
                    dispatchMotion(displayId, MotionEvent.ACTION_CANCEL, now);
                    pointers.clear();
                }
                int slotId = allocateSlotId();
                if (slotId < 0) {
                    pointers.clear();
                    slotId = 0;
                }
                boolean first = pointers.isEmpty();
                if (first) {
                    downTimeMs = now;
                }
                pointers.put(pointerId, new PointerState(pointerId, slotId, x, y, 1.0f));
                lastTouchUptimeMs = now;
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
                lastTouchUptimeMs = now;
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
                lastTouchUptimeMs = now;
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
                lastTouchUptimeMs = 0L;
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
        injectKey(displayId, keyCode, 0);
    }

    public void injectKey(int displayId, int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        inject(down, displayId);
        inject(up, displayId);
    }

    public void wakeDisplay(int displayId) {
        if (displayId <= 0) return;
        injectKey(displayId, KeyEvent.KEYCODE_WAKEUP);
    }

    /**
     * Injects arbitrary text (ASCII, Korean/Hangul, Unicode) into the focused input field
     * on the given displayId.
     * - Pure printable ASCII uses KeyCharacterMap key events (works even when Display 0 is locked).
     * - Unicode / Korean sets the Android clipboard and injects KEYCODE_PASTE.
     *   Returns "device_locked" if Android Keyguard blocks clipboard writes while Display 0 is locked.
     */
    public String injectText(int displayId, String text, boolean submit) {
        if (text == null || text.isEmpty()) {
            if (submit) {
                injectKey(displayId, KeyEvent.KEYCODE_ENTER);
            }
            return "ok";
        }

        String status = "ok";
        boolean ok = false;
        if (isPrintableAscii(text)) {
            ok = injectAsciiViaKeyMap(displayId, text);
        }
        if (!ok) {
            if (isDeviceLocked()) {
                status = "device_locked";
            } else {
                ok = injectUnicodeViaClipboard(displayId, text);
                status = ok ? "ok" : "clipboard_failed";
            }
        }

        if (submit && "ok".equals(status)) {
            try {
                Thread.sleep(35);
            } catch (InterruptedException ignored) {
            }
            injectKey(displayId, KeyEvent.KEYCODE_ENTER);
        }
        return status;
    }

    private boolean isDeviceLocked() {
        try {
            android.app.KeyguardManager km =
                    (android.app.KeyguardManager) FakeContext.get().getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isDeviceLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isPrintableAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private boolean injectAsciiViaKeyMap(int displayId, String text) {
        if (virtualKcm == null) return false;
        KeyEvent[] events = virtualKcm.getEvents(text.toCharArray());
        if (events == null || events.length == 0) {
            return false;
        }
        for (KeyEvent ev : events) {
            inject(ev, displayId);
        }
        return true;
    }

    private boolean injectUnicodeViaClipboard(int displayId, String text) {
        boolean clipSet = setClipboardText(text);
        if (!clipSet) {
            return false;
        }
        try {
            Thread.sleep(40);
        } catch (InterruptedException ignored) {
        }
        injectKey(displayId, KeyEvent.KEYCODE_PASTE);
        return true;
    }

    private boolean setClipboardText(String text) {
        ClipData clip = ClipData.newPlainText("tesdeck", text);

        // Path 1: Direct IClipboard service reflection (reliable from shell UID 2000 on Android 12-17)
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getDeclaredMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "clipboard");
            if (binder != null) {
                Class<?> stubClass = Class.forName("android.content.IClipboard$Stub");
                Method asInterface = stubClass.getDeclaredMethod("asInterface", IBinder.class);
                Object clipboard = asInterface.invoke(null, binder);
                if (invokeSetPrimaryClip(clipboard, clip)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            System.err.println("[tesdeck] IClipboard reflection path failed: " + t.getMessage());
        }

        // Path 2: Standard ClipboardManager via FakeContext
        try {
            ClipboardManager cm = (ClipboardManager) FakeContext.get().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(clip);
                return true;
            }
        } catch (Throwable t) {
            System.err.println("[tesdeck] ClipboardManager fallback failed: " + t.getMessage());
        }

        return false;
    }

    private static boolean invokeSetPrimaryClip(Object clipboard, ClipData clip) {
        if (clipboard == null) return false;
        for (Method m : clipboard.getClass().getMethods()) {
            if (!"setPrimaryClip".equals(m.getName())) continue;
            Class<?>[] params = m.getParameterTypes();
            try {
                // Android 15-17: (ClipData, String callingPackage, String attributionTag, int userId, int deviceId)
                if (params.length == 5
                        && params[0] == ClipData.class
                        && params[1] == String.class
                        && params[2] == String.class
                        && params[3] == int.class
                        && params[4] == int.class) {
                    m.invoke(clipboard, clip, FakeContext.SHELL_PACKAGE, null, 0, 0);
                    return true;
                }
                // Android 13-14: (ClipData, String callingPackage, String attributionTag, int userId, int deviceId, boolean)
                if (params.length == 6
                        && params[0] == ClipData.class
                        && params[1] == String.class
                        && params[2] == String.class
                        && params[3] == int.class
                        && params[4] == int.class
                        && params[5] == boolean.class) {
                    m.invoke(clipboard, clip, FakeContext.SHELL_PACKAGE, null, 0, 0, false);
                    return true;
                }
                // Android 12-13: (ClipData, String callingPackage, String attributionTag, int userId)
                if (params.length == 4
                        && params[0] == ClipData.class
                        && params[1] == String.class
                        && params[2] == String.class
                        && params[3] == int.class) {
                    m.invoke(clipboard, clip, FakeContext.SHELL_PACKAGE, null, 0);
                    return true;
                }
                // Android 10-11: (ClipData, String callingPackage, int userId)
                if (params.length == 3
                        && params[0] == ClipData.class
                        && params[1] == String.class
                        && params[2] == int.class) {
                    m.invoke(clipboard, clip, FakeContext.SHELL_PACKAGE, 0);
                    return true;
                }
            } catch (Throwable t) {
                System.err.println("[tesdeck] setPrimaryClip overload(" + params.length + ") error: " + t.getMessage());
            }
        }
        return false;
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
            if (rc == 0) {
                recordRecentPackage(packageName);
            }
            return rc == 0;
        } catch (Throwable t) {
            System.err.println("[tesdeck] launchApp error: " + t.getMessage());
            return false;
        }
    }

    public boolean forceStopApp(String packageName) {
        if (packageName == null || packageName.isEmpty() || !packageName.matches("[a-zA-Z0-9._]+")) {
            return false;
        }
        try {
            Process proc = new ProcessBuilder("/system/bin/am", "force-stop", packageName)
                    .redirectErrorStream(true)
                    .start();
            int rc = proc.waitFor();
            synchronized (recentPackages) {
                recentPackages.remove(packageName);
            }
            return rc == 0;
        } catch (Throwable t) {
            System.err.println("[tesdeck] forceStopApp error: " + t.getMessage());
            return false;
        }
    }

    private void recordRecentPackage(String pkg) {
        if (isLauncherOrSystemUi(pkg)) return;
        synchronized (recentPackages) {
            recentPackages.remove(pkg);
            recentPackages.addFirst(pkg);
            while (recentPackages.size() > MAX_RECENTS) {
                recentPackages.removeLast();
            }
        }
    }

    private static boolean isLauncherOrSystemUi(String pkg) {
        return pkg == null
                || "com.android.systemui".equals(pkg)
                || "com.sec.android.app.launcher".equals(pkg)
                || "com.google.android.apps.nexuslauncher".equals(pkg)
                || "com.android.launcher3".equals(pkg);
    }

    /**
     * Discovers currently running apps on the given VirtualDisplay (via dumpsys activity activities)
     * merged with MRU launched apps, returning label + package + active flag.
     */
    public JSONArray listRecentApps(int displayId) {
        JSONArray result = new JSONArray();
        Set<String> activeOnDisplay = queryActivePackagesOnDisplay(displayId);
        Set<String> ordered = new LinkedHashSet<>(activeOnDisplay);
        synchronized (recentPackages) {
            ordered.addAll(recentPackages);
        }

        for (String pkg : ordered) {
            if (isLauncherOrSystemUi(pkg)) continue;
            try {
                JSONObject item = new JSONObject();
                item.put("package", pkg);
                item.put("label", getAppLabel(pkg));
                item.put("active", activeOnDisplay.contains(pkg));
                result.put(item);
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private Set<String> queryActivePackagesOnDisplay(int displayId) {
        Set<String> pkgs = new LinkedHashSet<>();
        try {
            Process proc = new ProcessBuilder("/system/bin/dumpsys", "activity", "activities")
                    .redirectErrorStream(true)
                    .start();
            String displayHeader = "Display #" + displayId + " ";
            boolean inTargetDisplay = false;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("Display #")) {
                        inTargetDisplay = trimmed.startsWith(displayHeader);
                        continue;
                    }
                    if (!inTargetDisplay) continue;
                    if (trimmed.startsWith("ResumedActivity:") || trimmed.startsWith("mResumedActivity:")) {
                        break;
                    }
                    Matcher m = ACTIVITY_RECORD_PKG.matcher(line);
                    if (m.find()) {
                        String pkg = m.group(1);
                        if (!isLauncherOrSystemUi(pkg)) {
                            pkgs.add(pkg);
                            recordRecentPackage(pkg);
                        }
                    }
                }
            }
            proc.waitFor();
        } catch (Throwable t) {
            System.err.println("[tesdeck] queryActivePackagesOnDisplay error: " + t.getMessage());
        }
        return pkgs;
    }

    public String getAppLabel(String packageName) {
        String cached = labelCache.get(packageName);
        if (cached != null) return cached;
        try {
            PackageManager pm = FakeContext.get().getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            String label = cs != null ? cs.toString() : packageName;
            labelCache.put(packageName, label);
            return label;
        } catch (Throwable ignored) {
            return packageName;
        }
    }

    /**
     * Renders an installed app's static launcher icon to a cached 96x96 PNG.
     * Prefers the launcher Activity's icon resource over ApplicationInfo.icon and loads directly
     * from package resources first to avoid OEM dynamic LiveIconLoader hooks (e.g., Samsung
     * Clock/Calendar) that call system Settings providers under app_process.
     */
    public byte[] getAppIconPng(String packageName) {
        if (packageName == null || !packageName.matches("[a-zA-Z0-9._-]+")) {
            return null;
        }
        byte[] cached = iconCache.get(packageName);
        if (cached != null) {
            return cached;
        }
        synchronized (iconRenderLock) {
            cached = iconCache.get(packageName);
            if (cached != null) {
                return cached;
            }
            try {
                PackageManager pm = FakeContext.get().getPackageManager();
                ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
                Integer launcherResId = launcherIconResCache.get(packageName);

                int[] candidateResIds = new int[]{
                        launcherResId != null ? launcherResId : 0,
                        ai.icon
                };

                byte[] png = null;
                boolean triedUnbadged = false;
                try {
                    android.content.res.Resources res = pm.getResourcesForApplication(ai);
                    for (int i = 0; i < candidateResIds.length && png == null; i++) {
                        int resId = candidateResIds[i];
                        if (resId == 0) continue;
                        if (i == 1 && resId == candidateResIds[0]) continue;
                        Drawable d = loadDrawableFromResources(res, resId);
                        if (d != null) {
                            png = renderDrawableToPng(d);
                        }
                    }
                } catch (Throwable ignored) {
                }

                if (png == null) {
                    triedUnbadged = true;
                    Drawable d = ai.loadUnbadgedIcon(pm);
                    if (d != null) {
                        png = renderDrawableToPng(d);
                    }
                }

                if (png == null && !triedUnbadged) {
                    Drawable d = pm.getDefaultActivityIcon();
                    if (d != null) {
                        png = renderDrawableToPng(d);
                    }
                }

                if (png != null && png.length > 0) {
                    iconCache.put(packageName, png);
                    return png;
                }
                return null;
            } catch (Throwable t) {
                System.err.println("[tesdeck] getAppIconPng(" + packageName + ") error: " + t.getMessage());
                return null;
            }
        }
    }

    private static Drawable loadDrawableFromResources(android.content.res.Resources res, int resId) {
        try {
            Drawable d = res.getDrawableForDensity(resId, android.util.DisplayMetrics.DENSITY_XXHIGH, null);
            if (d != null) return d;
        } catch (Throwable ignored) {
        }
        try {
            return res.getDrawable(resId, null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static byte[] renderDrawableToPng(Drawable drawable) {
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);

            int iw = drawable.getIntrinsicWidth();
            int ih = drawable.getIntrinsicHeight();
            int left = 0;
            int top = 0;
            int right = ICON_SIZE_PX;
            int bottom = ICON_SIZE_PX;
            if (iw > 0 && ih > 0 && iw != ih) {
                float scale = Math.min((float) ICON_SIZE_PX / iw, (float) ICON_SIZE_PX / ih);
                int drawW = Math.max(1, Math.round(iw * scale));
                int drawH = Math.max(1, Math.round(ih * scale));
                left = (ICON_SIZE_PX - drawW) / 2;
                top = (ICON_SIZE_PX - drawH) / 2;
                right = left + drawW;
                bottom = top + drawH;
            }

            drawable.setBounds(left, top, right, bottom);
            drawable.draw(canvas);

            // Reject completely transparent/blank renders so callers can try the next fallback
            if (!hasVisiblePixels(bmp)) {
                return null;
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null) {
                bmp.recycle();
            }
        }
    }

    private static boolean hasVisiblePixels(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int step = 4;
        for (int y = 0; y < h; y += step) {
            for (int x = 0; x < w; x += step) {
                if ((bmp.getPixel(x, y) >>> 24) > 8) {
                    return true;
                }
            }
        }
        return false;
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
            List<ResolveInfo> infos = pm.queryIntentActivities(main, PackageManager.MATCH_ALL);
            infos.sort(Comparator.comparing(ri -> {
                CharSequence label = ri.loadLabel(pm);
                return label != null ? label.toString().toLowerCase() : ri.activityInfo.packageName;
            }));
            Set<String> seen = new LinkedHashSet<>();
            for (ResolveInfo ri : infos) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (!seen.add(pkg)) continue;
                CharSequence labelCs = ri.loadLabel(pm);
                String rawLabel = labelCs != null ? labelCs.toString() : pkg;
                String label = rawLabel.replaceAll("[\\s\\u00A0]+", " ").trim();
                if (label.isEmpty()) label = pkg;
                labelCache.put(pkg, label);
                int iconRes = ri.activityInfo.getIconResource();
                if (iconRes != 0) {
                    launcherIconResCache.put(pkg, iconRes);
                }

                JSONObject item = new JSONObject();
                item.put("package", pkg);
                item.put("label", label);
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
        MotionEvent ev = null;
        try {
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
            int i = 0;
            for (PointerState ps : pointers.values()) {
                props[i] = new MotionEvent.PointerProperties();
                props[i].id = ps.slotId;
                props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;

                coords[i] = new MotionEvent.PointerCoords();
                coords[i].x = ps.x;
                coords[i].y = ps.y;
                coords[i].pressure = ps.pressure;
                coords[i].size = 1.0f;
                i++;
            }

            ev = MotionEvent.obtain(
                    downTimeMs, eventTimeMs, action,
                    count, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0
            );
            inject(ev, displayId);
        } catch (Throwable t) {
            System.err.println("[tesdeck] dispatchMotion error: " + t.getMessage());
            pointers.clear();
        } finally {
            if (ev != null) {
                ev.recycle();
            }
        }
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
