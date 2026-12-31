package me.hyunseob.droidpod;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Brings the bridge back after a reboot or an app update, and auto-restarts UI after self-update. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            Log.i("DroidDive", "BootReceiver: " + action);
            BridgeService.ensureStarted(context);
        } else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            Log.i("DroidDive", "BootReceiver: MY_PACKAGE_REPLACED");
            BridgeService.ensureStarted(context);
            Updater.onPackageReplaced(context);
        }
    }
}
