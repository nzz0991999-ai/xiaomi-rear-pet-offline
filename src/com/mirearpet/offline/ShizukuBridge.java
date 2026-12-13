package com.mirearpet.offline;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.Display;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import moe.shizuku.api.BinderContainer;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.ShizukuProvider;

/**
 * Zero-dependency Shizuku IPC bridge & Xiaomi Rear Display projection controller.
 */
public final class ShizukuBridge {
    public interface Listener {
        void onShizukuStateChanged();
    }

    public static final int REQ_PERMISSION = 1001;
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    private static final String KEY_ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String KEY_ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final String KEY_REPLY_UID = "shizuku:attach-reply-uid";
    private static final String KEY_REPLY_VERSION = "shizuku:attach-reply-version";
    private static final String KEY_REPLY_GRANTED = "shizuku:attach-reply-permission-granted";
    private static final String KEY_PERM_ALLOWED = "shizuku:request-permission-reply-allowed";

    private static volatile Context appContext;
    private static volatile IBinder rawBinder;
    private static volatile IShizukuService service;
    private static volatile boolean permissionGranted = false;
    private static volatile int serverVersion = -1;
    private static volatile int serverUid = -1;
    private static volatile String lastError = "";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final ExecutorService BINDER_EXEC = Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean BINDER_REQUEST = new java.util.concurrent.atomic.AtomicBoolean();
    private static final ExecutorService DAEMON_EXEC = Executors.newSingleThreadExecutor();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile IRemoteProcess keepAliveProc;
    private static volatile java.io.OutputStream keepAliveStdin;
    private static volatile boolean projectionInFlight = false;

    public static boolean isProjectionInFlight() {
        return projectionInFlight;
    }

    private static final IShizukuApplication.Stub APP_CALLBACK = new IShizukuApplication.Stub() {
        @Override
        public void bindApplication(Bundle data) {
            if (data != null) {
                serverUid = data.getInt(KEY_REPLY_UID, serverUid);
                serverVersion = data.getInt(KEY_REPLY_VERSION, serverVersion);
                permissionGranted = data.getBoolean(KEY_REPLY_GRANTED, permissionGranted);
            }
            notifyListeners();
        }

        @Override
        public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
            if (requestCode == REQ_PERMISSION && data != null) {
                permissionGranted = data.getBoolean(KEY_PERM_ALLOWED, false);
                notifyListeners();
            }
        }

        @Override
        public void showPermissionConfirmation(int requestPid, int requestUid, String requestPackageName, int requestCode) {
            // Only used by Shizuku manager itself
        }
    };

    private ShizukuBridge() {}

    public static void initContext(Context ctx) {
        if (ctx != null) {
            appContext = ctx.getApplicationContext();
        }
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) {
            LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onShizukuStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static boolean isShizukuInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static boolean isBinderAlive() {
        IBinder b = rawBinder;
        return b != null && b.pingBinder();
    }

    public static boolean isPermissionGranted() {
        if (!isBinderAlive()) return false;
        if (permissionGranted) return true;
        try {
            IShizukuService s = service;
            if (s != null) {
                boolean g = s.checkSelfPermission();
                permissionGranted = g;
                return g;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static int getServerVersion() {
        return serverVersion;
    }

    public static int getServerUid() {
        return serverUid;
    }

    public static String getLastError() {
        return lastError;
    }

    public static synchronized void onBinderReceived(Context ctx, IBinder binder) {
        initContext(ctx);
        if (binder == null || !binder.pingBinder()) return;
        if (rawBinder == binder) return;
        permissionGranted = false;
        rawBinder = binder;
        service = IShizukuService.Stub.asInterface(binder);
        lastError = "";

        try {
            binder.linkToDeath(() -> onBinderDeath(binder), 0);
        } catch (Throwable ignored) {}

        // Perform Shizuku v13 handshake (fallback to v11)
        try {
            Bundle args = new Bundle();
            args.putInt(KEY_ATTACH_API_VERSION, 13);
            args.putString(KEY_ATTACH_PACKAGE_NAME, ctx.getPackageName());
            service.attachApplication(APP_CALLBACK, args);
        } catch (Throwable t13) {
            try {
                service.attachApplicationV11(APP_CALLBACK, ctx.getPackageName());
            } catch (Throwable t11) {
                DiagLog.log("Bridge", "attach failed: " + t11);
                lastError = "无法连接 Shizuku，请打开 Shizuku 重新启动";
            }
        }

        try {
            serverVersion = service.getVersion();
            serverUid = service.getUid();
        } catch (Throwable t) {
            DiagLog.log("Bridge", "getVersion failed: " + t);
            if (lastError.isEmpty()) lastError = "无法读取 Shizuku 状态，请打开 Shizuku 重新启动";
        }

        try {
            permissionGranted = service.checkSelfPermission();
        } catch (Throwable t) {
            DiagLog.log("Bridge", "checkSelfPermission failed: " + t);
            if (lastError.isEmpty()) lastError = "无法确认 Shizuku 授权状态，请打开 Shizuku 检查";
        }

        notifyListeners();
    }

    private static synchronized void onBinderDeath(IBinder binder) {
        if (rawBinder != binder) return;
        rawBinder = null;
        service = null;
        permissionGranted = false;
        serverVersion = -1;
        serverUid = -1;
        stopRearKeepAlive();
        notifyListeners();
    }

    public static void requestBinderAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!BINDER_REQUEST.compareAndSet(false, true)) return;
        BINDER_EXEC.execute(() -> {
            try {
                requestBinderFromManager(app);
            } finally {
                BINDER_REQUEST.set(false);
            }
        });
    }

    /**
     * Actively pull binder from Shizuku Manager ContentProvider if push hasn't arrived yet.
     */
    public static boolean requestBinderFromManager(Context ctx) {
        initContext(ctx);
        if (isBinderAlive()) {
            isPermissionGranted();
            notifyListeners();
            return true;
        }
        try {
            Uri uri = Uri.parse("content://" + ShizukuProvider.MANAGER_AUTHORITY);
            Bundle reply = ctx.getContentResolver().call(uri, ShizukuProvider.METHOD_GET_BINDER, null, null);
            if (reply != null) {
                reply.setClassLoader(BinderContainer.class.getClassLoader());
                BinderContainer container = reply.getParcelable(ShizukuProvider.EXTRA_BINDER);
                if (container != null && container.binder != null && container.binder.pingBinder()) {
                    onBinderReceived(ctx, container.binder);
                    return true;
                }
            }
        } catch (Throwable t) {
            DiagLog.log("Bridge", "requestBinderFromManager failed: " + t);
            lastError = "未连接到 Shizuku，请先打开 Shizuku 点击「启动」";
        }
        notifyListeners();
        return false;
    }

    public static String requestPermission(Context ctx) {
        if (!isBinderAlive()) {
            requestBinderFromManager(ctx);
        }
        IShizukuService s = service;
        if (s == null) {
            lastError = "未连接到 Shizuku 服务，请先打开 Shizuku 确认正在运行";
            return lastError;
        }
        try {
            if (s.checkSelfPermission()) {
                permissionGranted = true;
                lastError = "";
                notifyListeners();
                return "granted";
            }
            s.requestPermission(REQ_PERMISSION);
            lastError = "";
            return "requested";
        } catch (Throwable t) {
            DiagLog.log("Bridge", "requestPermission failed: " + t);
            lastError = "未能弹出授权框，请打开 Shizuku 在「已授权应用」中允许本应用";
            notifyListeners();
            return lastError;
        }
    }

    public static final class ShellResult {
        public final boolean ok;
        public final int exitCode;
        public final String output;

        public ShellResult(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    public static ShellResult runShellSync(String[] cmd) {
        return runShellSync(cmd, 12000, null);
    }

    private static java.io.InputStream stream(ParcelFileDescriptor fd) {
        return fd == null ? null : new ParcelFileDescriptor.AutoCloseInputStream(fd);
    }

    private static ShellResult runShellSync(String[] cmd, int timeoutMs,
                                             java.util.function.Predicate<String> gate) {
        // Include remote process creation, pipe setup and exitValue in the same budget.
        java.util.concurrent.atomic.AtomicReference<IRemoteProcess> running = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.FutureTask<ShellResult> task = new java.util.concurrent.FutureTask<>(
                () -> runRemote(cmd, timeoutMs, gate, running));
        Thread worker = new Thread(task, "RearPetCommand");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            task.cancel(true);
            destroyRemote(running.getAndSet(null));
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new ShellResult(false, -1, e instanceof java.util.concurrent.TimeoutException ? "命令超时" : "命令中断");
        }
    }

    // Shizuku's IRemoteProcess exposes only destroy; never block EXEC on cleanup IPC.
    private static void destroyRemote(IRemoteProcess proc) {
        if (proc == null) return;
        Thread cleanup = new Thread(() -> {
            try { proc.destroy(); } catch (Exception ignored) {}
        }, "RearPetDestroy");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private static ShellResult runRemote(String[] cmd, int timeoutMs, java.util.function.Predicate<String> gate,
                                         java.util.concurrent.atomic.AtomicReference<IRemoteProcess> running) {
        IShizukuService s = service;
        if (s == null || !isBinderAlive()) return new ShellResult(false, -1, "Shizuku 未连接");
        IRemoteProcess proc = null;
        try {
            proc = s.newProcess(cmd, null, null);
            running.set(proc);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (proc == null) return new ShellResult(false, -1, "newProcess 返回空");
            try (java.io.OutputStream reply = gate == null ? null :
                    new ParcelFileDescriptor.AutoCloseOutputStream(proc.getOutputStream())) {
                PipeDrain err = new PipeDrain(stream(proc.getErrorStream()), null);
                PipeDrain out = new PipeDrain(stream(proc.getInputStream()), gate == null ? null : query -> {
                    boolean allow = false;
                    try { allow = gate.test(query); } catch (RuntimeException ignored) {}
                    try {
                        reply.write(allow ? '1' : '0');
                        reply.flush();
                    } catch (java.io.IOException ignored) {}
                });
                if (!proc.waitForTimeout(timeoutMs, "MILLISECONDS")) {
                    return new ShellResult(false, -1, "命令超时");
                }
                int code = proc.exitValue();
                return new ShellResult(code == 0, code, (out.result() + "\n" + err.result()).trim());
            }
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage());
            return new ShellResult(false, -1, lastError);
        } finally {
            if (proc != null && running.compareAndSet(proc, null)) destroyRemote(proc);
        }
    }

    public static List<Display> getSecondaryDisplays(Context ctx) {
        List<Display> list = new ArrayList<>();
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return list;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) {
                list.add(d);
            }
        }
        return list;
    }

    public static int detectRearDisplayId(Context ctx) {
        List<Display> secs = getSecondaryDisplays(ctx);
        if (secs.isEmpty()) {
            return 1; // Xiaomi rear screen default displayId
        }
        // First pass: strongly prefer physical built-in rear screen (displayId == 1 with rear dimensions)
        for (Display d : secs) {
            if (d.getDisplayId() == 1) {
                Display.Mode mode = d.getMode();
                int w = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                int h = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                if (w >= 600 && w <= 1300 && h >= 350 && h <= 850) {
                    return 1;
                }
            }
        }
        // Second pass: any non-private display matching Xiaomi rear screen dimensions (~904x572 or 976x596)
        for (Display d : secs) {
            if ((d.getFlags() & Display.FLAG_PRIVATE) != 0) continue;
            Display.Mode mode = d.getMode();
            int w = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            int h = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            if (w >= 700 && w <= 1200 && h >= 400 && h <= 800) {
                return d.getDisplayId();
            }
        }
        return secs.get(0).getDisplayId();
    }

    public static int getDisplayState(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return Display.STATE_UNKNOWN;
        Display d = dm.getDisplay(displayId);
        return d != null ? d.getState() : Display.STATE_UNKNOWN;
    }

    public static boolean isDisplayAwake(Context ctx, int displayId) {
        int state = getDisplayState(ctx, displayId);
        return state == Display.STATE_ON
                || state == Display.STATE_DOZE
                || state == Display.STATE_DOZE_SUSPEND
                || state == Display.STATE_ON_SUSPEND;
    }

    public static boolean isDisplayDefinitelyOff(Context ctx, int displayId) {
        return getDisplayState(ctx, displayId) == Display.STATE_OFF;
    }

    public static int getDisplayRotation(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return -1;
        Display d = dm.getDisplay(displayId);
        return d != null ? d.getRotation() : -1;
    }

    public static boolean isDisplayNaturalPortrait(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return true;
        Display d = dm.getDisplay(displayId);
        if (d == null) return true;
        Display.Mode mode = d.getMode();
        if (mode == null) return true;
        return mode.getPhysicalHeight() > mode.getPhysicalWidth();
    }

    public static boolean isLandscapeRotation(boolean naturalIsPortrait, int rot) {
        if (rot < 0 || rot > 3) return false;
        return naturalIsPortrait ? (rot == 1 || rot == 3) : (rot == 0 || rot == 2);
    }

    /**
     * Captures Xiaomi SubScreenLauncher's upright rotation on Display 1 BEFORE our pet occupies it,
     * and caches it in SharedPreferences so RearPetActivity can auto-align on every model & OS version.
     */
    public static int captureOfficialRearRotation(Context ctx, int displayId) {
        if (ctx == null || displayId <= 0) return -1;
        android.content.SharedPreferences sp = ctx.getSharedPreferences(RearPetActivity.PREFS_NAME, Context.MODE_PRIVATE);
        int cached = sp.getInt("official_rear_rot", -1);
        if (RearPetActivity.hasRearInstance() && RearPetActivity.activeDisplayId == displayId) {
            return cached;
        }
        int rot = getDisplayRotation(ctx, displayId);
        boolean natPort = isDisplayNaturalPortrait(ctx, displayId);
        if (isLandscapeRotation(natPort, rot)) {
            if (rot != cached) {
                sp.edit().putInt("official_rear_rot", rot).apply();
                DiagLog.log("Bridge", "记录官方背屏正方向 rot=" + rot + " natPort=" + natPort);
            }
            return rot;
        }
        return cached;
    }

    public interface LaunchCallback {
        void onComplete(boolean ok, String detail);
    }

    private static volatile long generation;

    static synchronized boolean launchOnRearDisplay(Context ctx, String url, int displayId,
                                                   boolean manualRepin, LaunchCallback cb) {
        if (displayId != 1 || projectionInFlight) return false;
        Context app = ctx.getApplicationContext();
        projectionInFlight = true;
        long request = ++generation;
        EXEC.execute(() -> {
            boolean ok = false;
            String message = "未能在背屏打开桌宠，请确认妙享背屏已开启后重试";
            try {
                if (!isBinderAlive()) requestBinderFromManager(app);
                if (!isPermissionGranted()) {
                    message = "请先启动并授权 Shizuku，再点击「开启背屏桌宠」";
                } else {
                    captureOfficialRearRotation(app, displayId);
                    ShellResult result = runRearHelper(app, "project", url, null);
                    DiagLog.log("Helper", "投屏 exit=" + result.exitCode + " " + result.output);
                    ok = result.ok && confirmedOnRear(result.output);
                    if (ok) message = "背屏桌宠已开启，把手机翻到背面看看吧";
                    else if (result.output.contains("OK:yield:")) message = "相机或通话正在使用屏幕，结束后再试";
                }
            } catch (RuntimeException e) {
                DiagLog.log("Bridge", e.toString());
            } finally {
                boolean success = ok;
                String detail = message;
                MAIN.post(() -> {
                    projectionInFlight = false;
                    boolean accepted = success && request == generation;
                    String text = detail;
                    if (accepted) {
                        RearGuardService.notifyFreshProjection();
                        if (!manualRepin && !RearGuardService.startIfPreferred(app)) {
                            text = "背屏桌宠已开启，但自动常驻未能启动，当前为单次显示";
                        }
                    }
                    notifyListeners();
                    cb.onComplete(accepted, text);
                });
            }
        });
        return true;
    }

    static boolean confirmedOnRear(String output) {
        return output.contains("OK:refront_woke_visible") || output.contains("OK:refront_visible")
                || output.contains("OK:already_on_rear") || output.contains("OK:refront_silent")
                || output.contains("OK:started_rear");
    }

    static void repairRearDisplay(RearGuardService guard, String mode, LaunchCallback cb) {
        Context app = guard.getApplicationContext();
        EXEC.execute(() -> {
            if (projectionInFlight || !guard.canRunRecovery(mode)) {
                postCallback(cb, false, "OK:defer");
                return;
            }
            if (!isPermissionGranted()) {
                postCallback(cb, false, "Shizuku 未授权或未连接");
                return;
            }
            ShellResult result = runRearHelper(app, mode, RearPetActivity.OFFLINE_URL, guard);
            if (!result.output.contains("OK:already_on_rear")) {
                DiagLog.log("Guard", mode + " exit=" + result.exitCode + " " + result.output);
            }
            postCallback(cb, result.ok && confirmedOnRear(result.output), result.output);
        });
    }

    private static ShellResult runRearHelper(Context app, String mode, String url, RearGuardService guard) {
        String token = java.util.UUID.randomUUID().toString();
        return runShellSync(new String[]{
                "sh", "-c",
                "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.offline.RearShellHelper \"$2\" \"$3\" 1 \"$4\" \"$5\"",
                "_", app.getApplicationInfo().sourceDir, mode, app.getPackageName(), url, token
        }, "project".equals(mode) ? 25000 : 12000, query -> {
            if ("stage".equals(query)) return RearPetActivity.stageStopped(token);
            if ("wake".equals(query)) return !RearPetActivity.ecoBlack();
            return "guard".equals(query) && guard != null && !projectionInFlight && guard.canRunRecovery(mode);
        });
    }

    /**
     * Collects read-only display & WindowManager diagnostics without launching or moving any activity.
     */
    public static void collectDiagnostics(Context ctx, LaunchCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (!isBinderAlive() || !isPermissionGranted()) {
                DiagLog.snapshot("Shizuku 未授权或未连接");
                DiagLog.log("Diag", "Shizuku 未授权或未连接");
                postCallback(cb, false, "请先启动并授权 Shizuku 后再采集状态");
                return;
            }
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.offline.RearShellHelper diag \"$2\"",
                    "_",
                    apkPath,
                    app.getPackageName()
            };
            ShellResult res = runShellSync(cmd);
            DiagLog.snapshot(res.output);
            DiagLog.log("Diag", "快照 exit=" + res.exitCode);
            postCallback(cb, res.ok, res.ok ? "已采集屏幕状态，可点击「复制诊断日志」发送反馈" : "未能采集状态，请确认 Shizuku 正在运行后重试");
        });
    }

    /**
     * Starts a persistent privileged shell daemon that holds a Display-1-only SCREEN_BRIGHT_WAKE_LOCK
     * and responds instantly to "wake" commands when the front screen locks.
     */
    public static void ensureRearKeepAlive(RearGuardService guard) {
        DAEMON_EXEC.execute(() -> {
            if (keepAliveStdin == null && guard.canRunRecovery("keepalive")) {
                startRearKeepAliveInternal(guard.getApplicationContext(), 1);
            }
        });
    }

    private static void startRearKeepAliveInternal(Context app, int displayId) {
        stopRearKeepAliveInternal();
        if (app == null || displayId != 1 || !RearGuardService.isRunning) return;
        if (!isBinderAlive()) requestBinderFromManager(app);
        IShizukuService s = service;
        if (s == null || !isBinderAlive() || !isPermissionGranted()) {
            DiagLog.log("KeepAlive", "Shizuku 未就绪，跳过背屏常亮锁");
            return;
        }
        try {
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.offline.RearShellHelper keepalive \"$2\" \"$3\" \"$4\"",
                    "_",
                    apkPath,
                    app.getPackageName(),
                    String.valueOf(displayId),
                    String.valueOf(RearGuardService.isCameraBusy())
            };
            final IRemoteProcess proc = s.newProcess(cmd, null, null);
            if (proc == null) return;
            new PipeDrain(stream(proc.getErrorStream()), null);
            keepAliveProc = proc;
            ParcelFileDescriptor outFd = proc.getOutputStream();
            final java.io.OutputStream stdinStream = outFd != null
                    ? new ParcelFileDescriptor.AutoCloseOutputStream(outFd)
                    : null;
            keepAliveStdin = stdinStream;
            ParcelFileDescriptor inFd = proc.getInputStream();
            if (inFd != null) {
                Thread reader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(inFd)))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            DiagLog.wakeResult(line);
                            DiagLog.log("KeepAlive", line);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        // Clear stale pipe references if daemon process exits unexpectedly
                        if (keepAliveProc == proc) {
                            keepAliveProc = null;
                            if (keepAliveStdin == stdinStream) {
                                keepAliveStdin = null;
                            }
                            DiagLog.log("KeepAlive", "背屏常亮守护进程已退出");
                        }
                    }
                }, "KeepAliveReader");
                reader.setDaemon(true);
                reader.start();
            }
            DiagLog.log("KeepAlive", "已启动背屏常亮守护进程 (displayId=" + displayId + ")");
        } catch (Throwable t) {
            DiagLog.log("KeepAlive", "启动失败: " + t.getMessage());
        }
    }

    public static void sendKeepAliveCommand(String cmd) {
        DAEMON_EXEC.execute(() -> {
            java.io.OutputStream os = keepAliveStdin;
            if (os == null) return;
            try {
                os.write((cmd + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception e) {
                DiagLog.log("KeepAlive", "发送指令失败(" + cmd + "): " + e.getMessage());
                stopRearKeepAliveInternal();
            }
        });
    }

    public static void stopRearKeepAlive() {
        DAEMON_EXEC.execute(ShizukuBridge::stopRearKeepAliveInternal);
    }

    private static void stopRearKeepAliveInternal() {
        java.io.OutputStream os = keepAliveStdin;
        keepAliveStdin = null;
        if (os != null) {
            try {
                os.write("quit\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                os.flush();
                os.close();
            } catch (Throwable ignored) {}
        }
        IRemoteProcess proc = keepAliveProc;
        keepAliveProc = null;
        if (proc != null) {
            destroyRemote(proc);
        }
    }

    /**
     * Wakes ONLY the target rear display (displayId=1) without waking or touching Display 0.
     */
    public static void wakeRearDisplayOnly(Context ctx, int displayId) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (!isBinderAlive() || !isPermissionGranted()) return;
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.offline.RearShellHelper wake \"$2\" \"$3\"",
                    "_",
                    apkPath,
                    app.getPackageName(),
                    String.valueOf(displayId)
            };
            ShellResult res = runShellSync(cmd);
            DiagLog.log("Wake", "wakeDisplay(" + displayId + ") exit=" + res.exitCode + " " + res.output);
        });
    }

    public static void withdrawFromRearDisplay(Context ctx, LaunchCallback cb) {
        generation++;
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            DiagLog.log("Bridge", "withdrawFromRearDisplay start");
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            boolean removed = false;
            if (isPermissionGranted()) {
                String apkPath = app.getApplicationInfo().sourceDir;
                String[] helperCmd = new String[]{
                        "sh", "-c",
                        "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.offline.RearShellHelper withdraw \"$2\"",
                        "_",
                        apkPath,
                        app.getPackageName()
                };
                ShellResult res = runShellSync(helperCmd);
                removed = res.ok && res.output.contains("OK:withdrawn");
                DiagLog.log("Helper", "withdraw exit=" + res.exitCode + "\n" + res.output);
            }
            boolean taskRemoved = removed;
            MAIN.post(() -> {
                boolean hasLocalInstance = RearPetActivity.hasRearInstance();
                RearPetActivity.finishRearInstanceIfRunning();
                if (cb != null) {
                    boolean ok = taskRemoved || hasLocalInstance;
                    cb.onComplete(ok, ok ? "已停止背屏桌宠" : "已尝试停止，若背屏仍亮着请确认 Shizuku 正在运行");
                }
            });
        });
    }

    private static void postCallback(LaunchCallback cb, boolean ok, String detail) {
        if (cb == null) return;
        MAIN.post(() -> cb.onComplete(ok, detail));
    }
}
