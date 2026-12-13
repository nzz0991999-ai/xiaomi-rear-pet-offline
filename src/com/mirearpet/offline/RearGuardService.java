package com.mirearpet.offline;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;

import java.util.HashSet;
import java.util.Set;

public class RearGuardService extends Service implements ShizukuBridge.Listener {
    public static final String ACTION_START = "com.mirearpet.offline.GUARD_START";
    public static final String ACTION_STOP = "com.mirearpet.offline.GUARD_STOP";
    public static final String ACTION_REPIN_NOW = "com.mirearpet.offline.GUARD_REPIN_NOW";
    public static final String ACTION_UPDATE_CONFIG = "com.mirearpet.offline.GUARD_UPDATE_CONFIG";
    public static final String EXTRA_USER_DISABLE_PREF = "user_disable_auto_keep";
    public static volatile boolean isRunning;
    private static volatile RearGuardService activeInstance;

    private static final String CHANNEL_ID = "mi_rear_pet_offline_guard";
    private static final int NOTIF_ID = 8766;
    private static final long RECOVERY_COOLDOWN_MS = 30_000;
    private static final long WATCHDOG_MS = 30_000;
    private static final int MAX_DIRECT_ATTEMPTS = 2;
    private static final int MAX_REPIN_ATTEMPTS = 3;

    private enum Status { ACTIVE, WAITING, DISCONNECTED, UNAUTHORIZED, PAUSED }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> activeCameraIds = new HashSet<>();
    private DisplayManager displayManager;
    private CameraManager cameraManager;
    private SensorManager sensorManager;
    private AudioManager audioManager;
    private boolean sensorRegistered;
    private volatile boolean cameraBusy = true;
    private boolean probingCamera = true;
    private boolean pendingManualRepin;
    private boolean ecoEnabled;
    private volatile boolean ecoSleeping;
    private boolean flat;
    private long lastMotionSample = -1;
    private int frontState = Display.STATE_UNKNOWN;
    private int rearState = Display.STATE_UNKNOWN;
    private boolean connected;
    private boolean repairInFlight;
    private int directAttempts;
    private boolean recreateAttempted;
    private volatile boolean wrongDisplay;
    private boolean lostTask;
    private long nextRecoveryAt;
    private long nextReconnectAt;
    private long nextRepinAt;
    private int failedRepins;
    private Status status = Status.WAITING;

    public static boolean isCameraBusy() {
        RearGuardService guard = activeInstance;
        return guard != null && guard.cameraBusy;
    }

    public static boolean managesEcoSensor() {
        RearGuardService guard = activeInstance;
        return guard != null && guard.sensorRegistered;
    }

    public static boolean isPausedOrTaskMissing() {
        RearGuardService guard = activeInstance;
        if (guard == null || !isRunning) return false;
        return guard.status == Status.PAUSED
                || guard.wrongDisplay
                || guard.lostTask
                || (guard.status != Status.WAITING && !RearPetActivity.hasRearInstance());
    }

    public static boolean isShizukuIssue() {
        RearGuardService guard = activeInstance;
        if (guard == null || !isRunning) return false;
        return guard.status == Status.DISCONNECTED || guard.status == Status.UNAUTHORIZED;
    }

    public static void notifyRearPetLostTop() {
        RearGuardService guard = activeInstance;
        if (guard != null) guard.scheduleCheck(230);
    }

    public static void notifyEcoSleepState(boolean sleeping) {
        RearGuardService guard = activeInstance;
        if (guard != null && isRunning) guard.updateEcoState(sleeping);
    }

    public static void notifyWrongDisplay() {
        RearGuardService guard = activeInstance;
        if (guard != null && isRunning) {
            guard.wrongDisplay = true;
            guard.setStatus(Status.PAUSED);
        }
    }

    static boolean startIfPreferred(android.content.Context app) {
        android.content.SharedPreferences prefs = app.getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE);
        if (isRunning || !prefs.getBoolean(MainActivity.PREF_AUTO_KEEP_REAR, true)) return true;
        try {
            return app.startForegroundService(new Intent(app, RearGuardService.class).setAction(ACTION_START)
                    .putExtra("display_id", 1).putExtra("eco_facedown", prefs.getBoolean("eco_facedown", true))) != null;
        } catch (RuntimeException e) {
            DiagLog.log("Guard", e.toString());
            return false;
        }
    }

    public static void notifyFreshProjection() {
        RearGuardService guard = activeInstance;
        if (guard == null || !isRunning) return;
        guard.handler.post(() -> {
            guard.markRecovered();
            if (!guard.flat) guard.setEcoSleeping(false);
        });
    }


    private volatile long lockUntil;
    private long nextLockWindow;
    private int lockStep;
    private boolean checkingLock;
    private final Runnable lockCheck = new Runnable() {
        public void run() {
            if (!isRunning || !inLockWindow() || blocked()) return;
            if (rearVisible()) {
                ShizukuBridge.ensureRearKeepAlive(RearGuardService.this);
                DiagLog.count("skip_already_vis");
                lockUntil = 0;
                return;
            }
            checkingLock = true;
            try { checkGuard(false); }
            finally { checkingLock = false; }
            if (++lockStep < 3) handler.postDelayed(this, lockStep == 1 ? 450 : 850);
        }
    };

    private void stopLockChecks() {
        lockUntil = 0;
        handler.removeCallbacks(lockCheck);
    }

    private boolean rearVisible() {
        return RearPetActivity.isVisible && RearPetActivity.activeDisplayId == 1
                && ShizukuBridge.getDisplayState(this, 1) == Display.STATE_ON;
    }

    boolean inLockWindow() {
        return SystemClock.elapsedRealtime() < lockUntil;
    }

    private boolean blocked() {
        String reason = ecoSleeping ? "skip_eco" : cameraBusy ? "skip_camera" : isCallActive() ? "skip_call" : null;
        if (reason != null) DiagLog.count(reason);
        return reason != null;
    }

    private void screenEvent(String action) {
        boolean off = Intent.ACTION_SCREEN_OFF.equals(action);
        if (off || Intent.ACTION_SCREEN_ON.equals(action)) {
            DiagLog.count(off ? "screen_off" : "screen_on");
            DiagLog.log("Screen", action + " " + DiagLog.screens(this) + " ecoSleeping=" + ecoSleeping
                    + " cameraPaused=" + cameraBusy + " callActive=" + isCallActive()
                    + " petVisible=" + RearPetActivity.isVisible);
        }
        long now = SystemClock.elapsedRealtime();
        if (!off) {
            lockUntil = 0;
            handler.removeCallbacks(lockCheck);
        } else if (isRunning && now >= nextLockWindow && !blocked()) {
            lockUntil = now + 2000;
            nextLockWindow = now + 6000;
            lockStep = 0;
            resetRepinAttempts();
            handler.postDelayed(lockCheck, 200);
        }
    }


    private boolean isCallActive() {
        return audioManager != null && audioManager.getMode() != AudioManager.MODE_NORMAL;
    }

    private final Runnable check = () -> checkGuard(false);
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!isRunning) return;
            verifyEcoState(false);
            checkGuard(false);
            handler.postDelayed(this, WATCHDOG_MS);
        }
    };
    private final Runnable fallAsleep = () -> {
        if (isRunning && ecoEnabled && flat && !cameraBusy && RearPetActivity.hasRearInstance()) {
            setEcoSleeping(true);
        }
    };
    private final SensorEventListener motion = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            float x = Math.abs(event.values[0]);
            float y = Math.abs(event.values[1]);
            float z = event.values[2];
            lastMotionSample = SystemClock.elapsedRealtime();
            if (z < 7.8f || x > 3.8f || y > 3.8f) {
                flat = false;
                handler.removeCallbacks(fallAsleep);
                setEcoSleeping(false);
            } else if (!flat && z > 8.4f && x < 3.4f && y < 3.4f) {
                flat = true;
                handler.postDelayed(fallAsleep, 5000);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    private final Runnable cameraAvailable = () -> {
        probingCamera = false;
        if (!activeCameraIds.isEmpty() || !cameraBusy) return;
        cameraBusy = false;
        ShizukuBridge.sendKeepAliveCommand("resume_lock");
        checkGuard(pendingManualRepin);
        if (flat && ecoEnabled) scheduleEcoSleep();
    };

    private final CameraManager.AvailabilityCallback cameraCallback = new CameraManager.AvailabilityCallback() {
        @Override
        public void onCameraUnavailable(String cameraId) {
            activeCameraIds.add(cameraId);
            handler.removeCallbacks(cameraAvailable);
            if (!cameraBusy) ShizukuBridge.sendKeepAliveCommand("pause_lock");
            cameraBusy = true;
        }

        @Override
        public void onCameraAvailable(String cameraId) {
            activeCameraIds.remove(cameraId);
            if (activeCameraIds.isEmpty()) {
                handler.removeCallbacks(cameraAvailable);
                handler.postDelayed(cameraAvailable, 1500);
            }
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) { onDisplayChanged(id); }

        @Override
        public void onDisplayRemoved(int id) { onDisplayChanged(id); }

        @Override
        public void onDisplayChanged(int id) {
            if (id != 0 && id != 1) return;
            int state = ShizukuBridge.getDisplayState(RearGuardService.this, id);
            if (id == 0) {
                if (state == frontState) return;
                frontState = state;
            } else {
                if (state == rearState) return;
                rearState = state;
            }
            if (id == 1 && state == Display.STATE_ON && rearVisible()) resetRepinAttempts();
            DiagLog.log("Display", DiagLog.screens(RearGuardService.this));
            if (state == Display.STATE_ON) verifyEcoState(true);
            scheduleCheck(240);
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            screenEvent(action);
            if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                verifyEcoState(true);
            }
            if (!Intent.ACTION_SCREEN_OFF.equals(action)) scheduleCheck(250);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        ShizukuBridge.initContext(this);
        ShizukuBridge.addListener(this);
        if (!ShizukuBridge.isBinderAlive()) {
            nextReconnectAt = SystemClock.elapsedRealtime() + 5000;
            ShizukuBridge.requestBinderAsync(this);
        }

        sensorManager = getSystemService(SensorManager.class);
        displayManager = getSystemService(DisplayManager.class);
        audioManager = getSystemService(AudioManager.class);
        frontState = ShizukuBridge.getDisplayState(this, 0);
        rearState = ShizukuBridge.getDisplayState(this, 1);
        if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        cameraManager = getSystemService(CameraManager.class);
        if (cameraManager != null) {
            try {
                cameraManager.registerAvailabilityCallback(cameraCallback, handler);
                handler.postDelayed(cameraAvailable, 1500);
            } catch (RuntimeException e) {
                probingCamera = false;
                cameraBusy = false;
                DiagLog.log("Guard", "无法监听相机状态 " + e);
            }
        } else {
            probingCamera = false;
            cameraBusy = false;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            if (intent == null || intent.getBooleanExtra(EXTRA_USER_DISABLE_PREF, true)) {
                getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putBoolean(MainActivity.PREF_AUTO_KEEP_REAR, false)
                        .apply();
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean preferred = getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean("eco_facedown", true);
        ecoEnabled = intent == null ? preferred : intent.getBooleanExtra("eco_facedown", preferred);
        if (!isRunning) {
            isRunning = true;
            startForeground(NOTIF_ID, buildNotification());
            handler.postDelayed(watchdog, WATCHDOG_MS);
            MainActivity.notifyRuntimeStateChanged();
        }
        configureEcoSensor();
        if (ACTION_REPIN_NOW.equals(action)) {
            wrongDisplay = false;
            directAttempts = 0;
            recreateAttempted = false;
            nextRecoveryAt = 0;
            resetRepinAttempts();
            pendingManualRepin = true;
            setEcoSleeping(false);
            checkGuard(true);
        } else {
            updateNotification();
            scheduleCheck(180);
        }
        return START_STICKY;
    }

    private void configureEcoSensor() {
        if (sensorManager != null && ecoEnabled && !sensorRegistered) {
            Sensor sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, false);
            if (sensor != null) {
                sensorRegistered = sensorManager.registerListener(motion, sensor, 500_000, handler);
            }
        } else if (!ecoEnabled && sensorRegistered) {
            sensorManager.unregisterListener(motion);
            sensorRegistered = false;
        }
        RearPetActivity.setEcoFaceDownEnabled(ecoEnabled);
        if (!ecoEnabled) {
            flat = false;
            handler.removeCallbacks(fallAsleep);
            setEcoSleeping(false);
        }
    }

    private void scheduleEcoSleep() {
        handler.removeCallbacks(fallAsleep);
        handler.postDelayed(fallAsleep, 5000);
    }

    private void verifyEcoState(boolean changed) {
        boolean stale = lastMotionSample < 0 || SystemClock.elapsedRealtime() - lastMotionSample > 1500;
        if (!RearPetActivity.hasRearInstance() || (changed && stale)) {
            flat = false;
            handler.removeCallbacks(fallAsleep);
            setEcoSleeping(false);
        }
    }

    private void setEcoSleeping(boolean sleeping) {
        if (ecoSleeping == sleeping) return;
        updateEcoState(sleeping);
        RearPetActivity.setEcoBlackIfRunning(sleeping);
    }

    private void updateEcoState(boolean sleeping) {
        ecoSleeping = sleeping;
        if (!sleeping) scheduleCheck(150);
    }

    private void scheduleCheck(long delay) {
        handler.removeCallbacks(check);
        if (isRunning) handler.postDelayed(check, delay);
    }

    @Override
    public void onShizukuStateChanged() {
        if (isRunning) checkGuard(false);
    }

    private boolean ensureConnected() {
        boolean wasConnected = connected;
        connected = ShizukuBridge.isPermissionGranted();
        if (connected) {
            nextReconnectAt = 0;
            if (!wasConnected) {
                nextRepinAt = 0;
                if (status == Status.DISCONNECTED || status == Status.UNAUTHORIZED) setStatus(Status.WAITING);
            }
            return true;
        }

        boolean alive = ShizukuBridge.isBinderAlive();
        setStatus(alive ? Status.UNAUTHORIZED : Status.DISCONNECTED);
        long now = SystemClock.elapsedRealtime();
        if (now >= nextReconnectAt) {
            nextReconnectAt = now + 5000;
            ShizukuBridge.requestBinderAsync(this);
        }
        scheduleCheck(Math.max(250, nextReconnectAt - now));
        return false;
    }

    private boolean frontOffAndLocked() {
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return ShizukuBridge.getDisplayState(this, 0) == Display.STATE_OFF
                && keyguard != null && keyguard.isKeyguardLocked();
    }

    boolean canRunRecovery(String mode) {
        if (activeInstance != this || !isRunning || wrongDisplay || cameraBusy) return false;
        if (audioManager != null) {
            int audioMode = audioManager.getMode();
            if (audioMode == AudioManager.MODE_RINGTONE || audioMode == AudioManager.MODE_IN_CALL
                    || audioMode == AudioManager.MODE_IN_COMMUNICATION) return false;
        }
        if (ecoSleeping) return false;
        if ("guard_repin_user".equals(mode)) return true;
        if ("keepalive".equals(mode)) return RearPetActivity.hasRearInstance() && RearPetActivity.activeDisplayId == 1;
        if ("guard_repin_lock".equals(mode)) return inLockWindow();
        return ShizukuBridge.isDisplayAwake(this, 1)
                && ("guard_repin".equals(mode) || frontOffAndLocked());
    }

    private void checkGuard(boolean forced) {
        DiagLog.count("guard_check");
        if (!isRunning || blocked() || (!forced && inLockWindow() && !checkingLock)) return;
        if (!ensureConnected()) { DiagLog.count("skip_shz"); return; }
        ShizukuBridge.ensureRearKeepAlive(this);
        if (pendingManualRepin && probingCamera) return;
        if (wrongDisplay) {
            setStatus(Status.PAUSED);
            return;
        }
        if (!canRunRecovery("guard_repin_user")) {
            if (forced || pendingManualRepin || lostTask || !RearPetActivity.hasRearInstance()) setStatus(Status.PAUSED);
            return;
        }
        forced |= pendingManualRepin;
        if (!forced && !inLockWindow() && !ShizukuBridge.isDisplayAwake(this, 1)) {
            if (lostTask || !RearPetActivity.hasRearInstance()) setStatus(Status.PAUSED);
            return;
        }
        if (repairInFlight || ShizukuBridge.isProjectionInFlight()) {
            scheduleCheck(1500);
            return;
        }
        pendingManualRepin = false;

        long now = SystemClock.elapsedRealtime();
        if (!forced && (lostTask || !RearPetActivity.hasRearInstance())
                && !(RearPetActivity.isVisible && RearPetActivity.activeDisplayId == 1)) {
            recoverMissingTask(now);
            return;
        }
        if (!forced && rearVisible()) {
            DiagLog.count("skip_already_vis");
            if (status != Status.ACTIVE || lostTask) markRecovered();
            return;
        }
        if (!forced && (ecoSleeping || failedRepins >= MAX_REPIN_ATTEMPTS)) {
            setStatus(Status.PAUSED);
            return;
        }
        if (!forced && !inLockWindow() && now < nextRepinAt) {
            scheduleCheck(nextRepinAt - now);
            return;
        }
        nextRepinAt = now + 3500;
        runRepair(forced ? "guard_repin_user" : inLockWindow() ? "guard_repin_lock" : "guard_repin");
    }

    private void recoverMissingTask(long now) {
        lostTask = true;
        if (!frontOffAndLocked()) {
            DiagLog.frontSkip(this);
            setStatus(Status.PAUSED);
            return;
        }
        boolean canRecreate = !recreateAttempted;
        if (now < nextRecoveryAt) {
            setStatus(Status.PAUSED);
            if (directAttempts < MAX_DIRECT_ATTEMPTS || canRecreate) scheduleCheck(nextRecoveryAt - now);
            return;
        }
        if (directAttempts == 0 || (directAttempts < MAX_DIRECT_ATTEMPTS && !canRecreate)) {
            directAttempts++;
            nextRecoveryAt = now + RECOVERY_COOLDOWN_MS;
            runRepair("guard_start");
        } else if (canRecreate) {
            recreateAttempted = true;
            nextRecoveryAt = now + RECOVERY_COOLDOWN_MS;
            runRepair("guard_recreate");
        } else {
            setStatus(Status.PAUSED);
        }
    }

    private void runRepair(String mode) {
        boolean repin = mode.startsWith("guard_repin");
        DiagLog.count(repin ? "refront_try" : "recreate_try");
        repairInFlight = true;
        ShizukuBridge.repairRearDisplay(this, mode, (ok, output) -> {
            repairInFlight = false;
            DiagLog.result(repin, ok, output);
            if (ok) stopLockChecks();
            if (activeInstance != this || !isRunning || !ensureConnected()) return;
            if (wrongDisplay || output.contains("FAIL:wrong_display:")) {
                notifyWrongDisplay();
            } else if (ok) {
                markRecovered();
            } else if (output.contains("OK:yield:") || output.contains("OK:defer")) {
                setStatus(Status.PAUSED);
                if ("guard_recreate".equals(mode)) recreateAttempted = false;
                if ("guard_start".equals(mode)) directAttempts = Math.max(0, directAttempts - 1);
                if ("guard_repin_user".equals(mode) && output.equals("OK:defer")) pendingManualRepin = true;
            } else if (repin && output.contains("OK:no_rear_task")) {
                lostTask = true;
                recoverMissingTask(SystemClock.elapsedRealtime());
            } else if (repin) {
                failedRepins++;
                setStatus(Status.PAUSED);
                if (failedRepins >= MAX_REPIN_ATTEMPTS && output.contains("OK:refront_pending")) {
                    lostTask = true;
                    scheduleCheck(1500);
                } else if (failedRepins < MAX_REPIN_ATTEMPTS) {
                    long delay = 3500L << failedRepins;
                    nextRepinAt = SystemClock.elapsedRealtime() + delay;
                    scheduleCheck(delay);
                }
            } else {
                if (output.contains("OK:refront_pending")) lostTask = true;
                setStatus(Status.PAUSED);
                if (!lostTask || directAttempts < MAX_DIRECT_ATTEMPTS || !recreateAttempted) {
                    scheduleCheck(Math.max(1500, nextRecoveryAt - SystemClock.elapsedRealtime()));
                }
            }
        });
    }

    private void resetRepinAttempts() {
        failedRepins = 0;
        nextRepinAt = 0;
    }

    private void markRecovered() {
        resetRepinAttempts();
        wrongDisplay = false;
        lostTask = false;
        directAttempts = 0;
        recreateAttempted = false;
        nextRecoveryAt = 0;
        setStatus(Status.ACTIVE);
        if (flat && ecoEnabled) scheduleEcoSleep();
    }

    private void setStatus(Status value) {
        if (status == value) return;
        status = value;
        updateNotification();
        MainActivity.notifyRuntimeStateChanged();
    }

    private void updateNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null && isRunning) manager.notify(NOTIF_ID, buildNotification());
    }

    private Notification buildNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "背屏桌宠常驻", NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 11, new Intent(this, MainActivity.class), flags);
        PendingIntent restore = PendingIntent.getService(this, 12,
                new Intent(this, RearGuardService.class).setAction(ACTION_REPIN_NOW), flags);
        PendingIntent stop = PendingIntent.getService(this, 13,
                new Intent(this, RearGuardService.class)
                        .setAction(ACTION_STOP)
                        .putExtra(EXTRA_USER_DISABLE_PREF, true), flags);
        Intent shizuku = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
        PendingIntent activate = shizuku == null ? open : PendingIntent.getActivity(this, 14, shizuku, flags);

        String title = "背屏桌宠运行中";
        String subtitle = ecoEnabled ? "自动保持背屏常驻 · 贴桌自动黑屏省电" : "锁屏或切走后自动保持背屏常驻";
        PendingIntent click = open;
        String action = "立即拉回背屏";
        PendingIntent primary = restore;
        switch (status) {
            case WAITING:
                title = "正在准备背屏桌宠";
                subtitle = "正在确认背屏显示状态…";
                break;
            case PAUSED:
                title = "背屏桌宠已暂停";
                if (wrongDisplay || lostTask || !RearPetActivity.hasRearInstance()) {
                    subtitle = "打开应用，点「一键恢复背屏」即可重新显示";
                    click = open;
                    primary = open;
                    action = "去恢复";
                } else {
                    subtitle = "被其他画面临时打断，点此立即拉回背屏";
                    click = restore;
                }
                break;
            case DISCONNECTED:
                title = "Shizuku 未在运行";
                subtitle = "点此打开 Shizuku 并点击「启动」";
                action = "打开 Shizuku";
                primary = activate;
                click = activate;
                break;
            case UNAUTHORIZED:
                title = "等待 Shizuku 授权";
                subtitle = "点此打开桌宠完成一键授权";
                action = "去授权";
                primary = open;
                break;
            default:
                break;
        }
        return new Notification.Builder(this, CHANNEL_ID).setContentTitle(title).setContentText(subtitle)
                .setSmallIcon(R.drawable.ic_launcher).setOngoing(true).setContentIntent(click)
                .addAction(new Notification.Action.Builder(null, action, primary).build())
                .addAction(new Notification.Action.Builder(null, "关闭常驻", stop).build()).build();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(lockCheck);
        isRunning = false;
        activeInstance = null;
        MainActivity.notifyRuntimeStateChanged();
        ShizukuBridge.removeListener(this);
        ShizukuBridge.stopRearKeepAlive();
        handler.removeCallbacksAndMessages(null);
        if (sensorRegistered) sensorManager.unregisterListener(motion);
        sensorRegistered = false;
        RearPetActivity.setEcoFaceDownEnabled(ecoEnabled);
        if (cameraManager != null) {
            try {
                cameraManager.unregisterAvailabilityCallback(cameraCallback);
            } catch (RuntimeException e) {
                DiagLog.log("Guard", "无法取消相机监听 " + e);
            }
        }
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        unregisterReceiver(screenReceiver);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
