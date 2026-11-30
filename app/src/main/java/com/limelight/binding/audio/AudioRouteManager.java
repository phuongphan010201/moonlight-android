package com.limelight.binding.audio;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.limelight.LimeLog;

/**
 * Apollo-LL: picks the Android output device used for the stream audio (phone speaker,
 * Bluetooth, wired) and tracks devices appearing/disappearing.
 *
 * Bluetooth SCO/HFP devices are never selected: they are mono 8-16 kHz call profiles.
 */
public class AudioRouteManager {
    public static final int TARGET_AUTO = 0;  // Let Android route (default behaviour)
    public static final int TARGET_SPEAKER = 1;
    public static final int TARGET_BLUETOOTH = 2;
    public static final int TARGET_WIRED = 3;

    public interface Listener {
        /** Output devices changed (e.g. Bluetooth headset connected or disconnected). */
        void onOutputDevicesChanged();
    }

    private final AudioManager audioManager;
    private Object deviceCallback;  // AudioDeviceCallback on API 23+

    public AudioRouteManager(Context context) {
        this.audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    public static boolean isBluetoothType(int type) {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER);
    }

    private static boolean matches(int target, int type) {
        switch (target) {
            case TARGET_SPEAKER:
                return type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
            case TARGET_BLUETOOTH:
                return isBluetoothType(type);
            case TARGET_WIRED:
                return type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        type == AudioDeviceInfo.TYPE_USB_HEADSET;
            default:
                return false;
        }
    }

    /**
     * @return the output device for @p target, or null to let Android decide (TARGET_AUTO,
     *         device not connected, or Android older than 6.0).
     */
    public AudioDeviceInfo findDevice(int target) {
        if (target == TARGET_AUTO || Build.VERSION.SDK_INT < Build.VERSION_CODES.M || audioManager == null) {
            return null;
        }
        for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (matches(target, device.getType())) {
                return device;
            }
        }
        return null;
    }

    public boolean isBluetoothConnected() {
        return findDevice(TARGET_BLUETOOTH) != null;
    }

    public static String describe(AudioDeviceInfo device) {
        if (device == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return "auto";
        }
        CharSequence name = device.getProductName();
        if (isBluetoothType(device.getType())) {
            return "BT " + (name != null ? name : "");
        }
        if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
            return "speaker";
        }
        return name != null ? name.toString() : ("device " + device.getType());
    }

    @TargetApi(Build.VERSION_CODES.M)
    public void register(final Listener listener) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || audioManager == null || deviceCallback != null) {
            return;
        }
        AudioDeviceCallback callback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                LimeLog.info("Audio output devices added: " + addedDevices.length);
                listener.onOutputDevicesChanged();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                LimeLog.info("Audio output devices removed: " + removedDevices.length);
                listener.onOutputDevicesChanged();
            }
        };
        audioManager.registerAudioDeviceCallback(callback, new Handler(Looper.getMainLooper()));
        deviceCallback = callback;
    }

    @TargetApi(Build.VERSION_CODES.M)
    public void unregister() {
        if (deviceCallback != null && audioManager != null) {
            audioManager.unregisterAudioDeviceCallback((AudioDeviceCallback) deviceCallback);
            deviceCallback = null;
        }
    }
}
