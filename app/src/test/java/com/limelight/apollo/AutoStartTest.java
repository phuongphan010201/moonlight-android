package com.limelight.apollo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;

import com.limelight.AppView;
import com.limelight.Game;
import com.limelight.PcView;
import com.limelight.ShortcutTrampoline;
import com.limelight.TestLogSuppressor;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSettings;

@Config(sdk = {33}, shadows = {com.limelight.shadows.ShadowMoonBridge.class, com.limelight.shadows.ShadowGameManager.class})
@RunWith(RobolectricTestRunner.class)
public class AutoStartTest {
    private static final String HOST_UUID = "0f6e3c1a-2b4d-4e5f-8a9b-0c1d2e3f4a5b";
    private static final String APP_UUID = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d";

    private Context context;
    private ComputerDetails pc;
    private NvApp desktop;

    @BeforeClass
    public static void suppressInvalidIdLogs() {
        TestLogSuppressor.install();
    }

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit();

        pc = new ComputerDetails();
        pc.uuid = HOST_UUID;
        pc.name = "PC-LOP-1";
        desktop = new NvApp("Desktop", APP_UUID, 881448767, false);
    }

    private Activity launch(Intent intent) {
        return Robolectric.buildActivity(Activity.class, intent).create().get();
    }

    private Intent launcherIntent() {
        return new Intent(context, Activity.class)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER);
    }

    private Intent bootIntent() {
        return new Intent(context, Activity.class)
                .setAction(Intent.ACTION_MAIN)
                .putExtra(AutoStart.EXTRA_FROM_BOOT, true);
    }

    @Test
    public void targetIsStoredAndMatchedByHostAndApp() {
        assertNull(AutoStart.getTarget(context));

        AutoStart.setTarget(context, pc, desktop);
        AutoStart.Target t = AutoStart.getTarget(context);
        assertNotNull(t);
        assertEquals(HOST_UUID, t.hostUuid);
        assertEquals("PC-LOP-1", t.hostName);
        assertEquals("Desktop", t.appName);
        assertEquals(APP_UUID, t.appUuid);
        assertEquals(881448767, t.appId);

        assertTrue(AutoStart.isTarget(context, HOST_UUID.toUpperCase(), desktop));
        assertFalse(AutoStart.isTarget(context, HOST_UUID, new NvApp("Steam", "b1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", 2, false)));
        assertFalse(AutoStart.isTarget(context, "11111111-2222-4333-8444-555555555555", desktop));
    }

    @Test
    public void hostsWithoutAppUuidMatchByAppId() {
        NvApp legacy = new NvApp("Desktop", null, 7, false);
        AutoStart.setTarget(context, pc, legacy);
        assertNull(AutoStart.getTarget(context).appUuid);
        assertTrue(AutoStart.isTarget(context, HOST_UUID, new NvApp("Desktop", null, 7, false)));
        assertFalse(AutoStart.isTarget(context, HOST_UUID, new NvApp("Other", null, 8, false)));

        Intent i = AutoStart.createStartIntent(context, AutoStart.getTarget(context));
        assertNull(i.getStringExtra(Game.EXTRA_APP_UUID));
        assertEquals("7", i.getStringExtra(Game.EXTRA_APP_ID));
    }

    @Test
    public void clearingTheTargetTurnsBothTriggersOff() {
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, true, true);

        AutoStart.clearTarget(context);

        assertNull(AutoStart.getTarget(context));
        assertFalse(AutoStart.isOnLaunchEnabled(context));
        assertFalse(AutoStart.isOnBootEnabled(context));
    }

    @Test
    public void startIntentGoesThroughTheTrampolineAndWaitsForTheHost() {
        AutoStart.setTarget(context, pc, desktop);
        Intent i = AutoStart.createStartIntent(context, AutoStart.getTarget(context));

        assertEquals(ShortcutTrampoline.class.getName(), i.getComponent().getClassName());
        assertEquals(HOST_UUID, i.getStringExtra(AppView.UUID_EXTRA));
        assertEquals("PC-LOP-1", i.getStringExtra(AppView.NAME_EXTRA));
        assertEquals(APP_UUID, i.getStringExtra(Game.EXTRA_APP_UUID));
        assertEquals("881448767", i.getStringExtra(Game.EXTRA_APP_ID));
        assertTrue(i.getBooleanExtra(AutoStart.EXTRA_WAIT_FOR_HOST, false));
    }

    @Test
    public void openingFromTheLauncherStartsTheStreamWhenEnabled() {
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, true, false);

        Activity a = launch(launcherIntent());
        assertTrue(AutoStart.maybeStart(a, null));

        Intent started = shadowOf(a).getNextStartedActivity();
        assertEquals(ShortcutTrampoline.class.getName(), started.getComponent().getClassName());
        assertTrue(started.getBooleanExtra(AutoStart.EXTRA_WAIT_FOR_HOST, false));
    }

    @Test
    public void openingFromTheLauncherDoesNothingWhenOffOrWithoutTarget() {
        // trigger off
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, false, true);
        assertFalse(AutoStart.maybeStart(launch(launcherIntent()), null));

        // trigger on, no target
        AutoStart.clearTarget(context);
        AutoStart.setTriggers(context, true, true);
        assertFalse(AutoStart.maybeStart(launch(launcherIntent()), null));
    }

    @Test
    public void recreatedOrRecentsActivityDoesNotJumpIntoAStream() {
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, true, true);

        assertFalse(AutoStart.maybeStart(launch(launcherIntent()), new Bundle()));

        Intent fromRecents = launcherIntent().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY);
        assertFalse(AutoStart.maybeStart(launch(fromRecents), null));

        // PcView opened from inside the app (no launcher category)
        Intent internal = new Intent(context, Activity.class).setAction(Intent.ACTION_MAIN);
        assertFalse(AutoStart.maybeStart(launch(internal), null));
    }

    @Test
    public void bootLaunchNeedsTheBootTriggerAndRunsOnce() {
        AutoStart.setTarget(context, pc, desktop);

        AutoStart.setTriggers(context, true, false);
        assertFalse(AutoStart.maybeStart(launch(bootIntent()), null));

        AutoStart.setTriggers(context, false, true);
        Activity a = launch(bootIntent());
        assertTrue(AutoStart.maybeStart(a, null));
        assertNotNull(shadowOf(a).getNextStartedActivity());
        // the boot marker is consumed
        assertFalse(AutoStart.maybeStart(a, null));
    }

    @Test
    public void afterBootTheAppOpensWhenItMayDrawOverOtherApps() {
        ShadowSettings.setCanDrawOverlays(true);
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, false, true);

        AutoStart.startAfterBoot(context);

        Intent started = shadowOf((Application) context).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(PcView.class.getName(), started.getComponent().getClassName());
        assertTrue(started.getBooleanExtra(AutoStart.EXTRA_FROM_BOOT, false));
        assertTrue((started.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
    }

    @Test
    public void afterBootWithoutOverlayPermissionANotificationIsShownInstead() {
        ShadowSettings.setCanDrawOverlays(false);
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, false, true);

        AutoStart.startAfterBoot(context);

        assertNull(shadowOf((Application) context).getNextStartedActivity());
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        assertEquals(1, shadowOf(nm).getAllNotifications().size());
    }

    @Test
    public void afterBootNothingHappensWhenTheBootTriggerIsOff() {
        ShadowSettings.setCanDrawOverlays(true);
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, true, false);

        AutoStart.startAfterBoot(context);

        assertNull(shadowOf((Application) context).getNextStartedActivity());
    }

    @Test
    public void bootReceiverReactsOnlyToBootBroadcasts() {
        ShadowSettings.setCanDrawOverlays(true);
        AutoStart.setTarget(context, pc, desktop);
        AutoStart.setTriggers(context, false, true);
        AutoStartBootReceiver receiver = new AutoStartBootReceiver();

        receiver.onReceive(context, new Intent(Intent.ACTION_SCREEN_ON));
        assertNull(shadowOf((Application) context).getNextStartedActivity());

        receiver.onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));
        Intent started = shadowOf((Application) context).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(PcView.class.getName(), started.getComponent().getClassName());
    }
}
