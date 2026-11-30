package com.limelight.apollo;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.limelight.LimeLog;
import com.limelight.binding.audio.AndroidAudioRenderer;
import com.limelight.binding.audio.AudioRouteManager;
import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;

import java.util.Locale;

/**
 * Apollo-LL client side coordinator: Smart Quality Auto + Audio Routing.
 *
 * Responsibilities:
 *  - translate the user's preferences into the x-apollo-* options of the stream
 *  - apply the audio route locally (output device, volume, mute) and on the host
 *  - push decoder / audio / Wi-Fi metrics to moonlight-common-c for the NET_REPORT (4 Hz)
 *  - build the overlay line (RTT, bitrate, FPS, loss, ...)
 *
 * Everything degrades gracefully with stock Apollo/Sunshine hosts: the host simply doesn't
 * advertise the Apollo-LL feature flags and only the local parts (device/volume) are used.
 */
public class ApolloLowLatency implements AudioRouteManager.Listener {
    // Values of the "list_audio_route" preference
    public static final String ROUTE_BOTH = "both";
    public static final String ROUTE_PHONE = "phone";
    public static final String ROUTE_PC = "pc";
    public static final String ROUTE_BLUETOOTH = "bluetooth";
    public static final String ROUTE_BLUETOOTH_PC = "bluetooth_pc";

    /** Overlay hook read by MediaCodecDecoderRenderer (null when no Apollo-LL session is running). */
    public static volatile ApolloLowLatency active;

    private static final long METRICS_INTERVAL_MS = 250;

    private final Context context;
    private final PreferenceConfiguration prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private NvConnection connection;
    private AndroidAudioRenderer audioRenderer;
    private MediaCodecDecoderRenderer decoderRenderer;

    private volatile String audioRoute;
    private volatile int qualityMode;
    private int lastSentClientLatencyMs = -1;
    private boolean running;

    // Latest Wi-Fi sample (refreshed every metrics tick)
    private volatile int wifiLinkMbps;
    private volatile int wifiRssiDbm;
    private volatile boolean onWifi;

    public ApolloLowLatency(Context context, PreferenceConfiguration prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.audioRoute = prefs.audioRoute;
        this.qualityMode = prefs.smartQualityMode;
    }

    // ---------------------------------------------------------------------------------------
    // Preference mapping
    // ---------------------------------------------------------------------------------------

    /** Which side plays the audio (APOLLO_AUDIO_ROUTE_*) for a preference value. */
    public static int hostRouteFor(String route) {
        if (ROUTE_PHONE.equals(route) || ROUTE_BLUETOOTH.equals(route)) {
            return MoonBridge.APOLLO_AUDIO_ROUTE_CLIENT;
        }
        if (ROUTE_PC.equals(route)) {
            return MoonBridge.APOLLO_AUDIO_ROUTE_HOST;
        }
        return MoonBridge.APOLLO_AUDIO_ROUTE_BOTH;
    }

    /** Android output device for a preference value. */
    public static int clientTargetFor(String route) {
        if (ROUTE_PHONE.equals(route)) {
            return AudioRouteManager.TARGET_SPEAKER;
        }
        if (ROUTE_BLUETOOTH.equals(route) || ROUTE_BLUETOOTH_PC.equals(route)) {
            return AudioRouteManager.TARGET_BLUETOOTH;
        }
        return AudioRouteManager.TARGET_AUTO;
    }

    /** Whether the host speakers play, used as Moonlight's "play audio on host" for stock hosts. */
    public static boolean hostPlaysFor(String route) {
        return hostRouteFor(route) != MoonBridge.APOLLO_AUDIO_ROUTE_CLIENT;
    }

    /** APOLLO_CFF_* this client supports. */
    public static int clientFeatureFlags(boolean dynamicResolution) {
        int flags = MoonBridge.APOLLO_CFF_NET_REPORT | MoonBridge.APOLLO_CFF_QUALITY_STATE | MoonBridge.APOLLO_CFF_AUDIO_ROUTE;
        if (dynamicResolution) {
            flags |= MoonBridge.APOLLO_CFF_DYNAMIC_RESOLUTION;
        }
        return flags;
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    public void attach(NvConnection connection, AndroidAudioRenderer audioRenderer, MediaCodecDecoderRenderer decoderRenderer) {
        this.connection = connection;
        this.audioRenderer = audioRenderer;
        this.decoderRenderer = decoderRenderer;
        // Apply the local part of the route before the first audio sample is played
        applyLocalRoute();
    }

    /** Call once the connection is established (host feature flags are known). */
    public void onConnectionStarted() {
        if (running) {
            return;
        }
        running = true;
        active = this;

        if (audioRenderer != null) {
            audioRenderer.getRouteManager().register(this);
        }

        int hostFlags = MoonBridge.getApolloFeatureFlags();
        LimeLog.info(String.format(Locale.US, "Apollo-LL host flags 0x%x, quality mode %d, audio route %s", hostFlags, qualityMode, audioRoute));

        handler.post(metricsTick);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(metricsTick);
        if (audioRenderer != null) {
            audioRenderer.getRouteManager().unregister();
        }
        if (active == this) {
            active = null;
        }
    }

    public boolean hostSupportsSmartQuality() {
        return (MoonBridge.getApolloFeatureFlags() & MoonBridge.APOLLO_FF_SMART_QUALITY) != 0;
    }

    public boolean hostSupportsAudioRouting() {
        return (MoonBridge.getApolloFeatureFlags() & MoonBridge.APOLLO_FF_AUDIO_ROUTING) != 0;
    }

    public boolean hostAudioRoutingSeamless() {
        return (MoonBridge.getApolloFeatureFlags() & MoonBridge.APOLLO_FF_AUDIO_SEAMLESS) != 0;
    }

    // ---------------------------------------------------------------------------------------
    // User actions (game menu)
    // ---------------------------------------------------------------------------------------

    public int getQualityMode() {
        return qualityMode;
    }

    public boolean setQualityMode(int mode) {
        qualityMode = mode;
        return connection != null && connection.setQualityMode(mode);
    }

    public String getAudioRoute() {
        return audioRoute;
    }

    /**
     * Switch the audio route during the stream. The local part (device, mute) is applied
     * immediately; the host part is a single control message, so nothing restarts.
     */
    public void setAudioRoute(String route) {
        audioRoute = route;
        applyLocalRoute();
        sendHostRoute(true);
    }

    private void applyLocalRoute() {
        if (audioRenderer == null) {
            return;
        }
        String route = audioRoute;
        boolean muted = hostRouteFor(route) == MoonBridge.APOLLO_AUDIO_ROUTE_HOST;
        audioRenderer.setRoute(clientTargetFor(route), prefs.volumePhone / 100f, muted);
    }

    private void sendHostRoute(boolean force) {
        if (connection == null || !hostSupportsAudioRouting()) {
            return;
        }
        int clientLatency = audioRenderer != null ? audioRenderer.getClientAudioLatencyMs() : -1;
        // Host delay: -1 = auto (line the PC speakers up with the phone), 0 = off
        int hostDelay = prefs.audioSyncPc ? -1 : 0;
        if (!force && (!prefs.audioSyncPc || clientLatency < 0 || Math.abs(clientLatency - lastSentClientLatencyMs) < 20)) {
            return;
        }
        lastSentClientLatencyMs = clientLatency;
        connection.setAudioRoute(hostRouteFor(audioRoute), prefs.volumePc, hostDelay, Math.max(0, clientLatency));
    }

    @Override
    public void onOutputDevicesChanged() {
        // A Bluetooth device appeared/disappeared: re-apply the preferred device
        applyLocalRoute();
    }

    // ---------------------------------------------------------------------------------------
    // Metrics
    // ---------------------------------------------------------------------------------------

    private final Runnable metricsTick = new Runnable() {
        private boolean routeSent;

        @Override
        public void run() {
            if (!running) {
                return;
            }

            sampleWifi();

            int decodeX10 = 0, dropped = 0;
            if (decoderRenderer != null) {
                decodeX10 = Math.round(decoderRenderer.getRecentDecodeTimeMs() * 10);
                dropped = decoderRenderer.getFramesDroppedByClient();
            }
            int audioLatency = audioRenderer != null ? audioRenderer.getClientAudioLatencyMs() : -1;
            boolean btAudio = audioRenderer != null && audioRenderer.isBluetoothOutput();

            int flags = (onWifi ? MoonBridge.APOLLO_NET_REPORT_FLAG_WIFI : 0) | (btAudio ? MoonBridge.APOLLO_NET_REPORT_FLAG_BT_AUDIO : 0);
            MoonBridge.setClientMetrics(decodeX10, 0, dropped & 0xFFFF, Math.max(0, audioLatency),
                    wifiLinkMbps, wifiRssiDbm, flags);

            // Send the initial route once, then refresh the auto host delay when the client latency moves
            sendHostRoute(!routeSent);
            routeSent = true;

            handler.postDelayed(this, METRICS_INTERVAL_MS);
        }
    };

    @SuppressWarnings("deprecation")
    private void sampleWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            WifiInfo info = null;
            boolean wifi = false;
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network network = cm.getActiveNetwork();
                NetworkCapabilities caps = network != null ? cm.getNetworkCapabilities(network) : null;
                wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                if (wifi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && caps.getTransportInfo() instanceof WifiInfo) {
                    info = (WifiInfo) caps.getTransportInfo();
                }
            }
            if (info == null && (wifi || Build.VERSION.SDK_INT < Build.VERSION_CODES.M)) {
                WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                info = wm != null ? wm.getConnectionInfo() : null;
                wifi = info != null && info.getNetworkId() != -1;
            }

            onWifi = wifi;
            if (wifi && info != null) {
                wifiRssiDbm = info.getRssi();
                wifiLinkMbps = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? info.getRxLinkSpeedMbps() : info.getLinkSpeed();
                if (wifiLinkMbps < 0) {
                    wifiLinkMbps = 0;
                }
            } else {
                wifiRssiDbm = 0;
                wifiLinkMbps = 0;
            }
        } catch (Exception e) {
            // Metrics are best effort
            wifiRssiDbm = 0;
            wifiLinkMbps = 0;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Overlay
    // ---------------------------------------------------------------------------------------

    private static String modeName(int mode) {
        switch (mode) {
            case MoonBridge.APOLLO_QUALITY_MODE_AGGRESSIVE:
                return "AGG";
            case MoonBridge.APOLLO_QUALITY_MODE_BALANCED:
                return "BAL";
            default:
                return "OFF";
        }
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case 1:
                return "delay";
            case 2:
                return "loss";
            case 3:
                return "backpressure";
            case 4:
                return "encoder";
            case 5:
                return "probe";
            case 6:
                return "startup";
            default:
                return "steady";
        }
    }

    private static String routeName(int route) {
        switch (route) {
            case MoonBridge.APOLLO_AUDIO_ROUTE_CLIENT:
                return "phone";
            case MoonBridge.APOLLO_AUDIO_ROUTE_HOST:
                return "PC";
            default:
                return "phone+PC";
        }
    }

    /**
     * @param compact one line for the "lite" overlay
     * @return the overlay text, or null when there is nothing Apollo-LL specific to show
     */
    public String buildOverlayText(boolean compact) {
        if (!prefs.sqOverlay) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        int[] qs = MoonBridge.getQualityState();
        int[] nq = MoonBridge.getNetQualityStats();
        long captureToEnqueueUs = MoonBridge.getCaptureToEnqueueUs();
        String sep = compact ? "  " : "\n";

        if (qs != null) {
            sb.append(String.format(Locale.US, "SQ %s: %.1f Mbps (wire %.1f) %dx%d@%d FEC %d%% [%s]",
                    modeName(qs[MoonBridge.QS_MODE]),
                    qs[MoonBridge.QS_VIDEO_KBPS] / 1000f, qs[MoonBridge.QS_WIRE_KBPS] / 1000f,
                    qs[MoonBridge.QS_WIDTH], qs[MoonBridge.QS_HEIGHT], qs[MoonBridge.QS_FPS],
                    qs[MoonBridge.QS_FEC], reasonName(qs[MoonBridge.QS_REASON])));
        } else if (hostSupportsSmartQuality()) {
            sb.append("SQ: waiting for host");
        } else {
            sb.append("SQ: host not supported");
        }

        if (nq != null) {
            sb.append(sep).append(String.format(Locale.US, "Jitter %.1f ms  Q-delay %.1f ms  Loss %.1f%%",
                    nq[MoonBridge.NQ_JITTER_US] / 1000f, nq[MoonBridge.NQ_OWD_QUEUE_US] / 1000f,
                    nq[MoonBridge.NQ_LOSS_PERMILLE] / 10f));
            if (nq[MoonBridge.NQ_CAPACITY_KBPS] > 0) {
                sb.append(String.format(Locale.US, "  Cap ~%d Mbps", nq[MoonBridge.NQ_CAPACITY_KBPS] / 1000));
            }
        }

        if (captureToEnqueueUs > 0 && decoderRenderer != null) {
            // Host capture -> decoded frame (display scan-out not included)
            float pipelineMs = captureToEnqueueUs / 1000f + decoderRenderer.getRecentDecodeTimeMs();
            sb.append(sep).append(String.format(Locale.US, "Pipeline (capture->decode) %.1f ms", pipelineMs));
        }

        if (onWifi && wifiRssiDbm != 0) {
            sb.append(String.format(Locale.US, "  Wi-Fi %d dBm %d Mbps", wifiRssiDbm, wifiLinkMbps));
        }

        if (audioRenderer != null) {
            long[] ar = MoonBridge.getAudioRouteState();
            int route = ar != null ? (int) ar[MoonBridge.AR_ROUTE] : hostRouteFor(audioRoute);
            sb.append(sep).append("Audio ").append(routeName(route)).append(" -> ").append(audioRenderer.getRoutedDeviceDescription());
            int latency = audioRenderer.getClientAudioLatencyMs();
            if (latency >= 0) {
                sb.append(String.format(Locale.US, "  A-lat %d ms", latency));
                if (audioRenderer.isBluetoothOutput() && latency > 80) {
                    sb.append(" (BT delay)");
                }
            }
            if (ar != null && (ar[MoonBridge.AR_FLAGS] & MoonBridge.APOLLO_AUDIO_ROUTE_FLAG_ROUTE_UNSUPPORTED) != 0) {
                sb.append("  [host can't mute PC]");
            }
        }

        return sb.toString();
    }
}
