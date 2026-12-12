package com.mirearpet.offline;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

public class UpdateInstallReceiver extends BroadcastReceiver {
    public static final String ACTION_INSTALL_RESULT = "com.mirearpet.offline.INSTALL_UPDATE_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_INSTALL_RESULT.equals(intent.getAction())) return;
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        AppUpdater.onInstallStatus(context, id, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                intent.getParcelableExtra(Intent.EXTRA_INTENT), intent.getBooleanExtra("shizuku_install", false));
    }
}
