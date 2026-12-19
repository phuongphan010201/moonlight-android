package com.limelight.apollo;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.preference.PreferenceManager;

import com.limelight.AppView;
import com.limelight.Game;
import com.limelight.LimeLog;
import com.limelight.PcView;
import com.limelight.R;
import com.limelight.ShortcutTrampoline;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;

/**
 * Kiosk-style auto start for tablets and TV boxes used as stream receivers.
 *
 * The user picks one host app (long-press it in the app list). Then, depending on
 * the two settings:
 *  - opening the app from the launcher starts that stream right away, and/or
 *  - after the device boots, the app opens by itself and starts the stream.
 *
 * Both paths go through {@link ShortcutTrampoline} with {@link #EXTRA_WAIT_FOR_HOST},
 * which waits for the PC to come online (Wi-Fi still connecting, PC still booting)
 * instead of failing. Pressing Back while it waits cancels.
 *
 * These are device settings, stored in the default preferences, not per profile.
 */
public final class AutoStart {
    public static final String PREF_ON_LAUNCH = "checkbox_autostart_on_launch";
    public static final String PREF_ON_BOOT = "checkbox_autostart_on_boot";
    /** Key of the read-only "auto-start app" entry in the settings screen. */
    public static final String PREF_TARGET = "autostart_target";
    public static final String PREF_CATEGORY = "category_autostart";

    /** Set on the PcView intent by the boot receiver. */
    public static final String EXTRA_FROM_BOOT = "com.limelight.apollo.AUTOSTART_FROM_BOOT";
    /** Tells ShortcutTrampoline to wait for an offline host instead of failing. */
    public static final String EXTRA_WAIT_FOR_HOST = "com.limelight.apollo.WAIT_FOR_HOST";

    private static final String KEY_HOST_UUID = "autostart_host_uuid";
    private static final String KEY_HOST_NAME = "autostart_host_name";
    private static final String KEY_APP_NAME = "autostart_app_name";
    private static final String KEY_APP_UUID = "autostart_app_uuid";
    private static final String KEY_APP_ID = "autostart_app_id";
    private static final String KEY_APP_HDR = "autostart_app_hdr";

    private static final String CHANNEL_ID = "autostart";
    private static final int NOTIFICATION_ID = 0x4153; // "AS"

    /** The host app chosen for auto start. */
    public static final class Target {
        public final String hostUuid;
        public final String hostName;
        public final String appName;
        public final String appUuid; // may be null for hosts without app UUIDs
        public final int appId;
        public final boolean hdr;

        Target(String hostUuid, String hostName, String appName, String appUuid, int appId, boolean hdr) {
            this.hostUuid = hostUuid;
            this.hostName = hostName;
            this.appName = appName;
            this.appUuid = appUuid;
            this.appId = appId;
            this.hdr = hdr;
        }
    }

    private AutoStart() {}

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    public static Target getTarget(Context context) {
        SharedPreferences p = prefs(context);
        String hostUuid = p.getString(KEY_HOST_UUID, null);
        if (hostUuid == null || hostUuid.isEmpty()) {
            return null;
        }
        String appUuid = p.getString(KEY_APP_UUID, null);
        return new Target(hostUuid,
                p.getString(KEY_HOST_NAME, ""),
                p.getString(KEY_APP_NAME, ""),
                appUuid == null || appUuid.isEmpty() ? null : appUuid,
                p.getInt(KEY_APP_ID, 0),
                p.getBoolean(KEY_APP_HDR, false));
    }

    public static void setTarget(Context context, ComputerDetails computer, NvApp app) {
        prefs(context).edit()
                .putString(KEY_HOST_UUID, computer.uuid)
                .putString(KEY_HOST_NAME, computer.name)
                .putString(KEY_APP_NAME, app.getAppName())
                .putString(KEY_APP_UUID, app.getAppUUID())
                .putInt(KEY_APP_ID, app.getAppId())
                .putBoolean(KEY_APP_HDR, app.isHdrSupported())
                .apply();
    }

    /** Removes the target and turns both triggers off. */
    public static void clearTarget(Context context) {
        prefs(context).edit()
                .remove(KEY_HOST_UUID)
                .remove(KEY_HOST_NAME)
                .remove(KEY_APP_NAME)
                .remove(KEY_APP_UUID)
                .remove(KEY_APP_ID)
                .remove(KEY_APP_HDR)
                .putBoolean(PREF_ON_LAUNCH, false)
                .putBoolean(PREF_ON_BOOT, false)
                .apply();
    }

    public static boolean isTarget(Context context, String hostUuid, NvApp app) {
        Target t = getTarget(context);
        if (t == null || hostUuid == null || !t.hostUuid.equalsIgnoreCase(hostUuid)) {
            return false;
        }
        if (t.appUuid != null && app.getAppUUID() != null && !app.getAppUUID().isEmpty()) {
            return t.appUuid.equalsIgnoreCase(app.getAppUUID());
        }
        return t.appId == app.getAppId();
    }

    public static void setTriggers(Context context, boolean onLaunch, boolean onBoot) {
        prefs(context).edit()
                .putBoolean(PREF_ON_LAUNCH, onLaunch)
                .putBoolean(PREF_ON_BOOT, onBoot)
                .apply();
    }

    public static boolean isOnLaunchEnabled(Context context) {
        return prefs(context).getBoolean(PREF_ON_LAUNCH, false);
    }

    public static boolean isOnBootEnabled(Context context) {
        return prefs(context).getBoolean(PREF_ON_BOOT, false);
    }

    /** Intent that starts (or resumes) the target app, waiting for the host if needed. */
    public static Intent createStartIntent(Context context, Target t) {
        Intent i = new Intent(context, ShortcutTrampoline.class);
        i.putExtra(AppView.UUID_EXTRA, t.hostUuid);
        i.putExtra(AppView.NAME_EXTRA, t.hostName);
        i.putExtra(Game.EXTRA_APP_NAME, t.appName);
        if (t.appUuid != null) {
            i.putExtra(Game.EXTRA_APP_UUID, t.appUuid);
        }
        i.putExtra(Game.EXTRA_APP_ID, String.valueOf(t.appId));
        i.putExtra(Game.EXTRA_APP_HDR, t.hdr);
        i.putExtra(EXTRA_WAIT_FOR_HOST, true);
        return i;
    }

    /**
     * Called from PcView.onCreate(). Starts the target stream when the app was opened
     * from the launcher (and "on launch" is on) or by the boot receiver.
     *
     * @return true if the stream start was launched
     */
    public static boolean maybeStart(Activity activity, Bundle savedInstanceState) {
        if (savedInstanceState != null) {
            // Re-created after a configuration change or process death: the user
            // was already somewhere in the app, don't jump into a stream.
            return false;
        }

        Intent intent = activity.getIntent();
        if (intent == null) {
            return false;
        }
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            return false;
        }

        boolean fromBoot = intent.getBooleanExtra(EXTRA_FROM_BOOT, false);
        boolean fromLauncher = Intent.ACTION_MAIN.equals(intent.getAction())
                && (intent.hasCategory(Intent.CATEGORY_LAUNCHER)
                    || intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER));

        boolean wanted = (fromBoot && isOnBootEnabled(activity))
                || (fromLauncher && isOnLaunchEnabled(activity));
        Target target = getTarget(activity);
        if (!wanted || target == null) {
            return false;
        }

        // Only once per intent
        intent.removeExtra(EXTRA_FROM_BOOT);

        LimeLog.info("Auto start: " + target.appName + " on " + target.hostName
                + (fromBoot ? " (after boot)" : " (on launch)"));
        activity.startActivity(createStartIntent(activity, target));
        return true;
    }

    /** Called by the boot receiver. */
    public static void startAfterBoot(Context context) {
        Target target = getTarget(context);
        if (!isOnBootEnabled(context) || target == null) {
            return;
        }

        Intent i = new Intent(context, PcView.class);
        i.setAction(Intent.ACTION_MAIN);
        i.putExtra(EXTRA_FROM_BOOT, true);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);

        if (needsOverlayPermission(context)) {
            // Android 10+ only lets an app open an activity from the background when it
            // may draw over other apps. Without it, offer a notification to tap instead.
            showStartNotification(context, i, target);
            return;
        }

        try {
            context.startActivity(i);
        } catch (RuntimeException e) {
            LimeLog.warning("Auto start after boot failed: " + e);
            showStartNotification(context, i, target);
        }
    }

    public static boolean needsOverlayPermission(Context context) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(context);
    }

    /**
     * Opens the system screen for "Display over other apps" when starting after boot
     * needs it. Returns true if the screen was opened.
     */
    public static boolean requestOverlayPermissionIfNeeded(Activity activity) {
        if (!needsOverlayPermission(activity)) {
            return false;
        }
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + activity.getPackageName()));
        try {
            activity.startActivity(i);
            Toast.makeText(activity, R.string.autostart_overlay_hint, Toast.LENGTH_LONG).show();
            return true;
        } catch (ActivityNotFoundException e) {
            // Some TV boxes and Android Go devices hide this setting
            Toast.makeText(activity, R.string.autostart_overlay_unavailable, Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private static void showStartNotification(Context context, Intent startIntent, Target target) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    context.getString(R.string.autostart_channel_name), NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(channel);
        }

        PendingIntent pi = PendingIntent.getActivity(context, 0, startIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.app_icon)
                .setContentTitle(context.getString(R.string.autostart_notification_title))
                .setContentText(context.getString(R.string.autostart_notification_text, target.appName, target.hostName))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build();
        try {
            nm.notify(NOTIFICATION_ID, n);
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS not granted on Android 13+
            LimeLog.warning("Auto start notification not allowed: " + e);
        }
    }
}
