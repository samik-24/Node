package com.drop.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/** Restores the user's explicitly enabled Drop background-discovery preference after boot. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;

        SharedPreferences preferences = context.getSharedPreferences(DropService.PREFS, Context.MODE_PRIVATE);
        if (!preferences.getBoolean(DropService.PREF_AUTO_START, false)) return;

        Intent start = new Intent(context, DropService.class).setAction(DropService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(start);
            else context.startService(start);
        } catch (RuntimeException ignored) {
            // Android/manufacturer background policies may block auto-start. The user can reopen Drop.
        }
    }
}
