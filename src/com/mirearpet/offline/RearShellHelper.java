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
            if (!"keepalive".equals(mode)) {
                // Backstop for remote Binder loss, including a blocked stdin handshake.
                Thread watchdog = new Thread(() -> {
                    SystemClock.sleep("project".equals(mode) ? 25000 : 12000);
                    android.os.Process.killProcess(android.os.Process.myPid());
                }, "RearPetDeadline");
                watchdog.setDaemon(true);
                watchdog.start();
            }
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
            stageToken = args.length > 4 ? args[4] : "";
            boolean manual = "project".equals(mode) || "guard_repin_user".equals(mode);
            String result;
            switch (mode) {
                case "guard_repin_lock":
                case "guard_repin":
                    transition = mode.endsWith("_lock");
                    result = refront(atm, atmClass, getRoots, moveRoot, pkg, url, false);
                    break;
                case "guard_repin_user":
                    result = refront(atm, atmClass, getRoots, moveRoot, pkg, url, true);
                    break;
                case "guard_recreate":
                case "guard_start":
                    result = startRear(atm, atmClass, getRoots, pkg, url, mode);
                    break;
                case "project":
                    result = project(atm, atmClass, getRoots, moveRoot, pkg, url);
                    break;
                default:
                    result = "FAIL:invalid_args";
            }
            if (manual && (result.equals("OK:started_rear") || result.equals("OK:already_on_rear")
                    || result.equals("OK:refront_silent")) && !rearOn() && queryApp("wake")) {
                String busy = findYieldBlocker(atm, getRoots, pkg, 1);
                if (busy != null) result = "OK:yield:" + busy;
                else {
                    wakeDisplay(1);
                    for (int i = 0; i < 8 && !rearOn(); i++) Thread.sleep(100);
                    if (!rearOn()) result = "FAIL:rear_not_awake";
                }
            }
            System.out.println(result);
            if (result.startsWith("FAIL:")) System.exit(1);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("FAIL:exception:" + cause.getClass().getSimpleName() + ":" + oneLine(String.valueOf(cause.getMessage())));
            System.exit(1);
        }
    }

    private static Object[] wakeLockArgs(Method method, IBinder token, int displayId) {
        Class<?>[] types = method.getParameterTypes();
        if (types.length < 7 || types.length > 9 || types[0] != IBinder.class || types[1] != int.class
                || types[2] != String.class || types[3] != String.class
                || types[4] != android.os.WorkSource.class || types[5] != String.class) return null;
        Object[] args = new Object[types.length];
        args[0] = token;
        args[1] = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK;
        args[2] = "MiRearPet::rear-screen-on";
        args[3] = "com.android.shell";
        // Display id follows historyTag. Newer APIs append callback and flags.
        int displayIndex = -1;
        for (int i = 6; i < types.length; i++) {
            if (types[i] == int.class) {
                if (displayIndex < 0) displayIndex = i;
                else args[i] = 0;
            } else if (types[i] == long.class) args[i] = 0L;
            else if (types[i] == boolean.class) args[i] = false;
            else if (types[i].isPrimitive()) return null;
        }
        if (displayIndex < 0) return null;
        args[displayIndex] = displayId;
        return args;
    }

    private static String signature(Method m) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Class<?> type : m.getParameterTypes()) names.add(type.getSimpleName());
        return "(" + String.join(",", names) + ")";
    }

    private static void printSignatures() {
        StringBuilder out = new StringBuilder("IPowerManager.acquireWakeLock:");
        try {
            for (Method m : Class.forName("android.os.IPowerManager").getMethods())
                if ("acquireWakeLock".equals(m.getName())) out.append(" ").append(signature(m));
        } catch (Throwable t) { out.append(t.getClass().getSimpleName()); }
        System.out.println(out);
    }

    private static Method acquireRearWakeLock(Class<?> api, Object power, IBinder token, int displayId) {
        Throwable last = null;
        for (Method m : api.getMethods()) {
            if (!"acquireWakeLock".equals(m.getName())) continue;
            Object[] args = wakeLockArgs(m, token, displayId);
            if (args == null || displayId != 1) continue;
            try {
                m.invoke(power, args);
                System.out.println("WAKELOCK:ACQUIRED sig=" + signature(m) + " displayId=1");
                return m;
            } catch (ReflectiveOperationException | IllegalArgumentException e) {
                last = e.getCause() == null ? e : e.getCause();
            }
        }
        System.out.println(last == null ? "WAKELOCK:NO_MATCH" : "WAKELOCK:INVOKE_FAILED " + oneLine(last.toString()));
        printSignatures();
        return null;
    }

    private static void dumpEnvironment(Object atm, Method getRoots, String pkg) throws Exception {
        dumpRoots("snapshot", atm, getRoots, pkg);
        printSignatures();
        String views = runCmd("sh", "-c", "dumpsys display | grep DisplayViewport");
        for (int id = 0; id <= 1; id++) {
            try {
                Object info = getDisplayInfo(id);
                Class<?> type = info.getClass();
                String active = "?";
                for (String line : views.split("\n")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                            "DisplayViewport\\{[^}]*?\\bdisplayId=" + id + "\\b[^}]*\\}").matcher(line);
                    if (m.find()) {
                        java.util.regex.Matcher a = java.util.regex.Pattern.compile("isActive=(true|false)").matcher(m.group());
                        if (a.find()) active = a.group(1);
                    }
                }
                System.out.println("d" + id + " state=" + type.getField("state").getInt(info)
                        + " isActive=" + active + " size=" + type.getField("logicalWidth").getInt(info)
                        + "x" + type.getField("logicalHeight").getInt(info));
            } catch (Exception e) { System.out.println("d" + id + " unavailable"); }
        }
        String windows = runCmd("sh", "-c", "dumpsys window displays | grep -E 'Display: mDisplayId=|m(CurrentFocus|FocusedApp|ObscuringWindow|LastWakeLockObscuringWindow|TopFullscreenOpaqueWindowState)='");
        boolean rear = false;
        for (String line : windows.split("\n")) {
            String value = line.trim();
            if (value.startsWith("Display: mDisplayId=")) rear = value.matches("Display: mDisplayId=1\\b.*");
            else if (rear && value.startsWith("m")) System.out.println(value);
        }
    }

    private static boolean transition, autoRepin;

    private static String automaticFront(Object atm, Method roots, String pkg) throws Exception {
        autoRepin = true;
        boolean woke = false;
        int rootId = -1;
        for (int step = 0; step <= 3; step++) {
            String blocker = findYieldBlocker(atm, roots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            TaskInfo task = findTask(atm, roots, pkg, "RearPetActivity");
            if (task == null) return "OK:no_rear_task";
            if (task.displayId != 1) return "FAIL:wrong_display:d=" + task.displayId;
            if (task.visible) return step == 0 ? "OK:already_on_rear"
                    : woke ? "OK:refront_woke_visible" : "OK:refront_visible";
            if (step == 3) break;
            if (step == 0) rootId = task.rootId;
            if (rootId != task.rootId) return "OK:yield:task_changed";
            boolean launcher = false;
            for (Object root : (List<?>) roots.invoke(atm)) {
                Class<?> t = root.getClass();
                if (t.getField("displayId").getInt(root) != 1 || !t.getField("visible").getBoolean(root)) continue;
                ComponentName top = (ComponentName)t.getField("topActivity").get(root);
                if (top == null || !top.getClassName().endsWith("SubScreenLauncher")) return "OK:yield:other_rear";
                launcher = true;
            }
            if (!launcher) return "OK:yield:no_rear_launcher";
            if (!queryApp("guard")) return "OK:yield:cancelled";
            Object info = getDisplayInfo(1);
            if (info == null) return "FAIL:rear_display_missing";
            int state = info.getClass().getField("state").getInt(info);
            if (step == 0) {
                if (state == android.view.Display.STATE_ON) continue;
                if (state != android.view.Display.STATE_DOZE && state != android.view.Display.STATE_DOZE_SUSPEND
                        && !(transition && state == android.view.Display.STATE_OFF)) return "OK:yield:rear_off";
                wakeDisplay(1);
                woke = true;
                for (int i = 0; i < 5 && !rearOn(); i++) SystemClock.sleep(50);
                if (!rearOn()) return "WARN:refront_still_hidden:wake_timeout";
                continue;
            }
            if (state != android.view.Display.STATE_ON) return "WARN:refront_still_hidden:dimmed";
            if (step == 1) tryMoveTaskToFront(rootId, atm, roots, pkg, false);
            else runCmd("am", "start", "--display", "1", "--activity-reorder-to-front",
                    "--activity-single-top", "-n", pkg + "/.RearPetActivity", "--ez", "existing_only", "true",
                    "--ez", "strict_rear", "true", "--ei", "target_display", "1");
            SystemClock.sleep(220);
        }
        return "WARN:refront_still_hidden";
    }

    private static void dumpRoots(String label, Object atm, Method getRoots, String pkg) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) {
            System.out.println("LOG:roots_" + label + "=null");
            return;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        boolean frontSeen = false;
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
            if ("snapshot".equals(label) ? dId == 1 || (dId == 0 && !frontSeen && vis) : relevant && count < 12) {
                if (dId == 0) frontSeen = true;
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

    /**
     * Persistent shell daemon held while Guard Mode is enabled:
     * 1) Acquires a rear-display-only SCREEN_BRIGHT_WAKE_LOCK on displayId=1 (identical to MRSS RearPowerControl)
     *    so locking Display 0 does NOT automatically blank Display 1.
     * 2) Listens on stdin for "wake" / "pause_lock" / "resume_lock" / "quit" commands with 0% idle CPU.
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
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            printSignatures();
            System.out.println("WAKELOCK:INVOKE_FAILED " + c.getClass().getSimpleName() + ":" + oneLine(String.valueOf(c.getMessage()), 160));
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
                        lockHeld = acquireRearWakeLock(powerApi, power, wakeToken, displayId) != null;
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

    private static String stageToken;

    // Dedicated one-shot helper only; keepalive owns its own stdin protocol.
    private static boolean queryApp(String key) throws java.io.IOException {
        System.out.println("QUERY:" + key);
        System.out.flush();
        return System.in.read() == '1';
    }

    private static boolean rearOn() throws ReflectiveOperationException {
        Object info = getDisplayInfo(1);
        return info != null && info.getClass().getField("state").getInt(info) == Display.STATE_ON;
    }

    private static boolean safeToFocus(Object atm, Method roots, String pkg, boolean manual) throws Exception {
        return findYieldBlocker(atm, roots, pkg, 1) == null && queryApp("guard")
                && (manual || (isRearAwake() && (autoRepin || isFrontOffAndLocked())));
    }

    private static String refront(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                  String pkg, String url, boolean userRequested) throws Exception {
        if (!userRequested) return automaticFront(atm, getRoots, pkg);
        TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!userRequested && !isRearAwake()) return "OK:defer_rear_off";
            String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            String placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            if (task.visible) return "OK:already_on_rear";
            if (!safeToFocus(atm, getRoots, pkg, userRequested)) return "OK:defer";
            if (userRequested && !rearOn() && queryApp("wake")) {
                wakeDisplay(1);
                Thread.sleep(80);
            }
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            tryMoveTaskToFront(task.rootId, atm, getRoots, pkg, userRequested);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            try {
                if (isFrontOffAndLocked() && safeToFocus(atm, getRoots, pkg, userRequested)) moveRoot.invoke(atm, task.rootId, 1);
            } catch (ReflectiveOperationException ignored) {}
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            if (!safeToFocus(atm, getRoots, pkg, userRequested)) return "OK:defer";
            trySetFocusedRootTask(atm, atmClass, task.rootId);
            Thread.sleep(220);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            placement = checkPlacement(atm, atmClass, task);
            if (placement != null) return placement;
            if (task.visible) return "OK:refront_silent";
            System.out.println("LOG:refront_pending:attempt=" + (attempt + 1));
        }
        if (!isFrontOffAndLocked() || (!userRequested && !isRearAwake())) return "OK:refront_pending";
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
        if (!"project".equals(mode) && !isFrontOffAndLocked()) return "OK:defer_front_awake";
        if (getDisplayInfo(1) == null) return "FAIL:rear_display_unavailable";
        boolean refront = "refront".equals(mode);
        boolean recreate = "guard_recreate".equals(mode);
        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing != null || refront) {
            String placement = checkPlacement(atm, atmClass, existing);
            if (placement != null) return placement;
            if (existing.visible) return "OK:already_on_rear";
            if (recreate) {
                if (!safeToFocus(atm, getRoots, pkg, false)) return "OK:defer";
                if (!removeStalePet(atm, atmClass, getRoots, pkg, existing)) return "FAIL:remove_stale";
            } else if (!refront) return "OK:refront_pending";
        }

        java.util.ArrayList<String> args = new java.util.ArrayList<>(java.util.Arrays.asList(
                "am", "start", "--display", "1", "-n", pkg + "/.RearPetActivity",
                "--es", "url", url, "--ez", "rear_mode", "true",
                "--ei", "target_display", "1"));
        if (refront) {
            args.add("--activity-reorder-to-front");
            args.add("--activity-single-top");
        } else if (recreate) {
            args.add("--activity-clear-task");
        }
        if (!"project".equals(mode) && !isFrontOffAndLocked()) return "OK:defer_front_awake";
        if (!"project".equals(mode) && !safeToFocus(atm, getRoots, pkg, false)) return "OK:defer";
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

    private static String project(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                  String pkg, String url) throws Exception {
        String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
        if (blocker != null) return "OK:yield:" + blocker;
        TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (task != null && task.displayId == 1 && task.visible) return "OK:already_on_rear";
        if (!removeStalePet(atm, atmClass, getRoots, pkg, task)) return "FAIL:remove_stale";
        String direct = startRear(atm, atmClass, getRoots, pkg, url, "project");
        if ("OK:started_rear".equals(direct) || "OK:already_on_rear".equals(direct)
                || direct.startsWith("OK:yield:") || "FAIL:rear_display_unavailable".equals(direct)) return direct;
        task = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (task != null && task.displayId == 1 && task.visible) return "OK:already_on_rear";
        if (!removeStalePet(atm, atmClass, getRoots, pkg, task)) return "FAIL:remove_stale";
        return projectViaStaging(atm, atmClass, getRoots, moveRoot, pkg, url);
    }

    private static boolean removeStalePet(Object atm, Class<?> atmClass, Method getRoots,
                                          String pkg, TaskInfo existing) throws Exception {
        if (existing == null) return true;
        tryRemoveTask(atm, atmClass, existing.rootId);
        long deadline = SystemClock.uptimeMillis() + 1000;
        do {
            if (findTask(atm, getRoots, pkg, "RearPetActivity") == null) return true;
            Thread.sleep(80);
        } while (SystemClock.uptimeMillis() < deadline);
        return false;
    }

    private static String projectViaStaging(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                            String pkg, String url) throws Exception {
        String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
        if (blocker != null) return "OK:yield:" + blocker;
        TaskInfo main = findTask(atm, getRoots, pkg, "MainActivity");
        if (main == null || main.displayId != 0 || !main.visible || !isFrontAwake()) return "FAIL:manual_app_not_visible";
        boolean success = false;
        try {
            String start = runCmd("am", "start", "-W", "--display", "0", "-n", pkg + "/.RearPetActivity",
                    "--ez", "manual_stage", "true", "--es", "stage_token", stageToken, "--es", "url", url, "--ei", "target_display", "1");
            System.out.println("LOG:manual_stage=" + oneLine(start));
            TaskInfo staged = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (staged == null) return "FAIL:stage_missing";
            if (staged.displayId == 0) {
                blocker = findYieldBlocker(atm, getRoots, pkg, 1);
                if (blocker != null) return "OK:yield:" + blocker;
                int stageId = staged.rootId;
                if (!ownsFront(atm, atmClass, pkg)) return "FAIL:front_changed";
                coverFront(atm, atmClass, main.rootId, pkg);
                long deadline = SystemClock.uptimeMillis() + 2800;
                boolean sentHome = false;
                while (staged != null && staged.rootId == stageId && staged.displayId == 0
                        && SystemClock.uptimeMillis() < deadline) {
                    if (!staged.visible && queryApp("stage")) break;
                    if (staged.visible && !sentHome && SystemClock.uptimeMillis() >= deadline - 1700) {
                        blocker = findYieldBlocker(atm, getRoots, pkg, 1);
                        if (blocker != null) return "OK:yield:" + blocker;
                        if (!ownsFront(atm, atmClass, pkg)) return "FAIL:front_changed";
                        runCmd("am", "start", "--display", "0", "-a", "android.intent.action.MAIN",
                                "-c", "android.intent.category.HOME");
                        sentHome = true;
                    }
                    Thread.sleep(80);
                    staged = findTask(atm, getRoots, pkg, "RearPetActivity");
                }
                if (staged == null || staged.displayId != 0 || staged.visible) return "FAIL:still_visible_on_front";
                if (staged.rootId != stageId || !queryApp("stage")) return "FAIL:stage_not_stopped";
                TaskInfo ready = findTask(atm, getRoots, pkg, "RearPetActivity");
                if (ready == null || ready.rootId != staged.rootId || ready.displayId != 0 || ready.visible) {
                    return "FAIL:stage_changed";
                }
                blocker = findYieldBlocker(atm, getRoots, pkg, 1);
                if (blocker != null) return "OK:yield:" + blocker;
                if (!queryApp("stage")) return "FAIL:stage_resumed";
                moveRoot.invoke(atm, ready.rootId, 1);
            }
            long deadline = SystemClock.uptimeMillis() + 1900;
            boolean requestedFocus = false;
            do {
                TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
                if (task != null && task.displayId == 1) {
                    if (task.visible) {
                        success = true;
                        return "OK:started_rear";
                    }
                    if (!requestedFocus) {
                        trySetFocusedRootTask(atm, atmClass, task.rootId);
                        if (!rearOn() && queryApp("wake")) wakeDisplay(1);
                        requestedFocus = true;
                    }
                }
                Thread.sleep(100);
            } while (SystemClock.uptimeMillis() < deadline);
            return "FAIL:stage_move_unconfirmed";
        } finally {
            if (!success) {
                TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
                if (task != null) tryRemoveTask(atm, atmClass, task.rootId);
            }
        }
    }

    private static boolean ownsFront(Object atm, Class<?> atmClass, String pkg) throws Exception {
        Object root = atmClass.getMethod("getFocusedRootTaskInfo").invoke(atm);
        if (root == null || !isFrontAwake() || root.getClass().getField("displayId").getInt(root) != 0) return false;
        ComponentName top = (ComponentName) root.getClass().getField("topActivity").get(root);
        return top != null && pkg.equals(top.getPackageName());
    }

    private static void coverFront(Object atm, Class<?> atmClass, int mainRoot, String pkg) {
        trySetFocusedRootTask(atm, atmClass, mainRoot);
        runCmd("am", "start", "--display", "0", "-n", pkg + "/.MainActivity", "--activity-single-top");
    }

    private static boolean isRearAwake() throws ReflectiveOperationException {
        Object rear = getDisplayInfo(1);
        if (rear == null) return false;
        int state = rear.getClass().getField("state").getInt(rear);
        return state == Display.STATE_ON || state == Display.STATE_ON_SUSPEND
                || state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND;
    }

    private static boolean isFrontAwake() throws ReflectiveOperationException {
        Object front = getDisplayInfo(0);
        return front != null && front.getClass().getField("state").getInt(front) == Display.STATE_ON;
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

    private static void tryMoveTaskToFront(int taskId, Object manager, Method roots, String pkg, boolean manual) {
        try {
            IBinder amBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity");
            Object am = Class.forName("android.app.IActivityManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, amBinder);
            if (am != null) {
                Method m = am.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                if (!safeToFocus(manager, roots, pkg, manual)) return;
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
                if (!safeToFocus(manager, roots, pkg, manual)) return;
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
                        if (n == null || n.startsWith(pkg + "/")) continue;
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
                    if (n != null && n.startsWith(pkg + "/") && n.contains(activityShort)) {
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
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).start();
            PipeDrain out = new PipeDrain(p.getInputStream(), null);
            PipeDrain err = new PipeDrain(p.getErrorStream(), null);
            int limit = java.util.Arrays.asList(cmd).contains("-W") ? 5000 : 2200;
            if (!p.waitFor(limit, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("command timeout");
            }
            return (out.result() + "\n" + err.result()).trim();
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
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
