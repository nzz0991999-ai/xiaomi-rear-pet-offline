package com.mirearpet.offline;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Pure-offline standalone launcher for Xiaomi Rear Screen Pet:
 * - Separation of first-time 3-step activation wizard vs ultra-clean daily dashboard
 * - Top-priority 1-tap start/stop main control paired with instant 5-color switcher
 * - 1-stop keep-alive health check with safe Xiaomi/Android system settings shortcuts
 * - Collapsible advanced settings & jargon-free user prompts
 */
public class MainActivity extends Activity implements ShizukuBridge.Listener, DiagLog.Listener {
    private static final int REQ_NOTIF_PERM = 100;
    static final String PREF_AUTO_KEEP_REAR = "auto_keep_rear";
    private static final String PREF_ECO_FACEDOWN = "eco_facedown";
    private static final String PREF_NOTIF_PERM_ASKED = "notif_perm_asked";

    private static final String[] MOOD_KEYS = {"idle", "running", "waiting_user", "completed_unread", "failed"};
    private static final String[] MOOD_NAMES = {"白", "蓝", "黄", "绿", "红"};
    private static final String[] MOOD_FULL_NAMES = {"月光白", "星际蓝", "琥珀黄", "翡翠绿", "霓虹红"};
    private static final String[] MOOD_DESCS = {"待机呼吸", "专注电光", "好奇蹦跳", "开心笑眼", "机甲警报"};
    private static final String[] MOOD_ACCENTS = {"#DCEEFF", "#1CF0FF", "#FFB424", "#2CF59E", "#FF485C"};
    private static final String[] MOOD_BG_ON = {"#1E2C3B", "#0C3440", "#35260C", "#0C3224", "#3A131A"};

    private static volatile WeakReference<MainActivity> activeActivityRef = new WeakReference<>(null);

    private SharedPreferences prefs;
    private ScrollView rootScroll;

    // Top OTA update banner
    private Button updateBannerBtn;
    private AppUpdater.UpdateInfo pendingUpdate;

    // 3-step first-time setup wizard (shown when Shizuku is not ready)
    private LinearLayout wizardCard;
    private LinearLayout step1Box;
    private TextView step1Title;
    private TextView step1Badge;
    private LinearLayout step1Body;
    private TextView step1Desc;
    private Button wizardInstallShizukuBtn;
    private LinearLayout step1StartRow;
    private TextView step1GuideToggle;
    private TextView step1GuideBody;

    private TextView wizCollapseBtn;
    private LinearLayout step2Box;
    private TextView step2Title;
    private TextView step2Badge;
    private LinearLayout step2Body;
    private TextView step2Desc;
    private Button wizardAuthShizukuBtn;
    private LinearLayout step2PendingSubRow;
    private Button wizardManualAuthBtn;
    private Button wizardHealthToggleBtn;
    private Button step2PostGrantHealthBtn;

    private LinearLayout step3Box;
    private TextView step3Title;
    private TextView step3Badge;
    private Button wizardStartPetBtn;

    // Compact ready capsule (shown when Shizuku is running & authorized)
    private LinearLayout statusCapsuleRow;
    private TextView capsuleStatusText;
    private TextView capsuleActionText;

    // 4-item keep-alive health check panel
    private LinearLayout healthPanel;
    private boolean healthPanelExpanded = false;
    private LinearLayout healthShizukuRow;
    private TextView healthShizukuDot;
    private TextView healthShizukuStatus;
    private LinearLayout healthNotifRow;
    private TextView healthNotifDot;
    private TextView healthNotifStatus;
    private LinearLayout healthBatteryRow;
    private TextView healthBatteryDot;
    private TextView healthBatteryStatus;
    private LinearLayout healthAutoStartRow;
    private TextView healthAutoStartStatus;

    // Core Main Control Card (top priority)
    private LinearLayout mainControlCard;
    private TextView petRunStateTitle;
    private TextView petRunStateSub;
    private Button startPetBtn;
    private LinearLayout runningActionsRow;
    private Button stopPetBtn;
    private Button repinPetBtn;

    // 5-Color Quick Switcher Card
    private final Button[] moodButtons = new Button[MOOD_KEYS.length];
    private TextView currentMoodText;

    // Collapsed Advanced Settings & Diagnostics Card
    private TextView advancedToggle;
    private LinearLayout advancedContentBox;
    private Switch autoKeepSwitch;
    private Switch ecoFaceDownSwitch;
    private TextView versionInfoText;
    private Button manualCheckUpdateBtn;
    private Button reinstallShizukuBtn;
    private TextView diagToggle;
    private LinearLayout diagContentBox;
    private TextView diagLogView;

    // Runtime & install state
    private boolean syncingSwitches = false;
    private boolean installBusy = false;
    private boolean installingShizuku = false;
    private String activeInstallStatus = "";
    private boolean petSessionActive = false;
    private long lastLaunchOkAt = 0L;
    private boolean guardStartPending = false;
    private boolean projecting = false;
    private boolean repinning = false;
    private boolean stopping = false;
    private int projectionRequest = 0;
    private int stopRequest = 0;
    private boolean pendingLaunchAfterNotifPerm = false;
    private boolean pendingGuardAfterNotifPerm = false;
    private boolean justAuthorizedInWizard = false;

    private Toast activeToast;
    private String lastToastMsg = "";
    private long lastToastAt = 0L;

    static void notifyRuntimeStateChanged() {
        MainActivity act = activeActivityRef.get();
        if (act != null && !act.isDestroyed()) {
            act.runOnUiThread(() -> {
                if (!act.isDestroyed()) {
                    act.guardStartPending = false;
                    act.syncPetSessionFromRuntime();
                    act.refreshAllUi();
                }
            });
        }
    }

    static void onRearInstanceDestroyed() {
        MainActivity act = activeActivityRef.get();
        if (act != null && !act.isDestroyed()) {
            act.runOnUiThread(() -> {
                if (!act.isDestroyed()) {
                    act.lastLaunchOkAt = 0L;
                    act.syncPetSessionFromRuntime();
                    act.refreshAllUi();
                }
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeActivityRef = new WeakReference<>(this);
        prefs = getSharedPreferences(RearPetActivity.PREFS_NAME, MODE_PRIVATE);
        ShizukuBridge.initContext(getApplicationContext());
        ShizukuBridge.addListener(this);
        DiagLog.addListener(this);

        getWindow().setStatusBarColor(Color.parseColor("#080B12"));
        getWindow().setNavigationBarColor(Color.parseColor("#080B12"));

        setContentView(buildUi());

        DiagLog.log("App", "离线版 v" + AppUpdater.getLocalVersionName(this) + " | "
                + Build.MANUFACTURER + " " + Build.MODEL
                + " | Android " + Build.VERSION.RELEASE);

        ShizukuBridge.requestBinderAsync(this);
        ShizukuBridge.captureOfficialRearRotation(this, ShizukuBridge.detectRearDisplayId(this));
        syncPetSessionFromRuntime();
        refreshAllUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivityRef = new WeakReference<>(this);
        if (!RearGuardService.isRunning) {
            guardStartPending = false;
        }
        ShizukuBridge.requestBinderAsync(this);
        ShizukuBridge.captureOfficialRearRotation(this, ShizukuBridge.detectRearDisplayId(this));
        syncPetSessionFromRuntime();
        refreshAllUi();
        AppUpdater.onResume(this);
        checkForUpdate(false);
    }

    @Override
    protected void onPause() {
        AppUpdater.onPause(this);
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        AppUpdater.onActivityResult(requestCode);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF_PERM) {
            boolean launchNext = pendingLaunchAfterNotifPerm;
            boolean guardNext = pendingGuardAfterNotifPerm;
            pendingLaunchAfterNotifPerm = false;
            pendingGuardAfterNotifPerm = false;
            refreshAllUi();
            if (launchNext) {
                executeProjectToRear(false);
            } else if (guardNext) {
                enableAutoKeepWhileRunning();
            } else if (!hasNotificationPermission()) {
                showToast("未开启通知权限，如需开启可再次点击前往系统设置");
            } else {
                showToast("通知权限已开启");
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (activeActivityRef.get() == this) {
            activeActivityRef = new WeakReference<>(null);
        }
        ShizukuBridge.removeListener(this);
        DiagLog.removeListener(this);
        if (activeToast != null) {
            try { activeToast.cancel(); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onShizukuStateChanged() {
        refreshAllUi();
    }

    @Override
    public void onLogUpdated() {
        if (diagLogView != null) {
            diagLogView.setText(diagnosticSummary());
        }
    }

    private void syncPetSessionFromRuntime() {
        if (stopping) {
            petSessionActive = false;
            lastLaunchOkAt = 0L;
            return;
        }
        boolean freshLaunchGrace = lastLaunchOkAt > 0L
                && (SystemClock.elapsedRealtime() - lastLaunchOkAt) < 1500L;
        if (RearPetActivity.hasRearInstance() || RearGuardService.isRunning || freshLaunchGrace) {
            petSessionActive = true;
        } else if (!projecting && !repinning && !ShizukuBridge.isProjectionInFlight()) {
            petSessionActive = false;
        }
    }

    private boolean isPetRunning() {
        if (stopping) return false;
        return petSessionActive || RearPetActivity.hasRearInstance() || RearGuardService.isRunning;
    }

    private boolean isAutoKeepEnabled() {
        return prefs.getBoolean(PREF_AUTO_KEEP_REAR, true);
    }

    private boolean hasNotificationPermission() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean enabled = (nm == null || nm.areNotificationsEnabled());
        if (!enabled) return false;
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean isIgnoringBatteryOptimizations() {
        PowerManager pm = getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void showToast(String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (msg.equals(lastToastMsg) && (now - lastToastAt) < 2000L) {
            return;
        }
        if (activeToast != null) {
            try { activeToast.cancel(); } catch (Throwable ignored) {}
        }
        lastToastMsg = msg;
        lastToastAt = now;
        activeToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT);
        activeToast.show();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundedBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            gd.setStroke(dp(1), strokeColor);
        }
        return gd;
    }

    private LinearLayout makeCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBg(Color.parseColor("#111722"), Color.parseColor("#243044"), 16));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        if (title != null && !title.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(title);
            tv.setTextColor(Color.parseColor("#EAF6FF"));
            tv.setTextSize(15f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.bottomMargin = dp(8);
            tv.setLayoutParams(tlp);
            card.addView(tv);
        }
        return card;
    }

    private Button makeButton(String text, int bgColor, int textColor, int strokeColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(14f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedBg(bgColor, strokeColor, 12));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(Color.parseColor("#1D283A"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(12);
        v.setLayoutParams(lp);
        return v;
    }

    private View buildUi() {
        rootScroll = new ScrollView(this);
        rootScroll.setBackgroundColor(Color.parseColor("#080B12"));
        rootScroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int padH = dp(16);
        final int padTopBase = dp(14);
        final int padBottomBase = dp(24);
        root.setPadding(padH, padTopBase, padH, padBottomBase);

        rootScroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset;
            int bottomInset;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                topInset = bars.top;
                bottomInset = bars.bottom;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                bottomInset = insets.getSystemWindowInsetBottom();
            }
            root.setPadding(padH, topInset + padTopBase, padH, bottomInset + padBottomBase);
            return insets;
        });

        // 1. Header Row
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hrLp.bottomMargin = dp(10);
        headerRow.setLayoutParams(hrLp);

        TextView title = new TextView(this);
        title.setText("背屏桌宠 · 离线版");
        title.setTextColor(Color.parseColor("#34E8FF"));
        title.setTextSize(22f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        headerRow.addView(title);

        TextView sub = new TextView(this);
        sub.setText("无需电脑 · 5 色互动大眼睛 · v" + AppUpdater.getLocalVersionName(this));
        sub.setTextColor(Color.parseColor("#8FA3B8"));
        sub.setTextSize(12f);
        headerRow.addView(sub);
        root.addView(headerRow);

        // 2. Prominent OTA Update Banner (never buried inside collapsed panels)
        updateBannerBtn = makeButton("发现新版本 · 立即更新", Color.parseColor("#1C1540"),
                Color.parseColor("#E4CEFF"), Color.parseColor("#8E63FF"));
        updateBannerBtn.setTextSize(13.5f);
        updateBannerBtn.setPadding(dp(14), dp(11), dp(14), dp(11));
        LinearLayout.LayoutParams ubLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ubLp.bottomMargin = dp(10);
        updateBannerBtn.setLayoutParams(ubLp);
        updateBannerBtn.setVisibility(View.GONE);
        updateBannerBtn.setOnClickListener(v -> startPendingUpdate());
        root.addView(updateBannerBtn);

        // 3A. First-time 3-Step Activation Wizard (auto-collapses into Status Capsule once ready)
        root.addView(buildWizardCard());

        // 3B. Ready Status Capsule (shown once Shizuku is running & authorized)
        root.addView(buildStatusCapsule());

        // 3C. Expandable 4-Item Keep-Alive Health Check Panel
        root.addView(buildHealthPanel());

        // 4. Top-Priority Main Control Card (Start / Stop / Pull back to rear)
        root.addView(buildMainControlCard());

        // 5. 5-Color Quick Switcher Card (right below Main Control)
        root.addView(buildColorSwitcherCard());

        // 6. Regular Phone / Tablet Fullscreen Mode Card
        root.addView(buildFullscreenCard());

        // 7. Default-Collapsed Advanced Settings & More Card
        root.addView(buildAdvancedCard());

        rootScroll.addView(root);
        return rootScroll;
    }

    private View buildWizardCard() {
        wizardCard = makeCard(null);
        wizardCard.setBackground(roundedBg(Color.parseColor("#121926"), Color.parseColor("#2B415E"), 16));

        LinearLayout wizTitleRow = new LinearLayout(this);
        wizTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        wizTitleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView wizHeader = new TextView(this);
        wizHeader.setText("3 步快速开通背屏");
        wizHeader.setTextColor(Color.parseColor("#EAF6FF"));
        wizHeader.setTextSize(16f);
        wizHeader.setTypeface(Typeface.DEFAULT_BOLD);
        wizHeader.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        wizTitleRow.addView(wizHeader);

        wizCollapseBtn = new TextView(this);
        wizCollapseBtn.setText("进入极简主页 ▸");
        wizCollapseBtn.setTextColor(Color.parseColor("#7CFFBE"));
        wizCollapseBtn.setTextSize(12f);
        wizCollapseBtn.setTypeface(Typeface.DEFAULT_BOLD);
        wizCollapseBtn.setVisibility(View.GONE);
        wizCollapseBtn.setOnClickListener(v -> {
            justAuthorizedInWizard = false;
            refreshAllUi();
        });
        wizTitleRow.addView(wizCollapseBtn);
        wizardCard.addView(wizTitleRow);

        TextView wizSub = new TextView(this);
        wizSub.setText("首次使用只需开通一次，全程手机独立完成，无需连电脑");
        wizSub.setTextColor(Color.parseColor("#8FA3B8"));
        wizSub.setTextSize(11.5f);
        LinearLayout.LayoutParams wsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wsLp.topMargin = dp(2);
        wsLp.bottomMargin = dp(10);
        wizSub.setLayoutParams(wsLp);
        wizardCard.addView(wizSub);

        // Step 1: Install & Start Shizuku
        step1Box = makeWizardStepContainer();
        LinearLayout s1Header = makeStepHeaderRow();
        step1Title = makeStepTitleView("第 1 步 · 安装并启动 Shizuku");
        step1Badge = makeStepBadgeView();
        s1Header.addView(step1Title);
        s1Header.addView(step1Badge);
        step1Box.addView(s1Header);

        step1Body = new LinearLayout(this);
        step1Body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams s1bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s1bLp.topMargin = dp(8);
        step1Body.setLayoutParams(s1bLp);

        step1Desc = new TextView(this);
        step1Desc.setTextColor(Color.parseColor("#B5C7DA"));
        step1Desc.setTextSize(12f);
        step1Desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams s1dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s1dLp.bottomMargin = dp(8);
        step1Desc.setLayoutParams(s1dLp);
        step1Body.addView(step1Desc);

        wizardInstallShizukuBtn = makeButton("一键安装 Shizuku", Color.parseColor("#2A210F"),
                Color.parseColor("#FFD166"), Color.parseColor("#8A681D"));
        wizardInstallShizukuBtn.setOnClickListener(v -> AppUpdater.startInstall(this, null));
        step1Body.addView(wizardInstallShizukuBtn);

        step1StartRow = new LinearLayout(this);
        step1StartRow.setOrientation(LinearLayout.HORIZONTAL);
        Button openShzBtn = makeButton("打开 Shizuku", Color.parseColor("#2A210F"),
                Color.parseColor("#FFD166"), Color.parseColor("#8A681D"));
        LinearLayout.LayoutParams osLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f);
        osLp.rightMargin = dp(8);
        openShzBtn.setLayoutParams(osLp);
        openShzBtn.setOnClickListener(v -> openShizukuManager());
        step1StartRow.addView(openShzBtn);

        Button devOptBtn = makeButton("去开发者选项", Color.parseColor("#162233"),
                Color.parseColor("#9CEEFF"), Color.parseColor("#2C4E70"));
        devOptBtn.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        devOptBtn.setOnClickListener(v -> openDeveloperOptions());
        step1StartRow.addView(devOptBtn);
        step1Body.addView(step1StartRow);

        step1GuideToggle = new TextView(this);
        step1GuideToggle.setText("▸ 查看详细步骤");
        step1GuideToggle.setTextColor(Color.parseColor("#7ADDF5"));
        step1GuideToggle.setTextSize(12f);
        step1GuideToggle.setPadding(dp(2), dp(8), dp(2), dp(2));
        step1Body.addView(step1GuideToggle);

        step1GuideBody = new TextView(this);
        step1GuideBody.setText(
                "1. 开启调试：手机「设置 → 我的设备 → 全部参数」连点 OS 版本，再去「开发者选项」打开 USB 调试、无线调试、USB 调试（安全设置）\n"
                + "2. 无线配对：打开 Shizuku 点「配对」，进无线调试看 6 位配对码填入通知栏\n"
                + "3. 点击启动：返回 Shizuku 点「启动」，看到「正在运行」即完成"
        );
        step1GuideBody.setTextColor(Color.parseColor("#9AB0C6"));
        step1GuideBody.setTextSize(11.5f);
        step1GuideBody.setLineSpacing(dp(3), 1f);
        step1GuideBody.setBackground(roundedBg(Color.parseColor("#0A0F18"), Color.parseColor("#1D2A3D"), 10));
        step1GuideBody.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gbLp.topMargin = dp(6);
        step1GuideBody.setLayoutParams(gbLp);
        step1GuideBody.setVisibility(View.GONE);
        step1GuideToggle.setOnClickListener(v -> {
            boolean show = step1GuideBody.getVisibility() != View.VISIBLE;
            step1GuideBody.setVisibility(show ? View.VISIBLE : View.GONE);
            step1GuideToggle.setText(show ? "▾ 收起详细步骤" : "▸ 查看详细步骤");
        });
        step1Body.addView(step1GuideBody);
        step1Box.addView(step1Body);
        wizardCard.addView(step1Box);

        // Step 2: Authorize Shizuku & Keep-alive check
        step2Box = makeWizardStepContainer();
        LinearLayout s2Header = makeStepHeaderRow();
        step2Title = makeStepTitleView("第 2 步 · 授权并开启防掉线");
        step2Badge = makeStepBadgeView();
        s2Header.addView(step2Title);
        s2Header.addView(step2Badge);
        step2Box.addView(s2Header);

        step2Body = new LinearLayout(this);
        step2Body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams s2bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2bLp.topMargin = dp(8);
        step2Body.setLayoutParams(s2bLp);

        step2Desc = new TextView(this);
        step2Desc.setText("点击下方按钮并在弹窗中选「始终允许」；授权后可顺手检查防掉线设置。");
        step2Desc.setTextColor(Color.parseColor("#B5C7DA"));
        step2Desc.setTextSize(12f);
        LinearLayout.LayoutParams s2dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        s2dLp.bottomMargin = dp(8);
        step2Desc.setLayoutParams(s2dLp);
        step2Body.addView(step2Desc);

        wizardAuthShizukuBtn = makeButton("一键授权 Shizuku", Color.parseColor("#0D3B4C"),
                Color.parseColor("#7AF4FF"), Color.parseColor("#34E8FF"));
        LinearLayout.LayoutParams waLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        waLp.bottomMargin = dp(8);
        wizardAuthShizukuBtn.setLayoutParams(waLp);
        wizardAuthShizukuBtn.setOnClickListener(v -> {
            justAuthorizedInWizard = true;
            handleShizukuAuthorize();
        });
        step2Body.addView(wizardAuthShizukuBtn);

        step2PendingSubRow = new LinearLayout(this);
        step2PendingSubRow.setOrientation(LinearLayout.HORIZONTAL);

        wizardManualAuthBtn = makeButton("打开 Shizuku 手动允许", Color.parseColor("#141C2A"),
                Color.parseColor("#A9BED4"), Color.parseColor("#27374D"));
        wizardManualAuthBtn.setTextSize(12f);
        wizardManualAuthBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams wmaLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f);
        wmaLp.rightMargin = dp(8);
        wizardManualAuthBtn.setLayoutParams(wmaLp);
        wizardManualAuthBtn.setOnClickListener(v -> {
            justAuthorizedInWizard = true;
            openShizukuManager();
        });
        step2PendingSubRow.addView(wizardManualAuthBtn);

        wizardHealthToggleBtn = makeButton("防掉线体检", Color.parseColor("#14232E"),
                Color.parseColor("#88E8FF"), Color.parseColor("#29536B"));
        wizardHealthToggleBtn.setTextSize(12f);
        wizardHealthToggleBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        wizardHealthToggleBtn.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f));
        wizardHealthToggleBtn.setOnClickListener(v -> {
            healthPanelExpanded = !healthPanelExpanded;
            refreshAllUi();
        });
        step2PendingSubRow.addView(wizardHealthToggleBtn);
        step2Body.addView(step2PendingSubRow);

        step2PostGrantHealthBtn = makeButton("一键检查防掉线设置", Color.parseColor("#132824"),
                Color.parseColor("#7CFFBE"), Color.parseColor("#277554"));
        step2PostGrantHealthBtn.setTextSize(12.5f);
        step2PostGrantHealthBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        step2PostGrantHealthBtn.setVisibility(View.GONE);
        step2PostGrantHealthBtn.setOnClickListener(v -> {
            healthPanelExpanded = !healthPanelExpanded;
            refreshAllUi();
        });
        step2Body.addView(step2PostGrantHealthBtn);
        step2Box.addView(step2Body);
        wizardCard.addView(step2Box);

        // Step 3: Launch Rear Screen Pet
        step3Box = makeWizardStepContainer();
        LinearLayout.LayoutParams s3Lp = (LinearLayout.LayoutParams) step3Box.getLayoutParams();
        s3Lp.bottomMargin = 0;
        step3Box.setLayoutParams(s3Lp);
        LinearLayout s3Header = makeStepHeaderRow();
        step3Title = makeStepTitleView("第 3 步 · 开启背屏桌宠");
        step3Badge = makeStepBadgeView();
        s3Header.addView(step3Title);
        s3Header.addView(step3Badge);
        step3Box.addView(s3Header);

        wizardStartPetBtn = makeButton("开启背屏桌宠", Color.parseColor("#0D3B4C"),
                Color.parseColor("#7AF4FF"), Color.parseColor("#34E8FF"));
        wizardStartPetBtn.setTextSize(16f);
        wizardStartPetBtn.setPadding(dp(16), dp(13), dp(16), dp(13));
        LinearLayout.LayoutParams wspLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wspLp.topMargin = dp(8);
        wizardStartPetBtn.setLayoutParams(wspLp);
        wizardStartPetBtn.setVisibility(View.GONE);
        wizardStartPetBtn.setOnClickListener(v -> {
            justAuthorizedInWizard = false;
            handleStartPetClick();
        });
        step3Box.addView(wizardStartPetBtn);
        step3Box.setOnClickListener(v -> {
            justAuthorizedInWizard = false;
            handleStartPetClick();
        });
        wizardCard.addView(step3Box);

        return wizardCard;
    }

    private LinearLayout makeWizardStepContainer() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundedBg(Color.parseColor("#0D131D"), Color.parseColor("#1E2B3E"), 12));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        box.setLayoutParams(lp);
        return box;
    }

    private LinearLayout makeStepHeaderRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView makeStepTitleView(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#DCEBFA"));
        tv.setTextSize(13.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return tv;
    }

    private TextView makeStepBadgeView() {
        TextView tv = new TextView(this);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private View buildStatusCapsule() {
        statusCapsuleRow = new LinearLayout(this);
        statusCapsuleRow.setOrientation(LinearLayout.HORIZONTAL);
        statusCapsuleRow.setGravity(Gravity.CENTER_VERTICAL);
        statusCapsuleRow.setPadding(dp(14), dp(10), dp(14), dp(10));
        statusCapsuleRow.setBackground(roundedBg(Color.parseColor("#0D241C"), Color.parseColor("#277554"), 999));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        statusCapsuleRow.setLayoutParams(lp);

        capsuleStatusText = new TextView(this);
        capsuleStatusText.setTextSize(12.5f);
        capsuleStatusText.setTypeface(Typeface.DEFAULT_BOLD);
        capsuleStatusText.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusCapsuleRow.addView(capsuleStatusText);

        capsuleActionText = new TextView(this);
        capsuleActionText.setTextSize(12f);
        capsuleActionText.setTextColor(Color.parseColor("#8AD8C0"));
        statusCapsuleRow.addView(capsuleActionText);

        statusCapsuleRow.setOnClickListener(v -> {
            healthPanelExpanded = !healthPanelExpanded;
            refreshAllUi();
        });
        return statusCapsuleRow;
    }

    private View buildHealthPanel() {
        healthPanel = makeCard("防掉线体检（点击未绿项直达设置）");
        healthPanel.setVisibility(View.GONE);

        // 1. Shizuku permission
        healthShizukuDot = new TextView(this);
        healthShizukuStatus = new TextView(this);
        healthShizukuRow = makeHealthItemRow("Shizuku 授权", "背屏投送所需的核心权限",
                healthShizukuDot, healthShizukuStatus, this::handleHealthShizukuClick);
        healthPanel.addView(healthShizukuRow);

        // 2. Notification permission
        healthNotifDot = new TextView(this);
        healthNotifStatus = new TextView(this);
        healthNotifRow = makeHealthItemRow("通知权限", "保持后台常驻，并支持通知栏一键拉回背屏",
                healthNotifDot, healthNotifStatus, this::handleHealthNotifClick);
        healthPanel.addView(healthNotifRow);

        // 3. Unrestricted battery policy
        healthBatteryDot = new TextView(this);
        healthBatteryStatus = new TextView(this);
        healthBatteryRow = makeHealthItemRow("省电策略无限制", "在省电策略里选「无限制」，顺手把 Shizuku 也设为无限制",
                healthBatteryDot, healthBatteryStatus, this::openBatteryUnrestrictedSettings);
        healthPanel.addView(healthBatteryRow);

        // 4. Xiaomi AutoStart & Background pop-up shortcut
        TextView autoDot = new TextView(this);
        autoDot.setText("●");
        autoDot.setTextSize(13f);
        autoDot.setTextColor(Color.parseColor("#34E8FF"));
        healthAutoStartStatus = new TextView(this);
        healthAutoStartRow = makeHealthItemRow("小米自启动与后台弹出", "建议开启，锁屏或切走后自动恢复更稳",
                autoDot, healthAutoStartStatus, this::openXiaomiAutoStartSettings);
        LinearLayout.LayoutParams lastLp = (LinearLayout.LayoutParams) healthAutoStartRow.getLayoutParams();
        lastLp.bottomMargin = 0;
        healthAutoStartRow.setLayoutParams(lastLp);
        healthPanel.addView(healthAutoStartRow);

        return healthPanel;
    }

    private LinearLayout makeHealthItemRow(String title, String subtitle,
                                           TextView dotView, TextView rightStatusView,
                                           Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundedBg(Color.parseColor("#0B1018"), Color.parseColor("#1F2D40"), 12));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        dotView.setText("●");
        dotView.setTextSize(13f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.rightMargin = dp(10);
        dotView.setLayoutParams(dlp);
        row.addView(dotView);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(Color.parseColor("#E6F2FF"));
        tvTitle.setTextSize(13.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(tvTitle);

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextColor(Color.parseColor("#8299B0"));
        tvSub.setTextSize(11f);
        tvSub.setLineSpacing(dp(1), 1f);
        textCol.addView(tvSub);
        row.addView(textCol);

        rightStatusView.setTextSize(12f);
        rightStatusView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        rightStatusView.setLayoutParams(slp);
        row.addView(rightStatusView);

        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    private View buildMainControlCard() {
        mainControlCard = makeCard(null);
        mainControlCard.setPadding(dp(16), dp(15), dp(16), dp(15));

        petRunStateTitle = new TextView(this);
        petRunStateTitle.setTextSize(15f);
        petRunStateTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mainControlCard.addView(petRunStateTitle);

        petRunStateSub = new TextView(this);
        petRunStateSub.setTextSize(12f);
        petRunStateSub.setTextColor(Color.parseColor("#8FA3B8"));
        petRunStateSub.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(3);
        subLp.bottomMargin = dp(12);
        petRunStateSub.setLayoutParams(subLp);
        mainControlCard.addView(petRunStateSub);

        // Big Primary Start Button (when stopped)
        startPetBtn = makeButton("开启背屏桌宠", Color.parseColor("#0D3B4C"),
                Color.parseColor("#7AF4FF"), Color.parseColor("#34E8FF"));
        startPetBtn.setTextSize(17f);
        startPetBtn.setPadding(dp(16), dp(14), dp(16), dp(14));
        startPetBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        startPetBtn.setOnClickListener(v -> handleStartPetClick());
        mainControlCard.addView(startPetBtn);

        // Running Action Row: Primary Stop Button + Lightweight Pull-Back Secondary Button
        runningActionsRow = new LinearLayout(this);
        runningActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        runningActionsRow.setVisibility(View.GONE);

        stopPetBtn = makeButton("停止背屏桌宠", Color.parseColor("#2B141C"),
                Color.parseColor("#FFC2CA"), Color.parseColor("#FF5C72"));
        stopPetBtn.setTextSize(15.5f);
        stopPetBtn.setPadding(dp(12), dp(13), dp(12), dp(13));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        stopLp.rightMargin = dp(8);
        stopPetBtn.setLayoutParams(stopLp);
        stopPetBtn.setOnClickListener(v -> handleStopPetClick());
        runningActionsRow.addView(stopPetBtn);

        repinPetBtn = makeButton("立即拉回背屏", Color.parseColor("#112838"),
                Color.parseColor("#8CF6FF"), Color.parseColor("#2E6F8E"));
        repinPetBtn.setTextSize(14f);
        repinPetBtn.setPadding(dp(10), dp(13), dp(10), dp(13));
        repinPetBtn.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f));
        repinPetBtn.setOnClickListener(v -> handleRepinNowClick());
        runningActionsRow.addView(repinPetBtn);

        mainControlCard.addView(runningActionsRow);
        return mainControlCard;
    }

    private View buildColorSwitcherCard() {
        LinearLayout card = makeCard("桌宠颜色与表情");

        currentMoodText = new TextView(this);
        currentMoodText.setTextSize(12.5f);
        LinearLayout.LayoutParams cmLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cmLp.bottomMargin = dp(10);
        currentMoodText.setLayoutParams(cmLp);
        card.addView(currentMoodText);

        LinearLayout moodRow = new LinearLayout(this);
        moodRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mrLp.bottomMargin = dp(8);
        moodRow.setLayoutParams(mrLp);

        for (int i = 0; i < MOOD_KEYS.length; i++) {
            final int idx = i;
            Button mb = makeButton("● " + MOOD_NAMES[i], Color.parseColor("#111722"),
                    Color.parseColor(MOOD_ACCENTS[i]), Color.parseColor("#243044"));
            mb.setTextSize(13f);
            mb.setPadding(dp(4), dp(9), dp(4), dp(9));
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < MOOD_KEYS.length - 1) mLp.rightMargin = dp(6);
            mb.setLayoutParams(mLp);
            mb.setOnClickListener(v -> handleMoodSelect(idx));
            moodButtons[i] = mb;
            moodRow.addView(mb);
        }
        card.addView(moodRow);

        TextView gestureHint = new TextView(this);
        gestureHint.setText("小贴士：轻触背屏眼睛可眨眼互动，单指长按背屏 2 秒可随时换色与校准双摄避让位置");
        gestureHint.setTextColor(Color.parseColor("#7D95AD"));
        gestureHint.setTextSize(11.5f);
        gestureHint.setLineSpacing(dp(2), 1f);
        card.addView(gestureHint);

        return card;
    }

    private View buildFullscreenCard() {
        LinearLayout card = makeCard("普通手机 / 平板全屏体验");
        TextView hint = new TextView(this);
        hint.setText("没有小米背屏也能玩，免开通直接在当前屏幕纯黑全屏运行（长按 2 秒切换 5 色）。");
        hint.setTextColor(Color.parseColor("#8FA3B8"));
        hint.setTextSize(12f);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = dp(10);
        hint.setLayoutParams(hLp);
        card.addView(hint);

        Button fullBtn = makeButton("当前屏幕全屏运行桌宠", Color.parseColor("#0F2D22"),
                Color.parseColor("#7CFFBE"), Color.parseColor("#38F59A"));
        fullBtn.setOnClickListener(v -> {
            Intent intent = new Intent(this, FullscreenPetActivity.class);
            intent.putExtra("url", RearPetActivity.OFFLINE_URL);
            intent.putExtra("rear_mode", false);
            startActivity(intent);
        });
        card.addView(fullBtn);
        return card;
    }

    private View buildAdvancedCard() {
        LinearLayout card = makeCard(null);

        advancedToggle = new TextView(this);
        advancedToggle.setText("▸ 高级设置与更多（常驻开关 · 贴桌省电 · 更新 · 诊断）");
        advancedToggle.setTextColor(Color.parseColor("#8CA5BE"));
        advancedToggle.setTextSize(13f);
        advancedToggle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(advancedToggle);

        advancedContentBox = new LinearLayout(this);
        advancedContentBox.setOrientation(LinearLayout.VERTICAL);
        advancedContentBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        acLp.topMargin = dp(12);
        advancedContentBox.setLayoutParams(acLp);

        // 1. Auto keep on rear screen switch (default true)
        LinearLayout keepRow = new LinearLayout(this);
        keepRow.setOrientation(LinearLayout.HORIZONTAL);
        keepRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout keepTextCol = new LinearLayout(this);
        keepTextCol.setOrientation(LinearLayout.VERTICAL);
        keepTextCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView keepTitle = new TextView(this);
        keepTitle.setText("自动保持背屏常驻");
        keepTitle.setTextColor(Color.parseColor("#E2EEF9"));
        keepTitle.setTextSize(13.5f);
        keepTitle.setTypeface(Typeface.DEFAULT_BOLD);
        keepTextCol.addView(keepTitle);
        TextView keepSub = new TextView(this);
        keepSub.setText("锁屏、拍照或被其他画面切走后自动恢复背屏显示（推荐开启）");
        keepSub.setTextColor(Color.parseColor("#7D95AD"));
        keepSub.setTextSize(11.5f);
        keepTextCol.addView(keepSub);
        keepRow.addView(keepTextCol);

        autoKeepSwitch = new Switch(this);
        autoKeepSwitch.setChecked(isAutoKeepEnabled());
        autoKeepSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingSwitches) return;
            if (isPetRunning()) {
                if (checked) {
                    if (maybeExplainNotificationBeforeAction(false, true)) {
                        return;
                    }
                    enableAutoKeepWhileRunning();
                } else {
                    prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, false).apply();
                    toggleGuard(false, false);
                    showToast("已关闭自动保持背屏常驻，当前仅单次显示");
                    refreshAllUi();
                }
            } else {
                prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, checked).apply();
                showToast(checked ? "已开启自动保持背屏常驻，开启桌宠时自动生效" : "已关闭自动常驻，下次开启桌宠仅单次显示");
                refreshAllUi();
            }
        });
        keepRow.addView(autoKeepSwitch);
        advancedContentBox.addView(keepRow);

        // 2. Back face-down auto black screen eco switch
        LinearLayout ecoRow = new LinearLayout(this);
        ecoRow.setOrientation(LinearLayout.HORIZONTAL);
        ecoRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams erLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        erLp.topMargin = dp(12);
        ecoRow.setLayoutParams(erLp);

        LinearLayout ecoTextCol = new LinearLayout(this);
        ecoTextCol.setOrientation(LinearLayout.VERTICAL);
        ecoTextCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView ecoTitle = new TextView(this);
        ecoTitle.setText("背面贴桌自动黑屏省电");
        ecoTitle.setTextColor(Color.parseColor("#E2EEF9"));
        ecoTitle.setTextSize(13.5f);
        ecoTitle.setTypeface(Typeface.DEFAULT_BOLD);
        ecoTextCol.addView(ecoTitle);
        TextView ecoSub = new TextView(this);
        ecoSub.setText("正面朝上平放桌面 5 秒后背屏纯黑休眠，拿起或翻转立即亮回");
        ecoSub.setTextColor(Color.parseColor("#7D95AD"));
        ecoSub.setTextSize(11.5f);
        ecoTextCol.addView(ecoSub);
        ecoRow.addView(ecoTextCol);

        ecoFaceDownSwitch = new Switch(this);
        ecoFaceDownSwitch.setChecked(prefs.getBoolean(PREF_ECO_FACEDOWN, true));
        ecoFaceDownSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingSwitches) return;
            prefs.edit().putBoolean(PREF_ECO_FACEDOWN, checked).apply();
            RearPetActivity.setEcoFaceDownEnabled(checked);
            if (RearGuardService.isRunning) {
                Intent cfgIntent = new Intent(this, RearGuardService.class);
                cfgIntent.setAction(RearGuardService.ACTION_UPDATE_CONFIG);
                cfgIntent.putExtra("eco_facedown", checked);
                startService(cfgIntent);
            }
            showToast(checked ? "已开启背面贴桌自动黑屏省电" : "已关闭背面贴桌省电，背屏保持常亮");
        });
        ecoRow.addView(ecoFaceDownSwitch);
        advancedContentBox.addView(ecoRow);

        advancedContentBox.addView(makeDivider());

        // 3. Manual update check & version info + Shizuku reinstall entry
        versionInfoText = new TextView(this);
        versionInfoText.setTextColor(Color.parseColor("#9AB0C6"));
        versionInfoText.setTextSize(12f);
        LinearLayout.LayoutParams viLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        viLp.bottomMargin = dp(8);
        versionInfoText.setLayoutParams(viLp);
        advancedContentBox.addView(versionInfoText);

        LinearLayout maintRow = new LinearLayout(this);
        maintRow.setOrientation(LinearLayout.HORIZONTAL);

        manualCheckUpdateBtn = makeButton("检查新版本", Color.parseColor("#162336"),
                Color.parseColor("#92EDFF"), Color.parseColor("#2A4C6E"));
        manualCheckUpdateBtn.setTextSize(12.5f);
        LinearLayout.LayoutParams mcuLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        mcuLp.rightMargin = dp(8);
        manualCheckUpdateBtn.setLayoutParams(mcuLp);
        manualCheckUpdateBtn.setOnClickListener(v -> checkForUpdate(true));
        maintRow.addView(manualCheckUpdateBtn);

        reinstallShizukuBtn = makeButton("重装 Shizuku", Color.parseColor("#1A1C26"),
                Color.parseColor("#C7D8EA"), Color.parseColor("#2D3B50"));
        reinstallShizukuBtn.setTextSize(12.5f);
        reinstallShizukuBtn.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        reinstallShizukuBtn.setOnClickListener(v -> AppUpdater.startInstall(this, null));
        maintRow.addView(reinstallShizukuBtn);
        advancedContentBox.addView(maintRow);

        advancedContentBox.addView(makeDivider());

        // 4. Nested Diagnostics & Logs
        diagToggle = new TextView(this);
        diagToggle.setText("▸ 诊断信息与日志（遇到问题反馈时点此展开）");
        diagToggle.setTextColor(Color.parseColor("#7E95AD"));
        diagToggle.setTextSize(12f);
        diagToggle.setTypeface(Typeface.DEFAULT_BOLD);
        advancedContentBox.addView(diagToggle);

        diagContentBox = new LinearLayout(this);
        diagContentBox.setOrientation(LinearLayout.VERTICAL);
        diagContentBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dcLp.topMargin = dp(8);
        diagContentBox.setLayoutParams(dcLp);

        LinearLayout diagBtnRow = new LinearLayout(this);
        diagBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dbrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dbrLp.bottomMargin = dp(8);
        diagBtnRow.setLayoutParams(dbrLp);

        Button copyLogBtn = makeButton("复制诊断日志", Color.parseColor("#0D3B4C"),
                Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        copyLogBtn.setTextSize(12f);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        clLp.rightMargin = dp(6);
        copyLogBtn.setLayoutParams(clLp);
        copyLogBtn.setOnClickListener(v -> collectReport(false));
        diagBtnRow.addView(copyLogBtn);

        Button snapBtn = makeButton("采集屏幕状态", Color.parseColor("#182436"),
                Color.parseColor("#D5E3F0"), Color.parseColor("#2B4866"));
        snapBtn.setTextSize(12f);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        spLp.rightMargin = dp(6);
        snapBtn.setLayoutParams(spLp);
        snapBtn.setOnClickListener(v -> ShizukuBridge.collectDiagnostics(this, (ok, detail) -> showToast(detail)));
        diagBtnRow.addView(snapBtn);

        Button clearLogBtn = makeButton("清空", Color.parseColor("#1B1F2A"),
                Color.parseColor("#8FA3B8"), Color.parseColor("#2B3B52"));
        clearLogBtn.setTextSize(12f);
        clearLogBtn.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.6f));
        clearLogBtn.setOnClickListener(v -> {
            DiagLog.clear();
            showToast("诊断日志已清空");
        });
        diagBtnRow.addView(clearLogBtn);
        diagContentBox.addView(diagBtnRow);
        Button upload = makeButton("上传故障报告", Color.parseColor("#0D3B4C"),
                Color.parseColor("#8CF6FF"), Color.parseColor("#34E8FF"));
        upload.setOnClickListener(v -> collectReport(true));
        diagContentBox.addView(upload);

        diagLogView = new TextView(this);
        diagLogView.setText(diagnosticSummary());
        diagLogView.setTextColor(Color.parseColor("#9BC0D9"));
        diagLogView.setTextSize(13f);
        diagLogView.setTextIsSelectable(true);
        diagLogView.setBackground(roundedBg(Color.parseColor("#070A10"), Color.parseColor("#1E2C3E"), 10));
        diagLogView.setPadding(dp(10), dp(8), dp(10), dp(8));
        diagContentBox.addView(diagLogView);
        advancedContentBox.addView(diagContentBox);

        diagToggle.setOnClickListener(v -> {
            boolean show = diagContentBox.getVisibility() != View.VISIBLE;
            diagContentBox.setVisibility(show ? View.VISIBLE : View.GONE);
            diagToggle.setText((show ? "▾ " : "▸ ") + "诊断信息与日志（遇到问题反馈时点此展开）");
        });

        card.addView(advancedContentBox);
        advancedToggle.setOnClickListener(v -> {
            boolean show = advancedContentBox.getVisibility() != View.VISIBLE;
            advancedContentBox.setVisibility(show ? View.VISIBLE : View.GONE);
            advancedToggle.setText((show ? "▾ " : "▸ ") + "高级设置与更多（常驻开关 · 贴桌省电 · 更新 · 诊断）");
        });

        return card;
    }

    private void handleMoodSelect(int idx) {
        String key = MOOD_KEYS[idx];
        prefs.edit().putString("pet_mood", key).apply();
        boolean liveOnRear = RearPetActivity.hasRearInstance();
        RearPetActivity.pushMoodIfRunning(key);
        refreshMoodButtonsUi();
        if (liveOnRear) {
            showToast("已切换颜色：" + MOOD_FULL_NAMES[idx] + "（" + MOOD_DESCS[idx] + "）");
        } else if (isPetRunning()) {
            showToast("已保存配色：" + MOOD_FULL_NAMES[idx] + "，恢复背屏后自动生效");
        } else {
            showToast("已选中" + MOOD_FULL_NAMES[idx] + "，点击上方「开启背屏桌宠」即可生效");
        }
    }

    private void enableAutoKeepWhileRunning() {
        if (toggleGuard(true, true)) {
            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, true).apply();
        } else {
            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, false).apply();
        }
        refreshAllUi();
    }

    private boolean maybeExplainNotificationBeforeAction(boolean launchPetAfter, boolean startGuardAfter) {
        if (Build.VERSION.SDK_INT < 33 || hasNotificationPermission()) {
            return false;
        }
        if (prefs.getBoolean(PREF_NOTIF_PERM_ASKED, false)) {
            return false;
        }
        try {
            new AlertDialog.Builder(this)
                    .setTitle("开启通知，保持背屏稳定常驻")
                    .setMessage("允许通知后，桌宠才能在锁屏和后台稳定常驻；被相机或来电临时打断时，也能直接在通知栏点「立即拉回背屏」。")
                    .setPositiveButton("去允许", (d, w) -> {
                        prefs.edit().putBoolean(PREF_NOTIF_PERM_ASKED, true).apply();
                        pendingLaunchAfterNotifPerm = launchPetAfter;
                        pendingGuardAfterNotifPerm = startGuardAfter;
                        try {
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                        } catch (Throwable t) {
                            pendingLaunchAfterNotifPerm = false;
                            pendingGuardAfterNotifPerm = false;
                            if (launchPetAfter) executeProjectToRear(false);
                            else if (startGuardAfter) enableAutoKeepWhileRunning();
                        }
                    })
                    .setNegativeButton(launchPetAfter ? "暂不开启，直接投屏" : "跳过通知，仍开启常驻", (d, w) -> {
                        prefs.edit().putBoolean(PREF_NOTIF_PERM_ASKED, true).apply();
                        if (launchPetAfter) executeProjectToRear(false);
                        else if (startGuardAfter) enableAutoKeepWhileRunning();
                    })
                    .setOnCancelListener(d -> {
                        pendingLaunchAfterNotifPerm = false;
                        pendingGuardAfterNotifPerm = false;
                        if (startGuardAfter) {
                            prefs.edit().putBoolean(PREF_AUTO_KEEP_REAR, false).apply();
                            showToast("已取消开启自动保持背屏常驻");
                        }
                        refreshAllUi();
                    })
                    .show();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void handleStartPetClick() {
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先点击上方第 1 步「一键安装 Shizuku」");
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isBinderAlive()) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先打开 Shizuku 点击「启动」，显示正在运行后再开启桌宠");
            return;
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先点击上方第 2 步「一键授权 Shizuku」并选择始终允许");
            return;
        }
        if (isAutoKeepEnabled() && maybeExplainNotificationBeforeAction(true, false)) {
            return;
        }
        executeProjectToRear(false);
    }

    private void handleRepinNowClick() {
        if (projecting || repinning || stopping || ShizukuBridge.isProjectionInFlight()) return;
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先在上方安装并启动 Shizuku");
            refreshAllUi();
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            ShizukuBridge.requestBinderFromManager(this);
        }
        if (!ShizukuBridge.isBinderAlive()) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先打开 Shizuku 点击「启动」，显示正在运行后再恢复背屏");
            refreshAllUi();
            return;
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            if (rootScroll != null) rootScroll.smoothScrollTo(0, 0);
            showToast("请先在上方点击「一键授权 Shizuku」后再恢复背屏");
            refreshAllUi();
            return;
        }
        executeProjectToRear(true);
    }

    private void executeProjectToRear(boolean isManualRepin) {
        int did = ShizukuBridge.detectRearDisplayId(this);
        prefs.edit().putInt("display_id", did).apply();
        if (projecting || repinning || stopping || ShizukuBridge.isProjectionInFlight()) return;
        int request = projectionRequest + 1;
        if (!ShizukuBridge.launchOnRearDisplay(this, RearPetActivity.OFFLINE_URL, did, isManualRepin, (ok, detail) -> {
            projecting = false;
            repinning = false;
            if (stopping || request != projectionRequest || isDestroyed()) {
                if (!isDestroyed()) refreshAllUi();
                return;
            }
            if (ok) {
                lastLaunchOkAt = SystemClock.elapsedRealtime();
                petSessionActive = true;
                showToast(isManualRepin ? "已恢复到妙享背屏，翻到背面查看" : detail);
            } else {
                showToast(detail);
            }
            refreshAllUi();
        })) {
            showToast(did != 1 ? "未检测到小米妙享背屏，请确认系统设置中已开启背屏" : "正在开启背屏桌宠，请稍候");
            return;
        }
        projectionRequest = request;
        projecting = !isManualRepin;
        repinning = isManualRepin;
        refreshAllUi();
    }

    private void handleStopPetClick() {
        projectionRequest++;
        int currentStop = ++stopRequest;
        projecting = false;
        repinning = false;
        stopping = true;
        lastLaunchOkAt = 0L;
        petSessionActive = false;
        toggleGuard(false, false);
        refreshAllUi();
        ShizukuBridge.withdrawFromRearDisplay(this, (ok, detail) -> {
            if (currentStop != stopRequest) return;
            stopping = false;
            lastLaunchOkAt = 0L;
            petSessionActive = (!ok && RearPetActivity.hasRearInstance()) || RearGuardService.isRunning;
            syncPetSessionFromRuntime();
            if (!isDestroyed()) {
                refreshAllUi();
                showToast(detail);
            }
        });
    }

    private boolean toggleGuard(boolean enable, boolean toastOnResult) {
        Intent svc = new Intent(this, RearGuardService.class);
        if (enable) {
            if (!ShizukuBridge.isPermissionGranted()) {
                guardStartPending = false;
                refreshAllUi();
                if (toastOnResult) showToast("请先完成 Shizuku 授权再开启自动常驻");
                return false;
            }
            int did = ShizukuBridge.detectRearDisplayId(this);
            if (did != 1) {
                guardStartPending = false;
                refreshAllUi();
                if (toastOnResult) showToast("未检测到小米妙享背屏");
                return false;
            }
            prefs.edit().putInt("display_id", did).apply();
            svc.setAction(RearGuardService.ACTION_START);
            svc.putExtra("display_id", did);
            svc.putExtra("eco_facedown", prefs.getBoolean(PREF_ECO_FACEDOWN, true));
            try {
                startForegroundService(svc);
                guardStartPending = true;
                if (toastOnResult) showToast("已开启自动保持背屏常驻");
                refreshAllUi();
                return true;
            } catch (RuntimeException e) {
                guardStartPending = false;
                DiagLog.log("App", "startForegroundService failed: " + e);
                if (toastOnResult) showToast("暂时无法开启自动常驻，请重试");
                refreshAllUi();
                return false;
            }
        } else {
            guardStartPending = false;
            stopService(svc);
            if (toastOnResult) showToast("已关闭自动保持背屏常驻");
            refreshAllUi();
            return true;
        }
    }

    private void handleShizukuAuthorize() {
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            AppUpdater.startInstall(this, null);
            return;
        }
        if (!ShizukuBridge.isBinderAlive()) {
            boolean pulled = ShizukuBridge.requestBinderFromManager(this);
            if (!pulled) {
                openShizukuManager();
                return;
            }
        }
        if (!ShizukuBridge.isPermissionGranted()) {
            String res = ShizukuBridge.requestPermission(this);
            if ("granted".equals(res)) {
                showToast("Shizuku 授权成功，现在可以开启背屏桌宠了！");
            } else if ("requested".equals(res)) {
                showToast("请在弹出的授权框中点击「始终允许」");
            } else {
                showToast(res);
            }
        }
        refreshAllUi();
    }

    private void handleHealthShizukuClick() {
        if (!ShizukuBridge.isShizukuInstalled(this)) {
            AppUpdater.startInstall(this, null);
        } else if (!ShizukuBridge.isBinderAlive()) {
            openShizukuManager();
        } else if (!ShizukuBridge.isPermissionGranted()) {
            handleShizukuAuthorize();
        } else {
            showToast("Shizuku 已运行并授权正常");
        }
    }

    private void handleHealthNotifClick() {
        if (hasNotificationPermission()) {
            showToast("通知权限已开启");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
                && !prefs.getBoolean(PREF_NOTIF_PERM_ASKED, false)) {
            try {
                new AlertDialog.Builder(this)
                        .setTitle("开启常驻通知权限")
                        .setMessage("用于保持背屏桌宠在后台常驻不被系统清理，并在背屏暂停时提供通知栏「立即拉回背屏」快捷按钮。")
                        .setPositiveButton("允许通知", (d, w) -> {
                            prefs.edit().putBoolean(PREF_NOTIF_PERM_ASKED, true).apply();
                            pendingLaunchAfterNotifPerm = false;
                            pendingGuardAfterNotifPerm = false;
                            try {
                                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                            } catch (Throwable t) {
                                openNotificationSettings();
                            }
                        })
                        .setNegativeButton("去系统设置", (d, w) -> {
                            prefs.edit().putBoolean(PREF_NOTIF_PERM_ASKED, true).apply();
                            openNotificationSettings();
                        })
                        .show();
                return;
            } catch (Throwable ignored) {}
        }
        openNotificationSettings();
    }

    private void openAppDetailsSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException | SecurityException ignored) {
                showToast("无法打开系统设置，请手动前往手机设置操作");
            }
        }
    }

    private void openDeveloperOptions() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            startActivity(intent);
            showToast("请打开：USB 调试、无线调试、USB 调试（安全设置）");
        } catch (ActivityNotFoundException | SecurityException e) {
            openAppDetailsSettings();
            showToast("请前往手机「设置 → 更多设置 → 开发者选项」开启无线调试");
        }
    }

    private void openNotificationSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra("app_package", getPackageName())
                    .putExtra("app_uid", getApplicationInfo().uid);
            startActivity(intent);
            showToast("请打开「允许通知」开关");
        } catch (ActivityNotFoundException | SecurityException e) {
            openAppDetailsSettings();
            showToast("请在应用详情页打开「通知管理」并允许通知");
        }
    }

    private void openBatteryUnrestrictedSettings() {
        showToast("在省电策略里选「无限制」，顺手把 Shizuku 也设为无限制");
        try {
            Intent miuiBattery = new Intent("miui.intent.action.HIDDEN_APPS_CONFIG_ACTIVITY");
            miuiBattery.setClassName("com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity");
            miuiBattery.putExtra("package_name", getPackageName());
            miuiBattery.putExtra("package_label", getString(R.string.app_name));
            startActivity(miuiBattery);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) {}
        openAppDetailsSettings();
    }

    private void openXiaomiAutoStartSettings() {
        showToast("请开启「自启动」与「后台弹出界面」权限");
        Intent[] candidates = new Intent[]{
                new Intent("miui.intent.action.APP_PERM_EDITOR")
                        .putExtra("extra_pkgname", getPackageName()),
                new Intent().setClassName("com.miui.securitycenter",
                        "com.miui.permcenter.permissions.PermissionsEditorActivity")
                        .putExtra("extra_pkgname", getPackageName()),
                new Intent("miui.intent.action.OP_AUTO_START")
                        .addCategory(Intent.CATEGORY_DEFAULT),
                new Intent().setClassName("com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity")
        };
        for (Intent candidate : candidates) {
            try {
                startActivity(candidate);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {}
        }
        openAppDetailsSettings();
    }

    private void openShizukuManager() {
        Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (launch != null) {
            try {
                startActivity(launch);
                showToast("请在 Shizuku 确认顶部显示「正在运行」并允许本应用授权");
            } catch (ActivityNotFoundException | SecurityException e) {
                openAppDetailsSettings();
            }
        } else {
            AppUpdater.startInstall(this, null);
        }
    }

    private void checkForUpdate(boolean manual) {
        if (manual) showToast("正在检查新版本…");
        AppUpdater.checkUpdateAsync(this, manual, info -> {
            if (isDestroyed()) return;
            if (!info.error.isEmpty()) {
                if (manual) showToast("检查更新失败：" + info.error);
                return;
            }
            if (info.hasUpdate && (pendingUpdate == null || info.remoteVersionCode >= pendingUpdate.remoteVersionCode)) {
                pendingUpdate = info;
                refreshUpdateBannerUi();
            } else if (!info.hasUpdate && manual) {
                pendingUpdate = null;
                refreshUpdateBannerUi();
            }
            if (manual) {
                showToast(info.hasUpdate ? "发现新版本 v" + info.remoteVersionName + "，点击顶部横幅立即更新"
                        : "当前 v" + info.localVersionName + " 已是最新版本");
            }
        });
    }

    private void startPendingUpdate() {
        if (pendingUpdate == null) checkForUpdate(true);
        else AppUpdater.startInstall(this, pendingUpdate);
    }

    void renderInstallStatus(boolean busy, boolean shizuku, String status) {
        installBusy = busy;
        installingShizuku = busy && shizuku;
        activeInstallStatus = status == null ? "" : status;
        refreshAllUi();
    }

    void showInstallMessage(String text) {
        showToast(text);
    }

    private String diagnosticSummary() {
        String auth = ShizukuBridge.isPermissionGranted() ? "已授权" : ShizukuBridge.isBinderAlive() ? "待授权" : "未连接";
        return "Shizuku：" + auth + "\n背屏桌宠：" + (RearPetActivity.isVisible ? "正在显示" : "未显示")
                + "\n自动常驻：" + (RearGuardService.isRunning ? "运行中" : "未开启");
    }

    private boolean diagBusy;

    private void copyReport(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("背屏诊断", text));
            showToast("已复制到剪贴板");
        } catch (Exception e) { showToast("复制失败，请检查剪贴板权限"); }
    }

    private void collectReport(boolean upload) {
        if (diagBusy) { showToast("正在处理诊断报告"); return; }
        diagBusy = true;
        showToast("正在采集背屏状态…");
        ShizukuBridge.collectDiagnostics(this, (ok, detail) -> {
            diagBusy = false;
            if (isFinishing() || isDestroyed()) return;
            try {
                org.json.JSONObject report = DiagLog.buildStructuredJson(this, "");
                if (!upload) { copyReport(DiagLog.buildLocalReport(report)); return; }
                String endpoint = DiagUploader.endpoint(prefs);
                if (endpoint.isEmpty()) { fallback(report, "云端地址尚未配置"); return; }
                android.widget.EditText note = new android.widget.EditText(this);
                note.setSingleLine();
                note.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(180)});
                note.setHint("选填，例如手动锁屏后背屏退回桌面");
                new android.app.AlertDialog.Builder(this).setTitle("确认故障报告")
                        .setMessage(Build.MODEL + " / Android " + Build.VERSION.RELEASE + " / v"
                                + AppUpdater.getLocalVersionName(this) + "\n"
                                + report.getJSONArray("events").length() + " 条事件，含守护状态、任务包名与窗口信息。"
                                + (ok ? "" : "\n系统快照采集不完整。")
                                + "\n已遮蔽 IP、网址和密钥字段。请勿填写个人信息。报告保存 7 天。"
                                + "\n上传至 " + new java.net.URL(endpoint).getHost())
                        .setView(note).setNegativeButton("取消", null)
                        .setPositiveButton("确认上传", (dialog, which) -> sendReport(report, endpoint, note.getText().toString()))
                        .show();
            } catch (Exception e) { showToast("生成预览失败，请检查上传地址或复制诊断日志"); }
        });
    }

    private void fallback(org.json.JSONObject report, String reason) {
        new android.app.AlertDialog.Builder(this).setTitle("未能上传报告").setMessage(reason)
                .setNegativeButton("取消", null)
                .setPositiveButton("改用复制完整诊断文本", (d, w) -> copyReport(DiagLog.buildLocalReport(report))).show();
    }

    private void sendReport(org.json.JSONObject report, String endpoint, String note) {
        diagBusy = true;
        new Thread(() -> {
            try {
                report.put("user_note", DiagLog.redact(note));
                String code = DiagUploader.upload(endpoint, report);
                runOnUiThread(() -> {
                    diagBusy = false;
                    if (isFinishing() || isDestroyed()) return;
                    TextView label = new TextView(this);
                    label.setGravity(android.view.Gravity.CENTER);
                    label.setTextSize(30);
                    label.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    label.setText(code);
                    String share = "背屏诊断码：" + code + "（v" + AppUpdater.getLocalVersionName(this)
                            + " / " + Build.MODEL + " / A" + Build.VERSION.RELEASE + "）";
                    new android.app.AlertDialog.Builder(this).setTitle("上传成功，诊断码有效期 7 天").setView(label)
                            .setPositiveButton("复制短码发群里", (d, w) -> copyReport(share))
                            .setNegativeButton("关闭", null).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    diagBusy = false;
                    if (!isFinishing() && !isDestroyed()) fallback(report,
                            e.getClass() == java.io.IOException.class ? e.getMessage() : "连接失败，请检查网络或稍后重试");
                });
            }
        }, "DiagUpload").start();
    }

    private void refreshAllUi() {
        refreshUpdateBannerUi();
        refreshWizardAndCapsuleUi();
        refreshHealthPanelUi();
        refreshMainControlUi();
        refreshMoodButtonsUi();
        refreshAdvancedUi();
    }

    private void refreshUpdateBannerUi() {
        if (updateBannerBtn == null) return;
        boolean updatingApp = installBusy && !installingShizuku;
        if (updatingApp) {
            updateBannerBtn.setVisibility(View.VISIBLE);
            updateBannerBtn.setEnabled(false);
            updateBannerBtn.setText(activeInstallStatus.isEmpty() ? "正在准备更新…" : activeInstallStatus);
        } else if (pendingUpdate != null) {
            updateBannerBtn.setVisibility(View.VISIBLE);
            updateBannerBtn.setEnabled(!installBusy);
            updateBannerBtn.setText("✨ 发现新版本 v" + pendingUpdate.remoteVersionName + " · 立即更新");
        } else {
            updateBannerBtn.setVisibility(View.GONE);
            updateBannerBtn.setEnabled(true);
        }
    }

    private boolean isShowingWizard() {
        boolean ready = ShizukuBridge.isShizukuInstalled(this)
                && ShizukuBridge.isBinderAlive()
                && ShizukuBridge.isPermissionGranted();
        if (isPetRunning()) return false;
        return !ready || justAuthorizedInWizard;
    }

    private void refreshWizardAndCapsuleUi() {
        if (wizardCard == null || statusCapsuleRow == null) return;
        boolean installed = ShizukuBridge.isShizukuInstalled(this);
        boolean alive = ShizukuBridge.isBinderAlive();
        boolean granted = ShizukuBridge.isPermissionGranted();
        boolean ready = installed && alive && granted;
        if (isPetRunning()) {
            justAuthorizedInWizard = false;
        }
        boolean showWizard = !ready || justAuthorizedInWizard;

        if (!showWizard) {
            wizardCard.setVisibility(View.GONE);
            statusCapsuleRow.setVisibility(View.VISIBLE);

            boolean notifOk = hasNotificationPermission();
            boolean batteryOk = isIgnoringBatteryOptimizations();
            int pendingChecks = (notifOk ? 0 : 1) + (batteryOk ? 0 : 1);
            if (pendingChecks == 0) {
                statusCapsuleRow.setBackground(roundedBg(
                        Color.parseColor("#0D241C"), Color.parseColor("#277554"), 999));
                capsuleStatusText.setText("✓ 背屏已就绪 · 防掉线体检");
                capsuleStatusText.setTextColor(Color.parseColor("#7CFFBE"));
                capsuleActionText.setTextColor(Color.parseColor("#8AD8C0"));
            } else {
                statusCapsuleRow.setBackground(roundedBg(
                        Color.parseColor("#181A12"), Color.parseColor("#6A5822"), 999));
                capsuleStatusText.setText("✓ 背屏已就绪  ● 防掉线体检（" + pendingChecks + " 项待优化）");
                capsuleStatusText.setTextColor(Color.parseColor("#FFE299"));
                capsuleActionText.setTextColor(Color.parseColor("#FFD166"));
            }
            capsuleActionText.setText(healthPanelExpanded ? "收起 ▴" : "查看 ▾");
            return;
        }

        // Show 3-Step Wizard at top
        statusCapsuleRow.setVisibility(View.GONE);
        wizardCard.setVisibility(View.VISIBLE);
        wizCollapseBtn.setVisibility(ready ? View.VISIBLE : View.GONE);

        // Step 1
        if (!installed) {
            step1Box.setBackground(roundedBg(Color.parseColor("#181610"), Color.parseColor("#7A5C1B"), 12));
            step1Title.setText("第 1 步 · 安装并启动 Shizuku");
            step1Title.setTextColor(Color.parseColor("#FFF2CC"));
            step1Badge.setText("待安装");
            step1Badge.setTextColor(Color.parseColor("#FFD166"));
            step1Body.setVisibility(View.VISIBLE);
            step1Desc.setText("背屏投送需要借助免 Root 工具 Shizuku，点击下方即可在应用内高速直装（自动校验官方证书）。");
            wizardInstallShizukuBtn.setVisibility(View.VISIBLE);
            wizardInstallShizukuBtn.setEnabled(!installBusy);
            wizardInstallShizukuBtn.setText(installingShizuku && !activeInstallStatus.isEmpty()
                    ? activeInstallStatus : "一键安装 Shizuku");
            step1StartRow.setVisibility(View.GONE);
        } else if (!alive) {
            step1Box.setBackground(roundedBg(Color.parseColor("#181610"), Color.parseColor("#7A5C1B"), 12));
            step1Title.setText("第 1 步 · 安装并启动 Shizuku");
            step1Title.setTextColor(Color.parseColor("#FFF2CC"));
            step1Badge.setText("待启动");
            step1Badge.setTextColor(Color.parseColor("#FFB830"));
            step1Body.setVisibility(View.VISIBLE);
            step1Desc.setText("Shizuku 已安装，请打开 Shizuku 完成无线调试配对并点击「启动」。");
            wizardInstallShizukuBtn.setVisibility(View.GONE);
            step1StartRow.setVisibility(View.VISIBLE);
        } else {
            step1Box.setBackground(roundedBg(Color.parseColor("#0C2019"), Color.parseColor("#216147"), 12));
            step1Title.setText("✓ 第 1 步 · Shizuku 已启动");
            step1Title.setTextColor(Color.parseColor("#7CFFBE"));
            step1Badge.setText("已完成");
            step1Badge.setTextColor(Color.parseColor("#38F59A"));
            step1Body.setVisibility(View.GONE);
        }

        // Step 2
        if (!installed || !alive) {
            step2Box.setBackground(roundedBg(Color.parseColor("#0D131D"), Color.parseColor("#1D283A"), 12));
            step2Title.setText("第 2 步 · 授权并开启防掉线");
            step2Title.setTextColor(Color.parseColor("#7E95AD"));
            step2Badge.setText("待完成");
            step2Badge.setTextColor(Color.parseColor("#5C748C"));
            step2Body.setVisibility(View.GONE);
        } else if (!granted) {
            step2Box.setBackground(roundedBg(Color.parseColor("#0E1D2A"), Color.parseColor("#34E8FF"), 12));
            step2Title.setText("第 2 步 · 授权并开启防掉线");
            step2Title.setTextColor(Color.parseColor("#EAF8FF"));
            step2Badge.setText("当前步骤");
            step2Badge.setTextColor(Color.parseColor("#7AF4FF"));
            step2Body.setVisibility(View.VISIBLE);
            step2Desc.setText("点击下方按钮并在弹窗中选「始终允许」；授权后可顺手检查防掉线设置。");
            wizardAuthShizukuBtn.setVisibility(View.VISIBLE);
            step2PendingSubRow.setVisibility(View.VISIBLE);
            step2PostGrantHealthBtn.setVisibility(View.GONE);
            wizardHealthToggleBtn.setText(healthPanelExpanded ? "收起体检 ▴" : "防掉线体检 ▾");
        } else {
            step2Box.setBackground(roundedBg(Color.parseColor("#0C2019"), Color.parseColor("#216147"), 12));
            step2Title.setText("✓ 第 2 步 · Shizuku 已授权");
            step2Title.setTextColor(Color.parseColor("#7CFFBE"));
            step2Badge.setText("已完成");
            step2Badge.setTextColor(Color.parseColor("#38F59A"));
            step2Body.setVisibility(View.VISIBLE);
            step2Desc.setText("授权已就绪！建议顺手检查省电无限制与通知权限，防止锁屏后背屏掉线。");
            wizardAuthShizukuBtn.setVisibility(View.GONE);
            step2PendingSubRow.setVisibility(View.GONE);
            step2PostGrantHealthBtn.setVisibility(View.VISIBLE);
            step2PostGrantHealthBtn.setText(healthPanelExpanded ? "收起防掉线体检 ▴" : "一键检查防掉线设置 ▾");
        }

        // Step 3
        if (!ready) {
            step3Box.setBackground(roundedBg(Color.parseColor("#0D131D"), Color.parseColor("#1D283A"), 12));
            step3Title.setText("第 3 步 · 开启背屏桌宠");
            step3Title.setTextColor(Color.parseColor("#7E95AD"));
            step3Badge.setText("前两步完成后可用");
            step3Badge.setTextColor(Color.parseColor("#5C748C"));
            wizardStartPetBtn.setVisibility(View.GONE);
        } else {
            step3Box.setBackground(roundedBg(Color.parseColor("#0E1D2A"), Color.parseColor("#34E8FF"), 12));
            step3Title.setText("第 3 步 · 开启背屏桌宠");
            step3Title.setTextColor(Color.parseColor("#EAF8FF"));
            step3Badge.setText("已就绪");
            step3Badge.setTextColor(Color.parseColor("#7AF4FF"));
            wizardStartPetBtn.setVisibility(View.VISIBLE);
            wizardStartPetBtn.setEnabled(!projecting && !ShizukuBridge.isProjectionInFlight());
            wizardStartPetBtn.setText(projecting ? "正在开启背屏桌宠…" : "开启背屏桌宠");
        }
    }

    private void refreshHealthPanelUi() {
        if (healthPanel == null) return;
        healthPanel.setVisibility(healthPanelExpanded ? View.VISIBLE : View.GONE);

        boolean installed = ShizukuBridge.isShizukuInstalled(this);
        boolean alive = ShizukuBridge.isBinderAlive();
        boolean granted = ShizukuBridge.isPermissionGranted();
        boolean shzOk = installed && alive && granted;
        healthShizukuDot.setTextColor(Color.parseColor(shzOk ? "#38F59A" : "#FF5C72"));
        healthShizukuStatus.setTextColor(Color.parseColor(shzOk ? "#7CFFBE" : "#FF8C9A"));
        if (shzOk) {
            healthShizukuStatus.setText("✓ 已授权");
        } else if (!installed) {
            healthShizukuStatus.setText("一键安装 ▸");
        } else if (!alive) {
            healthShizukuStatus.setText("去启动 ▸");
        } else {
            healthShizukuStatus.setText("去授权 ▸");
        }

        boolean notifOk = hasNotificationPermission();
        healthNotifDot.setTextColor(Color.parseColor(notifOk ? "#38F59A" : "#FF5C72"));
        healthNotifStatus.setTextColor(Color.parseColor(notifOk ? "#7CFFBE" : "#FF8C9A"));
        healthNotifStatus.setText(notifOk ? "✓ 已开启" : "去开启 ▸");

        boolean batteryOk = isIgnoringBatteryOptimizations();
        healthBatteryDot.setTextColor(Color.parseColor(batteryOk ? "#38F59A" : "#FF5C72"));
        healthBatteryStatus.setTextColor(Color.parseColor(batteryOk ? "#7CFFBE" : "#FF8C9A"));
        healthBatteryStatus.setText(batteryOk ? "✓ 无限制" : "去设置 ▸");

        healthAutoStartStatus.setTextColor(Color.parseColor("#8CF6FF"));
        healthAutoStartStatus.setText("去检查 ▸");
    }

    private void refreshMainControlUi() {
        if (mainControlCard == null) return;
        if (justAuthorizedInWizard && !isPetRunning()) {
            // Avoid rendering two "开启背屏桌宠" buttons while Step 3 inside the Wizard is actively highlighted
            mainControlCard.setVisibility(View.GONE);
            return;
        }
        mainControlCard.setVisibility(View.VISIBLE);
        boolean ready = ShizukuBridge.isShizukuInstalled(this)
                && ShizukuBridge.isBinderAlive()
                && ShizukuBridge.isPermissionGranted();
        boolean running = isPetRunning();

        if (stopping) {
            mainControlCard.setBackground(roundedBg(Color.parseColor("#111722"), Color.parseColor("#2B3B52"), 16));
            petRunStateTitle.setText("正在停止背屏桌宠…");
            petRunStateTitle.setTextColor(Color.parseColor("#C7D8EA"));
            petRunStateSub.setText("正在关闭背屏画面与后台常驻服务");
            startPetBtn.setVisibility(View.GONE);
            runningActionsRow.setVisibility(View.VISIBLE);
            stopPetBtn.setEnabled(false);
            stopPetBtn.setText("正在停止…");
            repinPetBtn.setEnabled(false);
            return;
        }

        if (running) {
            boolean freshLaunchGrace = lastLaunchOkAt > 0L
                    && (SystemClock.elapsedRealtime() - lastLaunchOkAt) < 1500L;
            boolean shzBlocked = (RearGuardService.isRunning && RearGuardService.isShizukuIssue()) || !ready;
            boolean pausedOrMissing = !freshLaunchGrace && (RearGuardService.isPausedOrTaskMissing()
                    || !RearPetActivity.hasRearInstance());

            if (shzBlocked) {
                mainControlCard.setBackground(roundedBg(Color.parseColor("#1A1710"), Color.parseColor("#7A5C1B"), 16));
                petRunStateTitle.setText("● 背屏桌宠已暂停 · 等待 Shizuku 就绪");
                petRunStateTitle.setTextColor(Color.parseColor("#FFD166"));
                petRunStateSub.setText("请先在上方启动并授权 Shizuku，完成后点击「一键恢复背屏」");
            } else if (pausedOrMissing) {
                mainControlCard.setBackground(roundedBg(Color.parseColor("#131C28"), Color.parseColor("#34E8FF"), 16));
                petRunStateTitle.setText("● 背屏桌宠已暂停 · 等待恢复显示");
                petRunStateTitle.setTextColor(Color.parseColor("#FFE299"));
                petRunStateSub.setText("背屏画面已被收起或临时打断，点击「一键恢复背屏」即可重新显示");
            } else {
                mainControlCard.setBackground(roundedBg(Color.parseColor("#0E1D24"), Color.parseColor("#266B62"), 16));
                if (RearGuardService.isRunning || guardStartPending) {
                    petRunStateTitle.setText("● 背屏桌宠运行中 · 自动常驻已开启");
                    petRunStateTitle.setTextColor(Color.parseColor("#7CFFBE"));
                    petRunStateSub.setText("锁屏或切走后会自动恢复背屏显示；若被临时遮挡可点右侧立即拉回");
                } else {
                    petRunStateTitle.setText("● 背屏桌宠运行中 · 单次显示");
                    petRunStateTitle.setTextColor(Color.parseColor("#7AF4FF"));
                    petRunStateSub.setText("已投送到背屏（当前未开自动常驻，可在底部高级设置中开启）");
                }
            }
            startPetBtn.setVisibility(View.GONE);
            runningActionsRow.setVisibility(View.VISIBLE);
            stopPetBtn.setEnabled(!repinning);
            stopPetBtn.setText("停止背屏桌宠");
            repinPetBtn.setEnabled(!repinning && !projecting && !ShizukuBridge.isProjectionInFlight());
            if (shzBlocked || pausedOrMissing) {
                repinPetBtn.setText(repinning ? "正在恢复…" : "一键恢复背屏");
                repinPetBtn.setBackground(roundedBg(Color.parseColor("#0D3B4C"), Color.parseColor("#34E8FF"), 12));
                repinPetBtn.setTextColor(Color.parseColor("#7AF4FF"));
            } else {
                repinPetBtn.setText(repinning ? "正在拉回…" : "立即拉回背屏");
                repinPetBtn.setBackground(roundedBg(Color.parseColor("#112838"), Color.parseColor("#2E6F8E"), 12));
                repinPetBtn.setTextColor(Color.parseColor("#8CF6FF"));
            }
        } else {
            mainControlCard.setBackground(roundedBg(Color.parseColor("#111722"),
                    Color.parseColor(ready ? "#2A5875" : "#243044"), 16));
            petRunStateTitle.setText(projecting ? "● 正在开启背屏桌宠…" : "○ 背屏桌宠未运行");
            petRunStateTitle.setTextColor(Color.parseColor(projecting ? "#7AF4FF" : "#DCEBFA"));
            if (!ready) {
                petRunStateSub.setText("请先完成上方「3 步快速开通」，即可一键投送到小米妙享背屏");
            } else if (isAutoKeepEnabled()) {
                petRunStateSub.setText("点击下方主按钮一键投送到背屏，并自动保持锁屏与后台常驻");
            } else {
                petRunStateSub.setText("点击下方主按钮单次投送到背屏（已在高级设置关闭自动常驻）");
            }
            runningActionsRow.setVisibility(View.GONE);
            startPetBtn.setVisibility(View.VISIBLE);
            startPetBtn.setEnabled(!projecting && !ShizukuBridge.isProjectionInFlight());
            startPetBtn.setText(projecting ? "正在开启背屏桌宠…" : "开启背屏桌宠");
            if (ready) {
                startPetBtn.setBackground(roundedBg(Color.parseColor("#0D3B4C"), Color.parseColor("#34E8FF"), 12));
                startPetBtn.setTextColor(Color.parseColor("#7AF4FF"));
            } else {
                startPetBtn.setBackground(roundedBg(Color.parseColor("#151F2E"), Color.parseColor("#2B3D54"), 12));
                startPetBtn.setTextColor(Color.parseColor("#8CA4BC"));
            }
        }
    }

    private void refreshMoodButtonsUi() {
        String activeMood = prefs.getString("pet_mood", "idle");
        int activeIdx = 0;
        for (int i = 0; i < MOOD_KEYS.length; i++) {
            if (MOOD_KEYS[i].equals(activeMood)) activeIdx = i;
            Button b = moodButtons[i];
            if (b == null) continue;
            boolean active = MOOD_KEYS[i].equals(activeMood);
            int bg = Color.parseColor(active ? MOOD_BG_ON[i] : "#111722");
            int bd = Color.parseColor(active ? MOOD_ACCENTS[i] : "#243044");
            int fg = Color.parseColor(active ? "#FFFFFF" : MOOD_ACCENTS[i]);
            b.setBackground(roundedBg(bg, bd, 10));
            b.setTextColor(fg);
        }
        if (currentMoodText != null) {
            if (RearPetActivity.hasRearInstance()) {
                currentMoodText.setText("当前显示：" + MOOD_FULL_NAMES[activeIdx] + "（" + MOOD_DESCS[activeIdx] + "） · 点击实时切换");
            } else if (isPetRunning()) {
                currentMoodText.setText("已保存配色：" + MOOD_FULL_NAMES[activeIdx] + "（" + MOOD_DESCS[activeIdx] + "） · 恢复背屏后自动生效");
            } else {
                currentMoodText.setText("已选颜色：" + MOOD_FULL_NAMES[activeIdx] + "（" + MOOD_DESCS[activeIdx] + "） · 开启背屏桌宠后生效");
            }
            currentMoodText.setTextColor(Color.parseColor(MOOD_ACCENTS[activeIdx]));
        }
    }

    private void refreshAdvancedUi() {
        syncingSwitches = true;
        if (autoKeepSwitch != null) {
            boolean guardActive = RearGuardService.isRunning || guardStartPending;
            boolean switchOn = isPetRunning() ? guardActive : isAutoKeepEnabled();
            autoKeepSwitch.setChecked(switchOn);
        }
        if (ecoFaceDownSwitch != null) {
            ecoFaceDownSwitch.setChecked(prefs.getBoolean(PREF_ECO_FACEDOWN, true));
        }
        syncingSwitches = false;

        if (versionInfoText != null) {
            String ver = AppUpdater.getLocalVersionName(this);
            String upd = pendingUpdate != null ? (" · 发现新版本 v" + pendingUpdate.remoteVersionName) : "";
            versionInfoText.setText("当前版本：v" + ver + upd);
        }
        if (reinstallShizukuBtn != null) {
            boolean installed = ShizukuBridge.isShizukuInstalled(this);
            reinstallShizukuBtn.setEnabled(!installBusy);
            if (installingShizuku && !activeInstallStatus.isEmpty()) {
                reinstallShizukuBtn.setText(activeInstallStatus);
            } else {
                reinstallShizukuBtn.setText(installed ? "重装 Shizuku" : "一键安装 Shizuku");
            }
        }
        if (manualCheckUpdateBtn != null) {
            manualCheckUpdateBtn.setEnabled(!installBusy);
        }
    }
}
