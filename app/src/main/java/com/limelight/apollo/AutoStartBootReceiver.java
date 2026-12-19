package com.limelight.apollo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Opens the app and starts the auto-start stream after the device boots,
 * when "Open when the device starts" is on. See {@link AutoStart}.
 */
public class AutoStartBootReceiver extends BroadcastReceiver {
    // Fast-boot variants sent by some vendors instead of BOOT_COMPLETED
    private static final String QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || QUICKBOOT_POWERON.equals(action)
                || HTC_QUICKBOOT_POWERON.equals(action)) {
            AutoStart.startAfterBoot(context);
        }
    }
}
