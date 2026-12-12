package com.mirearpet.offline;

import android.content.ComponentName;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputEvent;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Privileged shell-process helper executed via Shizuku's newProcess + app_process.
 * Emits detailed step-by-step LOG lines to stdout for real-device debugging.
 */
public final class RearShellHelper {

    private static final class TaskInfo {
        final int rootId;
        final int displayId;
        final boolean visible;
        final String topComponent;
        final int childCount;

        TaskInfo(int rootId, int displayId, boolean visible, String topComponent, int childCount) {
            this.rootId = rootId;
            this.displayId = displayId;
            this.visible = visible;
            this.topComponent = topComponent;
            this.childCount = childCount;
        }
    }

    public static void main(String[] args) {
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable ignored) {}

            if (args == null || args.length < 2) {
                System.out.println("FAIL:invalid_args");
                System.exit(2);
            }

            String mode = args[0];
            String pkg = args[1];
            System.out.println("LOG:start mode=" + mode + " pkg=" + pkg + " uid=" + android.os.Process.myUid());

            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager");
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm == null) {
                System.out.println("FAIL:atm_null");
                System.exit(1);
            }

            Method getRoots = atmClass.getMethod("getAllRootTaskInfos");
            Method moveRoot = atmClass.getMethod("moveRootTaskToDisplay", int.class, int.class);

            if ("diag".equals(mode)) {
                dumpEnvironment(atm, getRoots, pkg);
                System.out.println("OK:diag");
                System.exit(0);
            }

            if ("withdraw".equals(mode)) {
                handleWithdraw(atm, atmClass, getRoots, pkg);
                return;
            }

            if ("wake".equals(mode) && args.length >= 3 && "1".equals(args[2])) {
                int targetDisp = 1;
                wakeDisplay(targetDisp);
                System.out.println("OK:woke:display=" + targetDisp);
                System.exit(0);
            }

            if ("keepalive".equals(mode) && args.length >= 4 && "1".equals(args[2])) {
                int targetDisp = 1;
                handleKeepAlive(atm, atmClass, getRoots, moveRoot, pkg, targetDisp, Boolean.parseBoolean(args[3]));
                return;
            }

            if (args.length < 4 || !"1".equals(args[2])) {
                System.out.println("FAIL:invalid_rear_display");
                System.exit(2);
            }

            String url = args[3];
            String result;
            switch (mode) {
                case "guard_repin":
                    result = refront(atm, atmClass, getRoots, moveRoot, pkg, url);
                    break;
                case "guard_recreate":
                    if (!isFrontOffAndLocked()) {
                        System.out.println("OK:defer_front_awake");
                        return;
                    }
                    result = startRear(atm, atmClass, getRoots, pkg, url, mode);
                    break;
                case "guard_start":
                    result = startRear(atm, atmClass, getRoots, pkg, url, mode);
                    break;
                case "project":
                    result = refront(atm, atmClass, getRoots, moveRoot, pkg, url);
                    if ("OK:no_rear_task".equals(result)) {
                        result = startRear(atm, atmClass, getRoots, pkg, url, mode);
                    }
                    break;
                default:
                    result = "FAIL:invalid_args";
            }
            System.out.println(result);
            if (result.startsWith("FAIL:")) System.exit(1);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("FAIL:exception:" + cause.getClass().getSimpleName() + ":" + oneLine(String.valueOf(cause.getMessage())));
            System.exit(1);
        }
    }

    private static void dumpEnvironment(Object atm, Method getRoots, String pkg) throws Exception {
        dumpRoots("snapshot", atm, getRoots, pkg);
        String disp = runCmd("sh", "-c",
                "dumpsys display | grep -E 'mState=|DisplayDeviceInfo\\{|DisplayViewport\\{' | head -n 20");
        System.out.println("LOG:displays=" + oneLine(disp, 500));
        String win = runCmd("sh", "-c",
                "dumpsys window displays | grep -E 'Display: mDisplayId=|mCurrentFocus=|mFocusedApp=|Window\\{.*(" + pkg + "|subscreen)' | head -n 25");
        System.out.println("LOG:windows=" + oneLine(win, 600));
    }

    private static void dumpRoots(String label, Object atm, Method getRoots, String pkg) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) {
            System.out.println("LOG:roots_" + label + "=null");
            return;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "null";
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            boolean relevant = vis || dId != 0 || topStr.contains(pkg) || topStr.contains("subscreen");
            if (relevant && count < 12) {
                sb.append("{id=").append(rootId)
                        .append(",d=").append(dId)
                        .append(",vis=").append(vis)
                        .append(",ch=").append(nChildren)
                        .append(",top=").append(topStr)
                        .append("} ");
                count++;
            }
        }
        System.out.println("LOG:roots_" + label + "(total=" + roots.size() + ")=" + sb.toString().trim());
    }

    private static Method acquireRearWakeLock(Class<?> api, Object power, IBinder token, int displayId)
            throws ReflectiveOperationException {
        for (Method method : api.getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!"acquireWakeLock".equals(method.getName()) || types.length < 7 || types.length > 9
                    || types[0] != IBinder.class || types[1] != int.class
                    || types[2] != String.class || types[3] != String.class
                    || types[4] != android.os.WorkSource.class || types[5] != String.class) continue;
            int displayIndex = -1;
            for (int i = 6; i < types.length; i++) {
                if (types[i] == int.class) {
                    if (displayIndex != -1) {
                        displayIndex = -1;
                        break;
                    }
                    displayIndex = i;
                } else if (types[i].isPrimitive() && types[i] != boolean.class && types[i] != long.class) {
                    displayIndex = -1;
                    break;
                }
            }
            if (displayIndex == -1) continue;
            Object[] args = new Object[types.length];
            args[0] = token;
            args[1] = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK;
            args[2] = "MiRearPet::rear-screen-on";
            args[3] = "com.android.shell";
            for (int i = 6; i < types.length; i++) {
                if (types[i] == boolean.class) args[i] = false;
                if (types[i] == long.class) args[i] = 0L;
            }
            args[displayIndex] = displayId;
            try {
                method.invoke(power, args);
                return method;
            } catch (ReflectiveOperationException e) {
                System.out.println("WAKELOCK:INVOKE_FAILED " + oneLine(e.toString()));
            }
        }
        System.out.println("WAKELOCK:NO_MATCH");
        return null;
    }

    /**
     * Persistent shell daemon held while Guard Mode is enabled:
     * 1) Acquires a rear-display-only SCREEN_BRIGHT_WAKE_LOCK on displayId=1 (identical to MRSS RearPowerControl)
     *    so locking Display 0 does NOT automatically blank Display 1.
     * 2) Listens on stdin for "refront" / "wake" / "pause_lock" / "resume_lock" / "quit" commands with 0% idle CPU.
     */
    private static void handleKeepAlive(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                        String pkg, int displayId, boolean cameraPaused) {
        Object power = null;
        Class<?> powerApi = null;
        Method releaseMethod = null;
        android.os.Binder wakeToken = new android.os.Binder();
        boolean lockHeld = false;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder powerBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "power");
            powerApi = Class.forName("android.os.IPowerManager");
            power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, powerBinder);
            releaseMethod = powerApi.getMethod("releaseWakeLock", IBinder.class, int.class);

            if (!cameraPaused) {
                lockHeld = acquireRearWakeLock(powerApi, power, wakeToken, displayId) != null;
                if (lockHeld) System.out.println("LOG:rear_wakelock=ACQUIRED displayId=" + displayId);
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("LOG:rear_wakelock=ERR:" + c.getClass().getSimpleName() + ":" + oneLine(String.valueOf(c.getMessage()), 160));
        }
        System.out.flush();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while ((line = br.readLine()) != null) {
                String cmd = line.trim();
                if ("quit".equals(cmd)) break;
                if ("pause_lock".equals(cmd)) {
                    cameraPaused = true;
                    if (lockHeld && power != null && releaseMethod != null) {
                        try {
                            releaseMethod.invoke(power, wakeToken, 0);
                            lockHeld = false;
                            System.out.println("LOG:rear_wakelock=PAUSED_FOR_CAMERA");
                        } catch (Throwable t) {
                            System.out.println("LOG:rear_wakelock_pause_err=" + oneLine(String.valueOf(t.getMessage()), 120));
                        }
                    }
                    System.out.flush();
                } else if ("resume_lock".equals(cmd)) {
                    cameraPaused = false;
                    if (!lockHeld && power != null && powerApi != null) {
                        try {
                            lockHeld = acquireRearWakeLock(powerApi, power, wakeToken, displayId) != null;
                            if (lockHeld) System.out.println("LOG:rear_wakelock=RESUMED displayId=" + displayId);
                        } catch (ReflectiveOperationException e) {
                            System.out.println("WAKELOCK:RESUME_FAILED " + oneLine(e.toString()));
                        }
                    }
                    System.out.flush();
                } else if ("wake".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:wake_skip=camera_paused");
                        } else {
                            String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
                            if (blocker != null) {
                                System.out.println("LOG:wake_skip=" + blocker);
                            } else {
                                wakeDisplay(displayId);
                            }
                        }
                    } catch (Throwable ignored) {}
                    System.out.flush();
                } else if ("refront".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:lock_refront_skip=camera_paused");
                            System.out.flush();
                            continue;
                        }
                        String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
                        if (blocker != null) {
                            System.out.println("LOG:lock_refront_skip=" + blocker);
                            System.out.flush();
                            continue;
                        }
                        System.out.println(refront(atm, atmClass, getRoots, moveRoot, pkg,
                                "file:///android_asset/pet.html"));
                    } catch (Throwable t) {
                        System.out.println("LOG:lock_refront_err=" + oneLine(String.valueOf(t.getMessage()), 140));
                    }
                    System.out.flush();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (lockHeld && power != null && releaseMethod != null) {
                try {
                    releaseMethod.invoke(power, wakeToken, 0);
                    System.out.println("LOG:rear_wakelock=RELEASED");
                } catch (Throwable ignored) {}
            }
            System.out.flush();
        }
    }

    private static String refront(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                  String pkg, String url) throws Exception {
        TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
        for (int attempt = 0; attempt < 2; attempt++) {
            String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            String placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            if (task.visible) {
                wakeDisplay(1);
                return "OK:already_on_rear";
            }

            wakeDisplay(1);
            Thread.sleep(80);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            tryMoveTaskToFront(task.rootId);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            try {
                moveRoot.invoke(atm, task.rootId, 1);
            } catch (ReflectiveOperationException ignored) {}
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            trySetFocusedRootTask(atm, atmClass, task.rootId);
            Thread.sleep(220);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            if (task.visible) return "OK:refront_silent";
            System.out.println("LOG:refront_pending:attempt=" + (attempt + 1));
        }
        return startRear(atm, atmClass, getRoots, pkg, url, "refront");
    }

    private static String checkPlacement(Object atm, Class<?> atmClass, TaskInfo task) {
        if (task == null) return "OK:no_rear_task";
        if (task.displayId == 1) return null;
        tryRemoveTask(atm, atmClass, task.rootId);
        return "FAIL:wrong_display:" + task.displayId;
    }

    private static String startRear(Object atm, Class<?> atmClass, Method getRoots,
                                    String pkg, String url, String mode) throws Exception {
        String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
        if (blocker != null) return "OK:yield:" + blocker;
        if (getDisplayInfo(1) == null) return "FAIL:rear_display_unavailable";
        boolean refront = "refront".equals(mode);
        boolean recreate = "guard_recreate".equals(mode);
        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing != null || refront) {
            String placement = checkPlacement(atm, atmClass, existing);
            if (placement != null) return placement;
            if (!refront || existing.visible) return existing.visible ? "OK:already_on_rear" : "OK:refront_pending";
        }

        java.util.ArrayList<String> args = new java.util.ArrayList<>(java.util.Arrays.asList(
                "am", "start", "--display", "1", "-n", pkg + "/.RearPetActivity",
                "--es", "url", url, "--ez", "rear_mode", "true",
                "--ei", "target_display", "1"));
        if (refront) {
            args.add("--activity-reorder-to-front");
            args.add("--activity-single-top");
        } else if (recreate) {
            args.add("--activity-new-task");
            args.add("--activity-clear-task");
            if (!isFrontOffAndLocked()) return "OK:defer_front_awake";
        }
        String output = runCmd(args.toArray(new String[0]));
        long deadline = SystemClock.uptimeMillis() + 1900;
        boolean onRear = false;
        do {
            TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task != null) {
                String placement = checkPlacement(atm, atmClass, task);
                if (placement != null) return placement;
                onRear = true;
                if (task.visible) return refront ? "OK:refront_silent" : "OK:started_rear";
            }
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        System.out.println("LOG:rear_start=" + oneLine(output));
        return onRear ? "OK:refront_pending" : "OK:no_rear_task";
    }

    private static Object getDisplayInfo(int id) throws ReflectiveOperationException {
        Class<?> manager = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object global = manager.getMethod("getInstance").invoke(null);
        return manager.getMethod("getDisplayInfo", int.class).invoke(global, id);
    }

    private static boolean isFrontOffAndLocked() {
        try {
            Object info = getDisplayInfo(0);
            if (info == null || info.getClass().getField("state").getInt(info) != Display.STATE_OFF) {
                return false;
            }
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "window");
            Object window = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            return Boolean.TRUE.equals(Class.forName("android.view.IWindowManager")
                    .getMethod("isKeyguardLocked").invoke(window));
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("LOG:front_state_unconfirmed " + oneLine(e.toString()));
            return false;
        }
    }

    private static void handleWithdraw(Object atm, Class<?> atmClass, Method getRoots, String pkg) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task == null) break;
            tryRemoveTask(atm, atmClass, task.rootId);
            Thread.sleep(160);
        }
        System.out.println(findTask(atm, getRoots, pkg, "RearPetActivity") == null
                ? "OK:withdrawn" : "FAIL:withdraw_pending");
    }

    private static void trySetFocusedRootTask(Object atm, Class<?> atmClass, int rootId) {
        try {
            Method setFocused = atmClass.getMethod("setFocusedRootTask", int.class);
            setFocused.invoke(atm, rootId);
        } catch (Throwable ignored) {}
    }

    private static void tryMoveTaskToFront(int taskId) {
        try {
            IBinder amBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity");
            Object am = Class.forName("android.app.IActivityManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, amBinder);
            if (am != null) {
                Method m = am.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(am, null, "com.android.shell", taskId, 0, null);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm != null) {
                Method m = atm.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(atm, null, "com.android.shell", taskId, 0, null);
            }
        } catch (Throwable ignored) {}
    }

    private static void tryRemoveTask(Object atm, Class<?> atmClass, int taskId) {
        try {
            Method removeTask = atmClass.getMethod("removeTask", int.class);
            Object res = removeTask.invoke(atm, taskId);
            System.out.println("LOG:removeTask(" + taskId + ")=" + res);
        } catch (Throwable t) {
            System.out.println("LOG:removeTask_err=" + oneLine(String.valueOf(t.getMessage()), 100));
        }
    }

    private static String findYieldBlocker(Object atm, Method getRoots, String pkg, int targetDisplayId) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            if (!vis) continue;
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "";
            String[] names = (String[]) type.getField("childTaskNames").get(root);

            if (dId == 0) {
                if (isCameraComponent(topStr) || isProtectedRearComponent(topStr)) {
                    return "front_busy:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (isCameraComponent(n) || isProtectedRearComponent(n)) {
                            return "front_busy:" + n;
                        }
                    }
                }
            } else if (dId == targetDisplayId) {
                if (topStr.startsWith(pkg + "/")) continue;
                if (isCameraComponent(topStr)) {
                    return "rear_camera:" + topStr;
                }
                if (isProtectedRearComponent(topStr)) {
                    return "rear_system:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (n == null || n.contains(pkg)) continue;
                        if (isCameraComponent(n)) return "rear_camera:" + n;
                        if (isProtectedRearComponent(n)) return "rear_system:" + n;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isCameraComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("com.android.camera")
                || s.contains("com.miui.camera")
                || s.contains("com.xiaomi.camera")
                || s.contains("googlecamera")
                || s.contains("camera")
                || s.contains("camcorder")
                || s.contains("qrcode")
                || s.contains("scanner")
                || s.contains("scanui")
                || s.contains("sightcapture");
    }

    private static boolean isProtectedRearComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("incallui")
                || s.contains("incomingcall")
                || s.contains("in_call")
                || s.contains("telecom")
                || s.contains("dialer")
                || s.contains("voip")
                || s.contains("deskclock")
                || s.contains("alarm")
                || s.contains("selfie")
                || s.contains("subcamera");
    }

    private static TaskInfo findTask(Object atm, Method getRoots, String pkg, String activityShort) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int displayId = type.getField("displayId").getInt(root);
            boolean visible = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            if (top != null && pkg.equals(top.getPackageName()) && top.getClassName().contains(activityShort)) {
                return new TaskInfo(rootId, displayId, visible, top.flattenToShortString(), nChildren);
            }
            if (names != null) {
                for (String n : names) {
                    if (n != null && n.contains(pkg) && n.contains(activityShort)) {
                        return new TaskInfo(rootId, displayId, visible, n, nChildren);
                    }
                }
            }
        }
        return null;
    }

    private static void wakeDisplay(int displayId) {
        injectDisplayKey(displayId, KeyEvent.KEYCODE_WAKEUP, "wakeDisplay");
    }

    private static void injectDisplayKey(int displayId, int keyCode, String label) {
        String[] mgrClasses = new String[]{
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager"
        };
        for (String clsName : mgrClasses) {
            try {
                Class<?> managerClass = Class.forName(clsName);
                Object manager = managerClass.getMethod("getInstance").invoke(null);
                if (manager == null) continue;
                Method inject = managerClass.getMethod("injectInputEvent", InputEvent.class, int.class);
                Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
                KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0);
                setDisplay.invoke(down, displayId);
                setDisplay.invoke(up, displayId);
                boolean r1 = (Boolean) inject.invoke(manager, down, 2);
                boolean r2 = (Boolean) inject.invoke(manager, up, 2);
                System.out.println("LOG:" + label + "(" + displayId + ") via " + clsName + " ok=" + (r1 && r2));
                return;
            } catch (Throwable ignored) {}
        }
        String keyName = (keyCode == KeyEvent.KEYCODE_SLEEP) ? "KEYCODE_SLEEP" : "KEYCODE_WAKEUP";
        String out = runCmd("input", "-d", String.valueOf(displayId), "keyevent", keyName);
        System.out.println("LOG:" + label + "(" + displayId + ") via input-cmd out=" + oneLine(out, 120));
    }

    private static String runCmd(String... cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("ERR:").append(t.getMessage());
        }
        return sb.toString().trim();
    }

    private static String oneLine(String s) {
        return oneLine(s, 240);
    }

    private static String oneLine(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) + "..." : cleaned;
    }
}
