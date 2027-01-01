package com.cybermedina.spotiecho;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Native ARM64 librespot audio engine for SpotiEcho Mobile APK.
 *
 * Streams Spotify Ogg Vorbis audio via "--backend pipe" (S16LE, 44.1 kHz, stereo)
 * directly into Android's AudioTrack, enabling:
 *  - Adaptive bitrate (96 kbps on 4G/metered cellular, 160/320 kbps on Wi-Fi)
 *  - Local encrypted audio disk cache (--cache-size-limit 400M -> 0 MB on replay)
 *  - True native background playback & AudioFocus handling independent of WebView sleep
 */
public class MobileLibrespotEngine {

    private static final String TAG = "SpotiEchoAudio";
    public static final String DEVICE_NAME = "SpotiEcho (App)";

    private static final int SAMPLE_RATE = 44100;
    private static final long BYTES_PER_SEC = 176400L; // 44100 Hz * 2 ch * 2 bytes
    private static final String CACHE_SIZE_LIMIT = "400M";
    private static final long AUTO_RESUME_WINDOW_MS = 120_000L; // 2 min max auto-resume after network drop

    private static volatile MobileLibrespotEngine instance;

    private final Context appContext;
    private final AudioManager audioManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final File cacheDir;
    private ConnectivityManager engineConnectivityManager;
    private ConnectivityManager.NetworkCallback engineNetworkCallback;
    private volatile long activeNetworkHandle = -1L;
    private volatile long lastAutoReconnectAtMs = 0L;

    private Process process;
    private java.io.BufferedWriter stdinWriter;
    private final Object stdinLock = new Object();
    private Thread pcmThread;
    private Thread logThread;
    private AudioTrack audioTrack;
    private AudioFocusRequest audioFocusRequest;

    volatile boolean running = false;
    volatile boolean spircReady = false;
    volatile boolean desiredRunning = false;
    volatile String pendingReplayCmd = "";
    volatile long pendingReplaySavedAtMs = 0L;
    volatile String pendingResumeSeekTrackId = "";
    volatile long pendingResumeSeekPosMs = 0L;
    private volatile long lastNetworkSwitchAtMs = 0L;
    volatile long lastLoadCmdAtMs = 0L;
    volatile String lastLoadCmd = "";
    volatile long pausedByFocusLossAtMs = 0L;
    volatile String lastStatus = "stopped";
    volatile int activeBitrateKbps = 96;
    volatile int pendingBitrateKbps = 0;
    volatile int audioTrackBufBytes = 32768;

    private volatile String lastAccessToken = "";
    private volatile boolean hasAudioFocus = false;
    private volatile boolean isDucked = false;
    private volatile boolean pausedByTransientFocusLoss = false;
    private volatile int consecutiveRestarts = 0;
    private volatile boolean oauthInProgress = false;
    private volatile boolean credentialsVerified = false;

    // Persistent native diagnostic ring buffer (survives WebView reloads & crashes)
    private static final int DIAG_MAX_LINES = 160;
    private static final long DIAG_MAX_FILE_BYTES = 72 * 1024L;
    private final Object diagLock = new Object();
    private final java.util.ArrayDeque<String> diagRing = new java.util.ArrayDeque<>(DIAG_MAX_LINES + 4);
    private final File diagLogFile;

    // Hardware-synced PCM playback clock state
    volatile String currentTrackId = "";
    volatile String currentTrackName = "";
    volatile String currentTrackArtist = "";
    volatile String currentTrackAlbum = "";
    volatile String currentTrackCover = "";
    volatile long currentDurationMs = 0L;
    volatile long basePositionMs = 0L;
    volatile long pcmBytesSinceBase = 0L;
    volatile long lastPcmWriteRealtimeMs = 0L;
    volatile boolean isTrackLoading = false;
    volatile boolean isTrackPlaying = false;
    volatile boolean explicitlyPaused = false;
    volatile long seekMuteUntilRealtimeMs = 0L;

    // TTFA (Time-To-First-Audio) profiler fields (monotonic elapsedRealtime ms)
    volatile String ttfaCmdType = "";
    volatile long ttfaCmdSentAtMs = 0L;
    volatile long ttfaLoadingAtMs = 0L;
    volatile long ttfaTrackChangedAtMs = 0L;
    volatile long ttfaPlayingAtMs = 0L;
    volatile boolean ttfaPreloadHit = false;
    volatile boolean ttfaDone = true;

    public interface EngineListener {
        void onStatusChanged(String statusJson);
        void onPlayerEvent(String eventJson);
    }

    public interface KaraokeListener {
        void onKaraokeEvent(String jsonPayload);
    }

    private volatile EngineListener listener;
    private volatile KaraokeListener karaokeListener;
    final KaraokeVocalSeparator karaokeSeparator;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                Log.i(TAG, "AudioFocus LOSS -> pausing");
                hasAudioFocus = false;
                isDucked = false;
                pausedByTransientFocusLoss = false;
                explicitlyPaused = true;
                isTrackPlaying = false;
                pendingReplayCmd = "";
                pauseAndFlushAudio();
                MainActivity.dispatchNativeMediaAction("pause", -1);
                break;

            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                Log.i(TAG, "AudioFocus LOSS_TRANSIENT -> pausing temporarily");
                hasAudioFocus = false;
                isDucked = false;
                if (isTrackPlaying) {
                    pausedByTransientFocusLoss = true;
                    pausedByFocusLossAtMs = SystemClock.elapsedRealtime();
                    explicitlyPaused = true;
                    isTrackPlaying = false;
                    pendingReplayCmd = "";
                    pauseAndFlushAudio();
                    MainActivity.dispatchNativeMediaAction("pause", -1);
                }
                break;

            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                Log.i(TAG, "AudioFocus LOSS_TRANSIENT_CAN_DUCK -> ducking");
                isDucked = true;
                applyAudioTrackGain(0.22f);
                break;

            case AudioManager.AUDIOFOCUS_GAIN:
                Log.i(TAG, "AudioFocus GAIN");
                hasAudioFocus = true;
                isDucked = false;
                applyAudioTrackGain(1.0f);
                if (pausedByTransientFocusLoss) {
                    long lossDurMs = SystemClock.elapsedRealtime() - pausedByFocusLossAtMs;
                    pausedByTransientFocusLoss = false;
                    pausedByFocusLossAtMs = 0L;
                    // Only auto-resume short interruptions (<25s, e.g. notification/voice note).
                    // After long calls (e.g. WhatsApp), let the user press Play cleanly.
                    if (lossDurMs < 25_000L && spircReady) {
                        MainActivity.dispatchNativeMediaAction("play", -1);
                    } else {
                        Log.i(TAG, "Skipping auto-resume after long focus loss (" + lossDurMs + "ms, spircReady=" + spircReady + ")");
                    }
                }
                break;

            default:
                break;
        }
    };

    public static MobileLibrespotEngine getInstance(Context context) {
        if (instance == null) {
            synchronized (MobileLibrespotEngine.class) {
                if (instance == null) {
                    instance = new MobileLibrespotEngine(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private MobileLibrespotEngine(Context context) {
        this.appContext = context.getApplicationContext();
        this.audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        this.cacheDir = new File(appContext.getFilesDir(), "librespot-cache");
        if (!this.cacheDir.exists()) {
            this.cacheDir.mkdirs();
        }
        this.diagLogFile = new File(appContext.getCacheDir(), "native_diag.log");
        loadPreviousDiagTail();
        this.karaokeSeparator = new KaraokeVocalSeparator(appContext, jsonPayload -> {
            KaraokeListener kl = karaokeListener;
            if (kl != null) {
                kl.onKaraokeEvent(jsonPayload);
            }
            if (jsonPayload != null && !jsonPayload.contains("\"download_progress\"")) {
                recordDiag("INFO", "KARAOKE " + jsonPayload);
            }
        });
        registerNativeNetworkCallback();
    }

    public void setKaraokeListener(KaraokeListener listener) {
        this.karaokeListener = listener;
    }

    public void setKaraokeEnabled(boolean enabled, float vocalLevel) {
        karaokeSeparator.setEnabled(enabled, vocalLevel);
    }

    public void setKaraokeVocalLevel(float vocalLevel) {
        karaokeSeparator.setVocalLevel(vocalLevel);
    }

    public void setKaraokeEngineMode(String mode) {
        karaokeSeparator.setEngineMode(mode);
    }

    public void downloadKaraokeModel() {
        karaokeSeparator.downloadModelAsync();
    }

    public boolean deleteKaraokeModel() {
        return karaokeSeparator.deleteModel();
    }

    public String getKaraokeStatusJson() {
        return karaokeSeparator.getStatusJson("status");
    }

    private void registerNativeNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            engineConnectivityManager = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (engineConnectivityManager == null) return;
            Network initial = engineConnectivityManager.getActiveNetwork();
            if (initial != null) {
                activeNetworkHandle = initial.getNetworkHandle();
            }
            engineNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (network == null) return;
                    long handle = network.getNetworkHandle();
                    boolean networkChanged = (activeNetworkHandle != -1L && activeNetworkHandle != handle);
                    activeNetworkHandle = handle;
                    if (!desiredRunning || oauthInProgress) return;
                    if (!isRunning() || !spircReady) {
                        Log.i(TAG, "Native NetworkCallback onAvailable (changed=" + networkChanged + ") -> reconnecting librespot");
                        recordDiag("INFO", "Network available in service -> reconnecting");
                        onNetworkRestored();
                    } else if (networkChanged) {
                        long now = SystemClock.elapsedRealtime();
                        if ((now - lastNetworkSwitchAtMs) < 3_500L) return;
                        lastNetworkSwitchAtMs = now;
                        Log.i(TAG, "Native NetworkCallback interface switch (Wi-Fi/LTE) -> proactive clean reconnect");
                        recordDiag("INFO", "Network interface changed -> proactive reconnect");
                        if (isTrackPlaying || isTrackLoading) {
                            savePendingResumeIfPlaying("network_switch");
                        }
                        spircReady = false;
                        onNetworkRestored();
                    }
                }
            };
            engineConnectivityManager.registerDefaultNetworkCallback(engineNetworkCallback);
        } catch (Exception e) {
            Log.w(TAG, "registerNativeNetworkCallback failed: " + e.getMessage());
        }
    }

    private boolean hasActiveInternet() {
        try {
            if (engineConnectivityManager == null) return false;
            Network active = engineConnectivityManager.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities caps = engineConnectivityManager.getNetworkCapabilities(active);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception ignored) {
            return false;
        }
    }

    private void loadPreviousDiagTail() {
        synchronized (diagLock) {
            if (diagLogFile == null || !diagLogFile.exists()) return;
            try (BufferedReader br = new BufferedReader(new java.io.FileReader(diagLogFile))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (diagRing.size() >= DIAG_MAX_LINES) diagRing.pollFirst();
                    diagRing.addLast(l);
                }
            } catch (Exception ignored) { }
        }
    }

    void recordDiag(String level, String msg) {
        if (msg == null || msg.isEmpty()) return;
        if (msg.contains("skipping junk") || msg.contains("invalid mpeg audio header")) return;
        String clean = msg.length() > 760 ? (msg.substring(0, 760) + "...") : msg;
        String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(new java.util.Date());
        String entry = ts + " [" + level + "] " + clean;
        synchronized (diagLock) {
            if (diagRing.size() >= DIAG_MAX_LINES) diagRing.pollFirst();
            diagRing.addLast(entry);
            try {
                if (diagLogFile.exists() && diagLogFile.length() > DIAG_MAX_FILE_BYTES) {
                    try (FileWriter fw = new FileWriter(diagLogFile, false)) {
                        for (String row : diagRing) {
                            fw.write(row);
                            fw.write('\n');
                        }
                    }
                } else {
                    try (FileWriter fw = new FileWriter(diagLogFile, true)) {
                        fw.write(entry);
                        fw.write('\n');
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    public String exportDiagnosticLogText() {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("=== Native Android & Librespot Engine ===\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
          .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("State: running=").append(running)
          .append(" spircReady=").append(spircReady)
          .append(" oauth=").append(oauthInProgress)
          .append(" status=").append(lastStatus)
          .append(" bitrate=").append(activeBitrateKbps).append("k")
          .append(" focus=").append(hasAudioFocus)
          .append(" restarts=").append(consecutiveRestarts).append("\n");
        sb.append("Track: ").append(currentTrackName).append(" (").append(currentTrackId).append(")\n");
        sb.append("-----------------------------------------\n");
        synchronized (diagLock) {
            for (String row : diagRing) {
                sb.append(row).append('\n');
            }
        }
        return sb.toString();
    }

    public void clearDiagnosticLogs() {
        synchronized (diagLock) {
            diagRing.clear();
            try {
                if (diagLogFile != null && diagLogFile.exists()) {
                    diagLogFile.delete();
                }
            } catch (Exception ignored) { }
        }
    }

    void emitNativeErrorEvent(String code, String detail) {
        EngineListener l = listener;
        if (l == null) return;
        String safeDetail = detail != null && detail.length() > 280 ? detail.substring(0, 280) : (detail != null ? detail : "");
        String json = "{\"event\":\"native_error\","
            + "\"code\":\"" + jsonEscape(code) + "\","
            + "\"trackId\":\"" + jsonEscape(currentTrackId) + "\","
            + "\"message\":\"" + jsonEscape(safeDetail) + "\"}";
        try {
            l.onPlayerEvent(json);
        } catch (Exception ignored) { }
    }

    public void setListener(EngineListener listener) {
        this.listener = listener;
    }

    public static int normalizeBitrate(int kbps) {
        if (kbps <= 112) return 96;
        if (kbps <= 240) return 160;
        return 320;
    }

    public boolean isBinaryAvailable() {
        File bin = new File(appContext.getApplicationInfo().nativeLibraryDir, "liblibrespot.so");
        return bin.exists() && bin.length() > 100_000;
    }

    public synchronized boolean isRunning() {
        return running && process != null;
    }

    public String getStatus() {
        return lastStatus;
    }

    public int getActiveBitrateKbps() {
        return activeBitrateKbps;
    }

    public void notifyTrackLoading(String trackId) {
        if (trackId != null && !trackId.isEmpty()) {
            currentTrackId = trackId;
        }
        isTrackLoading = true;
        isTrackPlaying = false;
        basePositionMs = 0L;
        pcmBytesSinceBase = 0L;
        lastPcmWriteRealtimeMs = 0L;
    }

    /** Called from JS when user initiates a seek (before Spotify cloud confirms). */
    public void notifyTrackSeeked(long posMs) {
        basePositionMs = Math.max(0L, posMs);
        pcmBytesSinceBase = 0L;
        lastPcmWriteRealtimeMs = 0L;
        // Gate stale pre-seek PCM from the pipe until librespot emits __EVT__:seeked (1.8s failsafe)
        seekMuteUntilRealtimeMs = SystemClock.elapsedRealtime() + 1800L;
        pauseAndFlushAudio();
    }

    /** Called from LogPump when librespot confirms seek completed (__EVT__:seeked). */
    void onEngineSeekConfirmed(long posMs) {
        basePositionMs = Math.max(0L, posMs);
        pcmBytesSinceBase = 0L;
        lastPcmWriteRealtimeMs = SystemClock.elapsedRealtime();
        seekMuteUntilRealtimeMs = 0L;
        isTrackLoading = false;
        pauseAndFlushAudio();
        if (!explicitlyPaused) {
            isTrackPlaying = true;
            ensureAudioPlaying();
        }
    }

    public synchronized void start(String accessToken, int bitrateKbps) {
        int normalized = normalizeBitrate(bitrateKbps);
        if (accessToken != null && !accessToken.trim().isEmpty()) {
            this.lastAccessToken = accessToken.trim();
        }
        this.desiredRunning = true;
        this.consecutiveRestarts = 0;

        if (isRunning()) {
            if (normalized != activeBitrateKbps) {
                setBitrate(normalized, !isTrackPlaying);
            }
            return;
        }
        this.pendingBitrateKbps = 0;
        launchProcessLocked(normalized);
    }

    public synchronized void setBitrate(int bitrateKbps, boolean immediate) {
        int normalized = normalizeBitrate(bitrateKbps);
        if (oauthInProgress) {
            activeBitrateKbps = normalized;
            pendingBitrateKbps = 0;
            recordDiag("INFO", "Bitrate update (" + normalized + "k) deferred while OAuth is in progress");
            return;
        }
        if (!isRunning()) {
            activeBitrateKbps = normalized;
            pendingBitrateKbps = 0;
            emitStatus();
            return;
        }
        if (normalized == activeBitrateKbps) {
            pendingBitrateKbps = 0;
            emitStatus();
            return;
        }
        if (immediate || !isTrackPlaying) {
            Log.i(TAG, "Switching bitrate immediately: " + activeBitrateKbps + " -> " + normalized + " kbps");
            pendingBitrateKbps = 0;
            stopInternalLocked(false);
            launchProcessLocked(normalized);
        } else {
            Log.i(TAG, "Deferring bitrate switch until pause/idle: " + activeBitrateKbps + " -> " + normalized + " kbps");
            pendingBitrateKbps = normalized;
            emitStatus();
        }
    }

    public synchronized void onNetworkRestored() {
        if (!desiredRunning) return;
        consecutiveRestarts = 0;
        if (!isRunning() || (!spircReady && !oauthInProgress)) {
            Log.i(TAG, "Network restored (running=" + isRunning() + ", spircReady=" + spircReady + ") -> fresh librespot start");
            int target = pendingBitrateKbps > 0 ? pendingBitrateKbps : activeBitrateKbps;
            pendingBitrateKbps = 0;
            stopInternalLocked(false);
            launchProcessLocked(target);
        }
    }

    public synchronized void stop() {
        desiredRunning = false;
        pendingBitrateKbps = 0;
        stopInternalLocked(true);
    }

    public boolean isSpircReady() {
        return isRunning() && spircReady && !oauthInProgress;
    }

    private String getNetTransportLabel() {
        try {
            if (engineConnectivityManager == null) return "unknown";
            Network active = engineConnectivityManager.getActiveNetwork();
            if (active == null) return "none";
            NetworkCapabilities caps = engineConnectivityManager.getNetworkCapabilities(active);
            if (caps == null) return "unknown";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "cell";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "eth";
            return "other";
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private void markTtfaStart(String cleanCmd) {
        int pipe = cleanCmd.indexOf('|');
        String type = (pipe > 0 ? cleanCmd.substring(0, pipe) : cleanCmd).trim();
        ttfaCmdType = type;
        ttfaCmdSentAtMs = SystemClock.elapsedRealtime();
        ttfaLoadingAtMs = 0L;
        ttfaTrackChangedAtMs = 0L;
        ttfaPlayingAtMs = 0L;
        ttfaPreloadHit = false;
        ttfaDone = false;
    }

    void completeTtfaIfPending(long pcmNowMs) {
        if (ttfaDone || ttfaCmdSentAtMs <= 0L) return;
        ttfaDone = true;
        long total = Math.max(0L, pcmNowMs - ttfaCmdSentAtMs);
        long ipcToLoad = (ttfaLoadingAtMs >= ttfaCmdSentAtMs) ? (ttfaLoadingAtMs - ttfaCmdSentAtMs) : -1L;
        long loadToPcm = (ttfaLoadingAtMs > 0L && pcmNowMs >= ttfaLoadingAtMs)
            ? (pcmNowMs - ttfaLoadingAtMs) : -1L;
        long playToPcm = (ttfaPlayingAtMs > 0L && pcmNowMs >= ttfaPlayingAtMs)
            ? (pcmNowMs - ttfaPlayingAtMs) : -1L;
        String net = getNetTransportLabel();
        String trkName = currentTrackName != null ? currentTrackName : "";
        if (trkName.length() > 26) trkName = trkName.substring(0, 26);
        String summary = "native=" + total + "ms"
            + " ipc->load=" + (ipcToLoad >= 0 ? ipcToLoad + "ms" : "n/a")
            + " load->pcm=" + (loadToPcm >= 0 ? loadToPcm + "ms" : "n/a")
            + (playToPcm >= 0 ? (" play->pcm=" + playToPcm + "ms") : "")
            + " | cmd=" + ttfaCmdType
            + " preload=" + (ttfaPreloadHit ? "HIT" : "MISS")
            + " kbps=" + activeBitrateKbps
            + " net=" + net
            + (trkName.isEmpty() ? "" : (" trk=" + trkName));
        recordDiag("TTFA", summary);
        Log.i(TAG, "[TTFA] " + summary);
        emitPlayerEvent("ttfa", currentTrackId, total, Math.max(0L, ipcToLoad), summary, ttfaCmdType, net, "", "", "", "");
    }

    public boolean sendCommand(String cmdLine) {
        if (cmdLine == null || cmdLine.trim().isEmpty()) {
            return false;
        }
        String clean = cmdLine.replace("\r", "").replace("\n", "").trim();
        if ("TRANSFER_AWAY".equals(clean)) {
            explicitlyPaused = true;
            pendingReplayCmd = "";
            pendingReplaySavedAtMs = 0L;
            lastLoadCmd = "";
            lastLoadCmdAtMs = 0L;
            ttfaDone = true;
            long posNow = computeCurrentPositionMs();
            isTrackPlaying = false;
            isTrackLoading = false;
            pcmBytesSinceBase = 0L;
            lastPcmWriteRealtimeMs = 0L;
            pauseAndFlushAudio();
            syncNativeNotificationFromEngine(false, posNow);
            recordDiag("INFO", "TRANSFER_AWAY -> local engine standby (no auto-resume)");
            return true;
        }
        boolean isLoadCmd = clean.startsWith("LOAD_TRACKS|") || clean.startsWith("LOAD_CONTEXT|") || clean.startsWith("LOAD_RADIO|");
        if (!isSpircReady()) {
            if ("PAUSE".equals(clean)) {
                explicitlyPaused = true;
                pendingReplayCmd = "";
                return true;
            }
            if (isLoadCmd && desiredRunning && !oauthInProgress) {
                explicitlyPaused = false;
                lastLoadCmd = clean;
                lastLoadCmdAtMs = SystemClock.elapsedRealtime();
                pendingReplayCmd = clean;
                pendingReplaySavedAtMs = lastLoadCmdAtMs;
                recordDiag("INFO", "Queued playback command while reconnecting");
                Log.i(TAG, "[IPC QUEUED -> waiting Spirc] " + (clean.length() > 96 ? clean.substring(0, 96) + "..." : clean));
                if (!isRunning()) {
                    onNetworkRestored();
                }
                return true;
            }
            return false;
        }
        if (isLoadCmd) {
            explicitlyPaused = false;
            lastLoadCmd = clean;
            lastLoadCmdAtMs = SystemClock.elapsedRealtime();
            pendingReplayCmd = "";
            markTtfaStart(clean);
        } else if ("PLAY".equals(clean)) {
            explicitlyPaused = false;
            markTtfaStart(clean);
        } else if ("NEXT".equals(clean) || "PREV".equals(clean)) {
            explicitlyPaused = false;
            markTtfaStart(clean);
        } else if ("PAUSE".equals(clean)) {
            explicitlyPaused = true;
            pendingReplayCmd = "";
            ttfaDone = true;
        }
        synchronized (stdinLock) {
            if (stdinWriter == null) return false;
            try {
                stdinWriter.write(clean);
                stdinWriter.newLine();
                stdinWriter.flush();
                Log.i(TAG, "[IPC -> librespot] " + (clean.length() > 96 ? clean.substring(0, 96) + "..." : clean));
                return true;
            } catch (Exception e) {
                Log.w(TAG, "IPC write failed: " + e.getMessage());
                return false;
            }
        }
    }

    long computeCurrentPositionMs() {
        long now = SystemClock.elapsedRealtime();
        boolean pcmFlowing = isTrackPlaying && !isTrackLoading && pcmBytesSinceBase > 0L
            && (now - lastPcmWriteRealtimeMs) < 450L;
        if (pcmBytesSinceBase <= 0L) {
            return Math.max(0L, basePositionMs);
        }
        long sinceWrite = pcmFlowing ? Math.min(120L, Math.max(0L, now - lastPcmWriteRealtimeMs)) : 0L;
        long writtenMs = (pcmBytesSinceBase * 1000L) / BYTES_PER_SEC + sinceWrite;
        long pipelineLatencyMs = (audioTrackBufBytes * 1000L) / BYTES_PER_SEC + 30L + karaokeSeparator.getEffectiveLatencyMs();
        return Math.max(0L, basePositionMs + Math.max(0L, writtenMs - pipelineLatencyMs));
    }

    private String buildResumeCommand(String tid, long rawResumePos) {
        String cleanId = tid.startsWith("spotify:track:") ? tid.substring("spotify:track:".length()) : tid;
        String trackUri = "spotify:track:" + cleanId;
        boolean nearEnd = (currentDurationMs > 6_000L && rawResumePos >= currentDurationMs - 4_000L);
        long safePos = nearEnd ? Math.max(0L, currentDurationMs - 6_000L) : Math.max(0L, rawResumePos);

        pendingResumeSeekTrackId = "";
        pendingResumeSeekPosMs = 0L;

        if (lastLoadCmd != null && lastLoadCmd.startsWith("LOAD_CONTEXT|")) {
            String[] p = lastLoadCmd.split("\\|", -1);
            if (p.length >= 2 && !p[1].isEmpty()) {
                String shuf = p.length >= 5 ? p[4] : "";
                return "LOAD_CONTEXT|" + p[1] + "|" + trackUri + "|" + safePos + "|" + shuf;
            }
        } else if (lastLoadCmd != null && lastLoadCmd.startsWith("LOAD_TRACKS|")) {
            String[] p = lastLoadCmd.split("\\|", -1);
            if (p.length >= 2 && !p[1].isEmpty()) {
                String[] uris = p[1].split(",");
                int foundIdx = -1;
                for (int i = 0; i < uris.length; i++) {
                    String u = uris[i].trim();
                    if (u.equals(trackUri) || u.endsWith(":" + cleanId)) {
                        foundIdx = i;
                        break;
                    }
                }
                if (foundIdx >= 0) {
                    int startIdx = (nearEnd && foundIdx + 1 < uris.length) ? (foundIdx + 1) : foundIdx;
                    long startPos = (startIdx > foundIdx) ? 0L : safePos;
                    StringBuilder sb = new StringBuilder();
                    for (int i = startIdx; i < uris.length; i++) {
                        String u = uris[i].trim();
                        if (u.isEmpty()) continue;
                        if (sb.length() > 0) sb.append(',');
                        sb.append(u);
                    }
                    if (sb.length() > 0) {
                        return "LOAD_TRACKS|" + sb.toString() + "|" + startPos;
                    }
                }
            }
        } else if (lastLoadCmd != null && lastLoadCmd.startsWith("LOAD_RADIO|")) {
            // Preserve official Spotify Radio queue with exact seek position in a single atomic load!
            return "LOAD_RADIO|" + trackUri + "|" + safePos;
        }
        return "LOAD_TRACKS|" + trackUri + "|" + safePos;
    }

    void savePendingResumeIfPlaying(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (explicitlyPaused) return;
        if (pendingReplayCmd != null && !pendingReplayCmd.isEmpty() && (now - pendingReplaySavedAtMs) < 5_000L) {
            return;
        }
        long resumePos = computeCurrentPositionMs();
        if (!lastLoadCmd.isEmpty() && (now - lastLoadCmdAtMs) < 10_000L && resumePos <= 1_500L && isTrackLoading && !isTrackPlaying) {
            pendingReplayCmd = lastLoadCmd;
            pendingReplaySavedAtMs = now;
            Log.w(TAG, "Saved recent LOAD command to replay after " + reason);
            return;
        }
        if (!(isTrackPlaying || isTrackLoading)) return;
        String tid = currentTrackId == null ? "" : currentTrackId.trim();
        if (tid.isEmpty()) return;
        String cmd = buildResumeCommand(tid, resumePos);
        pendingReplayCmd = cmd;
        pendingReplaySavedAtMs = now;
        String modeTag = cmd.startsWith("LOAD_RADIO|") ? "radio" : (cmd.startsWith("LOAD_CONTEXT|") ? "context" : "tracks");
        recordDiag("INFO", "Saved auto-resume (" + reason + ", " + modeTag + ") at " + (resumePos / 1000L) + "s");
        Log.i(TAG, "Saved auto-resume after " + reason + " (" + modeTag + ") at " + resumePos + "ms");
    }

    void replayPendingResumeIfValid() {
        final String toReplay = pendingReplayCmd;
        final long savedAt = pendingReplaySavedAtMs;
        if (toReplay == null || toReplay.isEmpty()) return;
        pendingReplayCmd = "";
        pendingReplaySavedAtMs = 0L;
        if (explicitlyPaused) return;
        long ageMs = SystemClock.elapsedRealtime() - savedAt;
        if (ageMs > AUTO_RESUME_WINDOW_MS) {
            pendingResumeSeekTrackId = "";
            pendingResumeSeekPosMs = 0L;
            Log.i(TAG, "Discarding stale auto-resume command (" + (ageMs / 1000L) + "s old)");
            return;
        }
        recordDiag("INFO", "Spirc ready -> auto-resuming track (" + (ageMs / 1000L) + "s after drop)");
        Log.i(TAG, "Spirc reconnected -> replaying auto-resume command!");
        mainHandler.postDelayed(() -> {
            if (!explicitlyPaused && isSpircReady()) {
                sendCommand(toReplay);
            }
        }, 450L);
    }

    void scheduleFastReconnectIfOnline() {
        if (!desiredRunning || oauthInProgress) return;
        long now = SystemClock.elapsedRealtime();
        if ((now - lastAutoReconnectAtMs) < 6_000L) return;
        if (!hasActiveInternet()) return;
        lastAutoReconnectAtMs = now;
        mainHandler.postDelayed(() -> {
            if (desiredRunning && !spircReady && !oauthInProgress && hasActiveInternet()) {
                recordDiag("INFO", "Fast reconnect triggered while online");
                onNetworkRestored();
            }
        }, 1200L);
    }

    public void handleNotificationControl(String action, long seekMs) {
        if (action == null) return;
        Log.i(TAG, "Direct native notification control: " + action + " seekMs=" + seekMs + " spircReady=" + spircReady);
        if ("pause".equals(action)) {
            long pos = computeCurrentPositionMs();
            explicitlyPaused = true;
            isTrackPlaying = false;
            isTrackLoading = false;
            pendingReplayCmd = "";
            pendingReplaySavedAtMs = 0L;
            pendingResumeSeekTrackId = "";
            pendingResumeSeekPosMs = 0L;
            pauseAndFlushAudio();
            if (isSpircReady()) {
                sendCommand("PAUSE");
            }
            syncNativeNotificationFromEngine(false, pos);
            return;
        }
        if ("play".equals(action)) {
            explicitlyPaused = false;
            long pos = computeCurrentPositionMs();
            String tid = currentTrackId == null ? "" : currentTrackId.trim();
            if (isSpircReady()) {
                if (!sendCommand("PLAY") && !tid.isEmpty()) {
                    sendCommand(buildResumeCommand(tid, pos));
                }
            } else {
                if (!tid.isEmpty()) {
                    pendingReplayCmd = buildResumeCommand(tid, pos);
                    pendingReplaySavedAtMs = SystemClock.elapsedRealtime();
                }
                desiredRunning = true;
                onNetworkRestored();
            }
            return;
        }
        if ("next".equals(action)) {
            explicitlyPaused = false;
            if (isSpircReady()) sendCommand("NEXT");
            return;
        }
        if ("prev".equals(action)) {
            explicitlyPaused = false;
            if (isSpircReady()) sendCommand("PREV");
            return;
        }
        if ("seek".equals(action) && seekMs >= 0L) {
            if (isSpircReady()) sendCommand("SEEK|" + seekMs);
        }
    }

    private void stopInternalLocked(boolean notify) {
        if (isTrackPlaying) {
            syncNativeNotificationFromEngine(false, computeCurrentPositionMs());
        }
        running = false;
        spircReady = false;
        isTrackPlaying = false;
        isTrackLoading = false;
        explicitlyPaused = false;
        pausedByTransientFocusLoss = false;

        synchronized (stdinLock) {
            if (stdinWriter != null) {
                try { stdinWriter.close(); } catch (Exception ignored) { }
                stdinWriter = null;
            }
        }

        Process p = process;
        process = null;
        if (p != null) {
            try { p.destroy(); } catch (Exception ignored) { }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && p.isAlive()) {
                    p.destroyForcibly();
                }
            } catch (Exception ignored) { }
        }

        AudioTrack at = audioTrack;
        audioTrack = null;
        if (at != null) {
            try { at.setVolume(0.0f); } catch (Exception ignored) { }
            try { at.pause(); } catch (Exception ignored) { }
            try { at.flush(); } catch (Exception ignored) { }
            try { at.release(); } catch (Exception ignored) { }
        }

        abandonAudioFocus();
        lastStatus = "stopped";
        if (notify) emitStatus();
    }

    private void launchProcessLocked(int bitrateKbps) {
        File bin = new File(appContext.getApplicationInfo().nativeLibraryDir, "liblibrespot.so");
        if (!bin.exists()) {
            lastStatus = "error: binary not found";
            Log.e(TAG, "librespot binary missing at " + bin.getAbsolutePath());
            emitStatus();
            return;
        }

        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        File credsFile = new File(cacheDir, "credentials.json");
        boolean hasCachedCredentials = credsFile.exists() && credsFile.length() > 30;
        if (!hasCachedCredentials) {
            startOAuthBootstrapLocked(bitrateKbps);
            return;
        }

        File onEventScript = new File(cacheDir, "onevent.sh");
        try {
            FileWriter fw = new FileWriter(onEventScript, false);
            fw.write("#!/system/bin/sh\n");
            fw.write("COVER=$(printf '%s' \"$COVERS\" | sed -n '1p' | tr '\\r\\n|' '   ')\n");
            fw.write("ART=$(printf '%s' \"$ARTISTS\" | tr '\\r' ' ' | tr '\\n' '~' | sed 's/~$//; s/~/, /g' | tr '|' ' ')\n");
            fw.write("NAME_C=$(printf '%s' \"$NAME\" | tr '\\r\\n|' '   ')\n");
            fw.write("ALBUM_C=$(printf '%s' \"$ALBUM\" | tr '\\r\\n|' '   ')\n");
            fw.write("echo \"__EVT__:${PLAYER_EVENT}|${TRACK_ID}|${POSITION_MS}|${DURATION_MS}|${NAME_C}|${ART}|${ALBUM_C}|${COVER}|${SHUFFLE}|${REPEAT}|${REPEAT_TRACK}\" >&2\n");
            fw.close();
            onEventScript.setExecutable(true);
        } catch (Exception e) {
            Log.w(TAG, "Failed writing onevent.sh: " + e.getMessage());
        }

        activeBitrateKbps = normalizeBitrate(bitrateKbps);

        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("--name");             cmd.add(DEVICE_NAME);
        cmd.add("--device-type");      cmd.add("smartphone");
        cmd.add("--backend");          cmd.add("pipe");
        cmd.add("--format");           cmd.add("S16");
        cmd.add("--bitrate");          cmd.add(String.valueOf(activeBitrateKbps));
        cmd.add("--cache");            cmd.add(cacheDir.getAbsolutePath());
        cmd.add("--cache-size-limit"); cmd.add(CACHE_SIZE_LIMIT);
        cmd.add("--initial-volume");   cmd.add("100");
        cmd.add("--autoplay");         cmd.add("on");
        cmd.add("--disable-discovery");
        cmd.add("--onevent");          cmd.add("__STDERR__");

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cacheDir);
            pb.environment().put("HOME", appContext.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", cacheDir.getAbsolutePath());
            pb.environment().put("TMP", cacheDir.getAbsolutePath());
            pb.environment().put("TEMP", cacheDir.getAbsolutePath());
            pb.environment().put("RUST_LOG", "info");

            process = pb.start();
            synchronized (stdinLock) {
                stdinWriter = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(process.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8)
                );
            }
            running = true;
            spircReady = false;
            explicitlyPaused = false;
            isTrackPlaying = false;
            isTrackLoading = false;
            lastStatus = "starting";

            startAudioTrack();
            startPcmPump(process.getInputStream());
            startLogPump(process.getErrorStream());
            Log.i(TAG, "librespot started (bitrate=" + activeBitrateKbps + "kbps, cachedCreds=" + hasCachedCredentials + ")");
            emitStatus();
        } catch (Exception e) {
            lastStatus = "error: " + e.getMessage();
            Log.e(TAG, "Failed to start librespot", e);
            stopInternalLocked(true);
        }
    }

    /**
     * One-time native Spotify OAuth bootstrap using librespot's built-in PKCE flow.
     * Opens the Spotify consent URL in the device browser; once approved, librespot
     * persists reusable login5-compatible credentials in cacheDir/credentials.json
     * and we immediately switch to normal PCM playback mode.
     */
    private void startOAuthBootstrapLocked(int bitrateKbps) {
        if (oauthInProgress) {
            if (process != null && process.isAlive()) {
                recordDiag("INFO", "OAuth bootstrap already running; ignoring duplicate request");
                return;
            }
            recordDiag("WARN", "OAuth flag was stuck with dead process; resetting");
            oauthInProgress = false;
        }
        File bin = new File(appContext.getApplicationInfo().nativeLibraryDir, "liblibrespot.so");
        if (!bin.exists()) {
            recordDiag("ERR", "OAuth aborted: liblibrespot.so missing at " + bin.getAbsolutePath());
            return;
        }

        if (process != null && process.isAlive()) {
            recordDiag("WARN", "Destroying previous librespot process before OAuth bootstrap");
            try { process.destroy(); } catch (Exception ignored) { }
        }

        oauthInProgress = true;
        activeBitrateKbps = normalizeBitrate(bitrateKbps);
        lastStatus = "needs_auth";
        emitStatus();
        recordDiag("INFO", "OAuth bootstrap starting (port=8898, bitrate=" + activeBitrateKbps + "k)");

        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("--name");             cmd.add(DEVICE_NAME);
        cmd.add("--device-type");      cmd.add("smartphone");
        cmd.add("--backend");          cmd.add("pipe");
        cmd.add("--bitrate");          cmd.add(String.valueOf(activeBitrateKbps));
        cmd.add("--cache");            cmd.add(cacheDir.getAbsolutePath());
        cmd.add("--enable-oauth");
        cmd.add("--oauth-port");       cmd.add("8898");
        cmd.add("--disable-discovery");

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cacheDir);
            pb.environment().put("HOME", appContext.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", cacheDir.getAbsolutePath());
            pb.environment().put("RUST_LOG", "info");
            Process authProc = pb.start();
            process = authProc;
            running = true;

            // Read stdout for "Browse to: https://..." and open browser
            new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(authProc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Log.i(TAG, "[OAuth stdout] " + line);
                        int idx = line.indexOf("https://accounts.spotify.com/");
                        if (idx >= 0) {
                            String url = line.substring(idx).trim();
                            recordDiag("INFO", "[OAuth stdout] Received Spotify authorize URL (len=" + url.length() + ")");
                            openAuthUrlInBrowser(url);
                            break;
                        } else {
                            recordDiag("INFO", "[OAuth stdout] " + line);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "OAuth stdout reader ended: " + e.getMessage());
                    recordDiag("WARN", "OAuth stdout reader ended: " + e.getMessage());
                }
            }, "spotiecho-oauth-out").start();

            // Monitor stderr until credentials.json is saved & authenticated, then restart in PCM mode
            new Thread(() -> {
                boolean authed = false;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(authProc.getErrorStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Log.i(TAG, "[OAuth] " + line);
                        String low = line.toLowerCase(java.util.Locale.US);
                        String lvl = (low.contains("error") || low.contains("failed") || low.contains("panicked"))
                            ? "ERR"
                            : (low.contains("warn") ? "WARN" : "INFO");
                        recordDiag(lvl, "[OAuth] " + line);
                        if (line.contains("Authenticated as")) {
                            authed = true;
                            // Wait briefly for credentials.json flush to disk
                            try { Thread.sleep(600); } catch (InterruptedException ignored) { }
                            break;
                        }
                    }
                } catch (Exception e) {
                    recordDiag("WARN", "OAuth stderr reader ended: " + e.getMessage());
                }
                int exitCode = -999;
                if (!authProc.isAlive()) {
                    try { exitCode = authProc.exitValue(); } catch (Exception ignored) { }
                }
                File credsFile = new File(cacheDir, "credentials.json");
                recordDiag(
                    authed ? "INFO" : "WARN",
                    "OAuth ended: authed=" + authed
                        + " exit=" + (exitCode == -999 ? "alive" : exitCode)
                        + " creds=" + (credsFile.exists() ? (credsFile.length() + "B") : "missing")
                );
                synchronized (MobileLibrespotEngine.this) {
                    oauthInProgress = false;
                    stopInternalLocked(false);
                    if (authed && desiredRunning) {
                        Log.i(TAG, "OAuth bootstrap succeeded! Launching native PCM engine...");
                        recordDiag("INFO", "OAuth bootstrap succeeded; launching PCM engine");
                        MainActivity.dismissInAppOAuthDialog();
                        consecutiveRestarts = 0;
                        launchProcessLocked(activeBitrateKbps);
                        bringAppToForeground();
                    }
                }
            }, "spotiecho-oauth-err").start();
        } catch (Exception e) {
            oauthInProgress = false;
            lastStatus = "error: " + e.getMessage();
            Log.e(TAG, "OAuth bootstrap failed", e);
            recordDiag("ERR", "OAuth bootstrap failed: " + e.getMessage());
            emitStatus();
        }
    }

    private void bringAppToForeground() {
        mainHandler.post(() -> {
            try {
                android.content.Intent i = new android.content.Intent(appContext, MainActivity.class);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP | android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                appContext.startActivity(i);
            } catch (Exception e) {
                recordDiag("WARN", "bringAppToForeground failed: " + e.getMessage());
            }
        });
    }

    private void openAuthUrlInBrowser(String url) {
        if (MainActivity.showInAppOAuthDialog(url, this)) {
            return;
        }
        openAuthUrlExternally(url);
    }

    void openAuthUrlExternally(String url) {
        mainHandler.post(() -> {
            android.net.Uri uri = android.net.Uri.parse(url);
            // Prefer Chrome when installed: Samsung Internet often stalls on Spotify OAuth -> 127.0.0.1 redirects.
            try {
                android.content.Intent chromeIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW, uri);
                chromeIntent.setPackage("com.android.chrome");
                chromeIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                if (chromeIntent.resolveActivity(appContext.getPackageManager()) != null) {
                    appContext.startActivity(chromeIntent);
                    Log.i(TAG, "Opened Spotify native engine OAuth URL in Chrome");
                    recordDiag("INFO", "Opened OAuth URL in com.android.chrome");
                    return;
                }
            } catch (Exception e) {
                recordDiag("WARN", "Chrome OAuth launch failed, falling back: " + e.getMessage());
            }
            try {
                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW, uri);
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                android.content.ComponentName target = intent.resolveActivity(appContext.getPackageManager());
                appContext.startActivity(intent);
                String pkg = target != null ? target.getPackageName() : "default";
                Log.i(TAG, "Opened Spotify native engine OAuth URL in browser: " + pkg);
                recordDiag("INFO", "Opened OAuth URL in browser: " + pkg);
            } catch (Exception e) {
                Log.e(TAG, "Failed to open OAuth URL in browser", e);
                recordDiag("ERR", "Failed to open OAuth URL in browser: " + e.getMessage());
            }
        });
    }

    synchronized void handleInvalidCredentials() {
        File credsFile = new File(cacheDir, "credentials.json");
        if (credsFile.exists()) {
            Log.w(TAG, "Removing invalid/incompatible credentials.json and switching to OAuth bootstrap");
            //noinspection ResultOfMethodCallIgnored
            credsFile.delete();
        }
        credentialsVerified = false;
    }

    private void startAudioTrack() {
        int minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        );
        audioTrackBufBytes = Math.max(minBuf * 4, 65536);
        audioTrack = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAudioFormat(new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build())
            .setBufferSizeInBytes(audioTrackBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
        audioTrack.setVolume(isDucked ? 0.22f : 1.0f);
    }

    private void applyAudioTrackGain(float gain) {
        AudioTrack at = audioTrack;
        if (at != null) {
            try {
                at.setVolume(gain);
            } catch (Exception ignored) { }
        }
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        if (hasAudioFocus) return true;
        try {
            int res;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusListener, mainHandler)
                    .build();
                res = audioManager.requestAudioFocus(audioFocusRequest);
            } else {
                //noinspection deprecation
                res = audioManager.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                );
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            return hasAudioFocus;
        } catch (Exception e) {
            Log.w(TAG, "requestAudioFocus failed: " + e.getMessage());
            return true;
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || !hasAudioFocus) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
                audioManager.abandonAudioFocusRequest(audioFocusRequest);
            } else {
                //noinspection deprecation
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) { }
        hasAudioFocus = false;
        isDucked = false;
    }

    void pauseAndFlushAudio() {
        AudioTrack at = audioTrack;
        if (at != null) {
            try {
                if (at.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    // Brief micro-mute ramp prevents audible click/pop on pause/skip
                    at.setVolume(0.0f);
                    try { Thread.sleep(16); } catch (InterruptedException ignored) { }
                    at.pause();
                }
                at.flush();
            } catch (Exception ignored) { }
        }
    }

    void ensureAudioPlaying() {
        requestAudioFocus();
        AudioTrack at = audioTrack;
        if (at != null) {
            try {
                if (at.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                    at.setVolume(isDucked ? 0.22f : 1.0f);
                    at.play();
                }
            } catch (Exception ignored) { }
        }
    }

    void applyPendingBitrateIfIdle() {
        int next = pendingBitrateKbps;
        if (next > 0 && next != activeBitrateKbps && !isTrackPlaying) {
            mainHandler.post(() -> setBitrate(next, true));
        }
    }

    void scheduleWatchdogRestartIfNeeded() {
        if (!desiredRunning) return;
        if (consecutiveRestarts >= 5) {
            Log.w(TAG, "Max consecutive restarts reached; waiting for next token/network event");
            return;
        }
        consecutiveRestarts++;
        long delayMs = Math.min(15000L, 1500L * consecutiveRestarts);
        Log.i(TAG, "Scheduling librespot watchdog restart #" + consecutiveRestarts + " in " + delayMs + "ms");
        mainHandler.postDelayed(() -> {
            synchronized (MobileLibrespotEngine.this) {
                if (desiredRunning && !isRunning()) {
                    int target = pendingBitrateKbps > 0 ? pendingBitrateKbps : activeBitrateKbps;
                    pendingBitrateKbps = 0;
                    launchProcessLocked(target);
                }
            }
        }, delayMs);
    }

    private void startPcmPump(final InputStream pcm) {
        pcmThread = new Thread(new PcmPump(this, pcm), "spotiecho-pcm");
        pcmThread.setPriority(Thread.MAX_PRIORITY);
        pcmThread.start();
    }

    private void startLogPump(final InputStream err) {
        logThread = new Thread(new LogPump(this, err), "spotiecho-log");
        logThread.setDaemon(true);
        logThread.start();
    }

    private void emitStatus() {
        EngineListener l = listener;
        if (l != null) {
            try {
                l.onStatusChanged(getStatusJson());
            } catch (Exception ignored) { }
        }
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c >= 0x20) sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    void emitPlayerEvent(
        String event,
        String trackId,
        long posMs,
        long durMs,
        String name,
        String artist,
        String album,
        String cover,
        String shuffle,
        String repeat,
        String repeatTrack
    ) {
        EngineListener l = listener;
        if (l == null) return;
        String json = "{\"event\":\"" + jsonEscape(event) + "\","
            + "\"trackId\":\"" + jsonEscape(trackId) + "\","
            + "\"positionMs\":" + Math.max(0L, posMs) + ","
            + "\"durationMs\":" + Math.max(0L, durMs) + ","
            + "\"name\":\"" + jsonEscape(name) + "\","
            + "\"artist\":\"" + jsonEscape(artist) + "\","
            + "\"album\":\"" + jsonEscape(album) + "\","
            + "\"cover\":\"" + jsonEscape(cover) + "\","
            + "\"shuffle\":\"" + jsonEscape(shuffle) + "\","
            + "\"repeat\":\"" + jsonEscape(repeat) + "\","
            + "\"repeatTrack\":\"" + jsonEscape(repeatTrack) + "\","
            + "\"bitrate\":" + activeBitrateKbps + "}";
        try {
            l.onPlayerEvent(json);
        } catch (Exception ignored) { }
    }

    void emitCanvasEvent(String trackId, String canvasUrl) {
        EngineListener l = listener;
        if (l == null) return;
        String json = "{\"event\":\"canvas\","
            + "\"trackId\":\"" + jsonEscape(trackId) + "\","
            + "\"canvasUrl\":\"" + jsonEscape(canvasUrl) + "\"}";
        try {
            l.onPlayerEvent(json);
        } catch (Exception ignored) { }
    }

    void syncNativeNotificationFromEngine(boolean playing, long posMs) {
        if (currentTrackName == null || currentTrackName.isEmpty()) return;
        try {
            android.content.Intent intent = new android.content.Intent(appContext, PlaybackNotificationService.class);
            intent.setAction(PlaybackNotificationService.ACTION_UPDATE);
            intent.putExtra(PlaybackNotificationService.EXTRA_TITLE, currentTrackName);
            intent.putExtra(PlaybackNotificationService.EXTRA_ARTIST, currentTrackArtist != null ? currentTrackArtist : "SpotiEcho");
            intent.putExtra(PlaybackNotificationService.EXTRA_ALBUM, currentTrackAlbum != null ? currentTrackAlbum : "");
            intent.putExtra(PlaybackNotificationService.EXTRA_COVER_URL, currentTrackCover != null ? currentTrackCover : "");
            intent.putExtra(PlaybackNotificationService.EXTRA_IS_PLAYING, playing);
            intent.putExtra(PlaybackNotificationService.EXTRA_DURATION_MS, currentDurationMs);
            intent.putExtra(PlaybackNotificationService.EXTRA_POSITION_MS, Math.max(0L, posMs));
            if (playing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !PlaybackNotificationService.isRunningInForeground()) {
                androidx.core.content.ContextCompat.startForegroundService(appContext, intent);
            } else {
                appContext.startService(intent);
            }
        } catch (Exception ignored) { }
    }

    public long getAudioCacheSizeBytes() {
        File filesDir = new File(cacheDir, "files");
        return computeDirSize(filesDir);
    }

    public long clearAudioCache() {
        File filesDir = new File(cacheDir, "files");
        long before = computeDirSize(filesDir);
        deleteChildren(filesDir);
        emitStatus();
        return before;
    }

    private static long computeDirSize(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long sum = 0L;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File f : children) {
                sum += computeDirSize(f);
            }
        }
        return sum;
    }

    private static void deleteChildren(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) {
                deleteChildren(f);
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    public String getPlaybackClockJson() {
        long now = SystemClock.elapsedRealtime();
        boolean pcmFlowing = isTrackPlaying && !isTrackLoading && pcmBytesSinceBase > 0L
            && (now - lastPcmWriteRealtimeMs) < 450L;
        long posMs;
        if (pcmBytesSinceBase <= 0L) {
            posMs = basePositionMs;
        } else {
            long sinceWrite = pcmFlowing ? Math.min(120L, Math.max(0L, now - lastPcmWriteRealtimeMs)) : 0L;
            long writtenMs = (pcmBytesSinceBase * 1000L) / BYTES_PER_SEC + sinceWrite;
            long pipelineLatencyMs = (audioTrackBufBytes * 1000L) / BYTES_PER_SEC + 30L + karaokeSeparator.getEffectiveLatencyMs();
            posMs = basePositionMs + Math.max(0L, writtenMs - pipelineLatencyMs);
        }
        String safeTrack = currentTrackId == null ? "" : currentTrackId.replace("\"", "");
        return "{\"trackId\":\"" + safeTrack + "\","
            + "\"posMs\":" + posMs + ","
            + "\"flowing\":" + pcmFlowing + ","
            + "\"loading\":" + isTrackLoading + ","
            + "\"playing\":" + isTrackPlaying + "}";
    }

    public String getStatusJson() {
        String safeStatus = lastStatus == null ? "" : lastStatus.replace("\"", "'").replace("\n", " ");
        return "{\"running\":" + isRunning() + ","
            + "\"available\":" + isBinaryAvailable() + ","
            + "\"status\":\"" + safeStatus + "\","
            + "\"bitrate\":" + activeBitrateKbps + ","
            + "\"pendingBitrate\":" + pendingBitrateKbps + ","
            + "\"cacheBytes\":" + getAudioCacheSizeBytes() + ","
            + "\"deviceName\":\"" + DEVICE_NAME + "\"}";
    }

    private static class PcmPump implements Runnable {
        private final MobileLibrespotEngine engine;
        private final InputStream in;

        PcmPump(MobileLibrespotEngine engine, InputStream in) {
            this.engine = engine;
            this.in = in;
        }

        @Override
        public void run() {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Exception ignored) { }
            byte[] buf = new byte[8192];
            int[] processedLen = new int[1];
            int carry = 0;
            try {
                int n;
                while (engine.running && (n = in.read(buf, carry, buf.length - carry)) > 0) {
                    int total = carry + n;
                    if (total < 1024) {
                        carry = total;
                        continue;
                    }
                    // Keep frames strictly aligned (4 bytes per stereo S16LE frame) EVEN when discarding!
                    int aligned = total - (total % 4);
                    int nextCarry = total - aligned;
                    boolean skipOutput = engine.explicitlyPaused
                        || (engine.seekMuteUntilRealtimeMs > 0L && SystemClock.elapsedRealtime() < engine.seekMuteUntilRealtimeMs);

                    if (!skipOutput) {
                        if (engine.seekMuteUntilRealtimeMs > 0L) {
                            engine.seekMuteUntilRealtimeMs = 0L;
                            engine.karaokeSeparator.reset();
                        }
                        engine.ensureAudioPlaying();
                        AudioTrack at = engine.audioTrack;
                        if (at == null) break;

                        byte[] outBuf = engine.karaokeSeparator.processPcmS16LE(buf, aligned, processedLen);
                        int outBytes = processedLen[0];

                        int off = 0;
                        while (off < outBytes && engine.running && !engine.explicitlyPaused) {
                            int w = at.write(outBuf, off, outBytes - off);
                            if (w <= 0) break;
                            off += w;
                            if (engine.explicitlyPaused) break;
                            engine.pcmBytesSinceBase += w;
                            long pcmNow = SystemClock.elapsedRealtime();
                            engine.lastPcmWriteRealtimeMs = pcmNow;
                            engine.isTrackLoading = false;
                            engine.isTrackPlaying = true;
                            if (!engine.ttfaDone && (engine.ttfaTrackChangedAtMs > 0L || engine.ttfaPlayingAtMs > 0L || "PLAY".equals(engine.ttfaCmdType))) {
                                engine.completeTtfaIfPending(pcmNow);
                            }
                        }
                    }

                    carry = nextCarry;
                    if (carry > 0) {
                        System.arraycopy(buf, aligned, buf, 0, carry);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "PCM pump ended: " + e.getMessage());
            }
            Log.i(TAG, "librespot PCM stream closed");
            boolean wasDesired = engine.desiredRunning;
            engine.running = false;
            engine.isTrackPlaying = false;
            if (!engine.lastStatus.startsWith("error:")) {
                engine.lastStatus = "stopped";
            }
            engine.emitStatus();
            if (wasDesired) {
                engine.scheduleWatchdogRestartIfNeeded();
            }
        }
    }

    private static class LogPump implements Runnable {
        private final MobileLibrespotEngine engine;
        private final InputStream in;

        LogPump(MobileLibrespotEngine engine, InputStream in) {
            this.engine = engine;
            this.in = in;
        }

        private static long parseLongSafe(String s, long fallback) {
            if (s == null || s.isEmpty()) return fallback;
            try {
                return Long.parseLong(s.trim());
            } catch (Exception e) {
                return fallback;
            }
        }

        @Override
        public void run() {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in));
                String line;
                while ((line = r.readLine()) != null) {
                    Log.i(TAG, line);
                    if (line.startsWith("__EVT__:")) {
                        String[] parts = line.substring(8).split("\\|", -1);
                        String evt = parts.length > 0 ? parts[0] : "";
                        String trk = parts.length > 1 ? parts[1] : "";
                        String posStr = parts.length > 2 ? parts[2] : "";
                        String durStr = parts.length > 3 ? parts[3] : "";
                        String name = parts.length > 4 ? parts[4].trim() : "";
                        String artist = parts.length > 5 ? parts[5].trim() : "";
                        String album = parts.length > 6 ? parts[6].trim() : "";
                        String cover = parts.length > 7 ? parts[7].trim() : "";
                        String shuffle = parts.length > 8 ? parts[8].trim() : "";
                        String repeat = parts.length > 9 ? parts[9].trim() : "";
                        String repeatTrack = parts.length > 10 ? parts[10].trim() : "";

                        if ("preload_next".equals(evt) || "preloading".equals(evt)) {
                            continue;
                        } else if ("canvas".equals(evt)) {
                            String canvasUrl = parts.length > 2 ? parts[2].trim() : "";
                            engine.emitCanvasEvent(trk, canvasUrl);
                        } else if ("loading".equals(evt)) {
                            if (!engine.isTrackPlaying || (SystemClock.elapsedRealtime() - engine.lastPcmWriteRealtimeMs) > 1000L) {
                                engine.notifyTrackLoading(trk);
                            }
                            engine.emitPlayerEvent(evt, trk, 0L, 0L, "", "", "", "", "", "", "");
                        } else if ("track_changed".equals(evt)) {
                            engine.karaokeSeparator.reset();
                            if (!engine.ttfaDone && engine.ttfaTrackChangedAtMs == 0L) {
                                engine.ttfaTrackChangedAtMs = SystemClock.elapsedRealtime();
                            }
                            if (!trk.isEmpty()) engine.currentTrackId = trk;
                            if (!name.isEmpty()) engine.currentTrackName = name;
                            if (!artist.isEmpty()) engine.currentTrackArtist = artist;
                            if (!album.isEmpty()) engine.currentTrackAlbum = album;
                            if (!cover.isEmpty()) engine.currentTrackCover = cover;
                            long dur = parseLongSafe(durStr, engine.currentDurationMs);
                            if (dur > 0L) engine.currentDurationMs = dur;

                            engine.explicitlyPaused = false;
                            engine.ensureAudioPlaying();
                            engine.basePositionMs = 0L;
                            engine.pcmBytesSinceBase = 0L;
                            engine.isTrackLoading = false;
                            engine.isTrackPlaying = true;
                            engine.syncNativeNotificationFromEngine(true, 0L);
                            engine.emitPlayerEvent(evt, engine.currentTrackId, 0L, engine.currentDurationMs,
                                engine.currentTrackName, engine.currentTrackArtist, engine.currentTrackAlbum,
                                engine.currentTrackCover, shuffle, repeat, repeatTrack);
                        } else if ("playing".equals(evt)) {
                            if (!engine.ttfaDone && engine.ttfaPlayingAtMs == 0L) {
                                engine.ttfaPlayingAtMs = SystemClock.elapsedRealtime();
                            }
                            boolean trackChanged = false;
                            if (!trk.isEmpty() && !trk.equals(engine.currentTrackId)) {
                                engine.currentTrackId = trk;
                                trackChanged = true;
                            }
                            engine.explicitlyPaused = false;
                            engine.ensureAudioPlaying();
                            long pos = parseLongSafe(posStr, 0L);
                            long curComputed = engine.basePositionMs + (engine.pcmBytesSinceBase * 1000L) / BYTES_PER_SEC;
                            boolean initialZeroAfterTrackStart = (!trackChanged && pos == 0L && engine.basePositionMs == 0L
                                && curComputed > 0L && curComputed < 2500L);
                            if (trackChanged || (!initialZeroAfterTrackStart && Math.abs(pos - curComputed) > 350L)) {
                                engine.basePositionMs = pos;
                                engine.pcmBytesSinceBase = 0L;
                            }
                            engine.isTrackLoading = false;
                            engine.isTrackPlaying = true;
                            engine.syncNativeNotificationFromEngine(true, pos);
                            engine.emitPlayerEvent(evt, engine.currentTrackId, pos, engine.currentDurationMs,
                                engine.currentTrackName, engine.currentTrackArtist, engine.currentTrackAlbum,
                                engine.currentTrackCover, shuffle, repeat, repeatTrack);
                            String seekTid = engine.pendingResumeSeekTrackId;
                            long seekPos = engine.pendingResumeSeekPosMs;
                            if (seekTid != null && !seekTid.isEmpty() && seekPos > 2_000L
                                && (seekTid.equals(engine.currentTrackId) || engine.currentTrackId.endsWith(":" + seekTid))) {
                                engine.pendingResumeSeekTrackId = "";
                                engine.pendingResumeSeekPosMs = 0L;
                                if (Math.abs(pos - seekPos) > 2_500L) {
                                    final long targetSeek = seekPos;
                                    engine.recordDiag("INFO", "Restoring radio position after reconnect -> " + (targetSeek / 1000L) + "s");
                                    engine.mainHandler.postDelayed(() -> {
                                        if (!engine.explicitlyPaused && engine.isSpircReady()) {
                                            engine.sendCommand("SEEK|" + targetSeek);
                                        }
                                    }, 180L);
                                }
                            }
                        } else if ("paused".equals(evt)) {
                            long pos = parseLongSafe(posStr, engine.basePositionMs);
                            engine.explicitlyPaused = true;
                            engine.basePositionMs = pos;
                            engine.pcmBytesSinceBase = 0L;
                            engine.lastPcmWriteRealtimeMs = 0L;
                            engine.isTrackPlaying = false;
                            engine.isTrackLoading = false;
                            engine.pauseAndFlushAudio();
                            engine.syncNativeNotificationFromEngine(false, pos);
                            engine.emitPlayerEvent(evt, engine.currentTrackId, pos, engine.currentDurationMs,
                                engine.currentTrackName, engine.currentTrackArtist, engine.currentTrackAlbum,
                                engine.currentTrackCover, shuffle, repeat, repeatTrack);
                            engine.applyPendingBitrateIfIdle();
                        } else if ("seeked".equals(evt) || "position_correction".equals(evt)) {
                            if (!trk.isEmpty()) engine.currentTrackId = trk;
                            long pos = parseLongSafe(posStr, 0L);
                            engine.onEngineSeekConfirmed(pos);
                            engine.emitPlayerEvent(evt, engine.currentTrackId, pos, engine.currentDurationMs,
                                "", "", "", "", "", "", "");
                        } else if ("end_of_track".equals(evt)) {
                            // Gapless transition: librespot is already decoding the next track into the PCM pipe.
                            // Never set explicitlyPaused or flush AudioTrack here — doing so makes PcmPump discard
                            // 3-6s of the next track's opening PCM at CPU speed and permanently desyncs the clock!
                            // If the queue has no next track, librespot emits "stopped" immediately after.
                            engine.emitPlayerEvent(evt, engine.currentTrackId, 0L, engine.currentDurationMs,
                                "", "", "", "", "", "", "");
                        } else if ("stopped".equals(evt)) {
                            engine.explicitlyPaused = true;
                            engine.isTrackPlaying = false;
                            engine.isTrackLoading = false;
                            engine.pcmBytesSinceBase = 0L;
                            engine.lastPcmWriteRealtimeMs = 0L;
                            engine.pauseAndFlushAudio();
                            engine.syncNativeNotificationFromEngine(false, 0L);
                            engine.emitPlayerEvent(evt, engine.currentTrackId, 0L, engine.currentDurationMs,
                                "", "", "", "", "", "", "");
                            engine.applyPendingBitrateIfIdle();
                        } else if ("unavailable".equals(evt)) {
                            engine.recordDiag("ERR", "track_unavailable: " + trk);
                            engine.emitNativeErrorEvent("track_unavailable", "Track unavailable: " + trk);
                        } else if ("session_disconnected".equals(evt)) {
                            long posAtDrop = engine.computeCurrentPositionMs();
                            engine.spircReady = false;
                            boolean onlineNow = engine.hasActiveInternet();
                            engine.recordDiag("WARN", "session_disconnected (online=" + onlineNow + ")");
                            engine.emitNativeErrorEvent("session_disconnected", "Librespot session disconnected");
                            if (!onlineNow) {
                                // Genuine network outage while playing -> preserve position for resume once back online
                                engine.savePendingResumeIfPlaying("session_disconnected");
                            } else {
                                // Online session_disconnected typically means another Spotify Connect device took over playback:
                                // NEVER auto-resume or steal playback back! Reconnect Spirc quietly in standby.
                                engine.explicitlyPaused = true;
                                engine.pendingReplayCmd = "";
                                engine.pendingReplaySavedAtMs = 0L;
                                engine.lastLoadCmd = "";
                            }
                            if (engine.isTrackPlaying || engine.isTrackLoading) {
                                engine.isTrackPlaying = false;
                                engine.isTrackLoading = false;
                                engine.pauseAndFlushAudio();
                                engine.syncNativeNotificationFromEngine(false, posAtDrop);
                            }
                            engine.scheduleFastReconnectIfOnline();
                        } else if ("shuffle_changed".equals(evt) || "repeat_changed".equals(evt)) {
                            engine.emitPlayerEvent(evt, engine.currentTrackId, 0L, 0L,
                                "", "", "", "", shuffle, repeat, repeatTrack);
                        }
                        continue;
                    }

                    if (line.contains("INVALID_CREDENTIALS")) {
                        engine.recordDiag("ERR", line);
                        engine.emitNativeErrorEvent("invalid_credentials", line);
                        engine.lastStatus = "needs_auth";
                        engine.handleInvalidCredentials();
                        engine.emitStatus();
                    } else if (line.contains("Authenticated as")) {
                        engine.recordDiag("INFO", line);
                        engine.lastStatus = "ready";
                        engine.emitStatus();
                    } else if (line.contains("Connection to server closed")
                            || line.contains("Spirc shut down unexpectedly")
                            || line.contains("No address associated with hostname")) {
                        long posAtDrop = engine.computeCurrentPositionMs();
                        engine.recordDiag("WARN", line);
                        engine.emitNativeErrorEvent("connection_lost", line);
                        engine.spircReady = false;
                        engine.savePendingResumeIfPlaying("connection_lost");
                        if (line.contains("Spirc shut down unexpectedly") || line.contains("Connection to server closed")) {
                            if (engine.isTrackPlaying) {
                                engine.isTrackPlaying = false;
                                engine.isTrackLoading = false;
                                engine.pauseAndFlushAudio();
                                engine.syncNativeNotificationFromEngine(false, posAtDrop);
                            }
                            engine.scheduleFastReconnectIfOnline();
                        }
                    } else if (line.contains("active device is <>") || (line.contains("spirc") && line.contains("active device is") && !line.contains("unexpected"))) {
                        engine.consecutiveRestarts = 0;
                        engine.credentialsVerified = true;
                        engine.spircReady = true;
                        engine.replayPendingResumeIfValid();
                    } else if (line.contains("Spirc") || (line.contains("spirc") && !line.contains("ERROR") && !line.contains("error") && !line.contains("unexpected"))) {
                        engine.consecutiveRestarts = 0;
                        engine.credentialsVerified = true;
                        engine.spircReady = true;
                        engine.replayPendingResumeIfValid();
                    } else if (line.contains("Preload hit <")) {
                        if (!engine.ttfaDone) {
                            engine.ttfaPreloadHit = true;
                            if (engine.ttfaLoadingAtMs == 0L) {
                                engine.ttfaLoadingAtMs = SystemClock.elapsedRealtime();
                            }
                        }
                        engine.recordDiag("INFO", line);
                        engine.consecutiveRestarts = 0;
                        engine.credentialsVerified = true;
                        engine.spircReady = true;
                        engine.lastStatus = "playing";
                    } else if (line.contains("Loading <")) {
                        if (!engine.ttfaDone && engine.ttfaLoadingAtMs == 0L) {
                            engine.ttfaLoadingAtMs = SystemClock.elapsedRealtime();
                        }
                        engine.recordDiag("INFO", line);
                        engine.consecutiveRestarts = 0;
                        engine.credentialsVerified = true;
                        engine.spircReady = true;
                        engine.lastStatus = "playing";
                    } else if (line.contains("WARN")) {
                        engine.recordDiag("WARN", line);
                    } else if (line.contains("ERROR") || line.contains("error")) {
                        engine.recordDiag("ERR", line);
                        engine.emitNativeErrorEvent("librespot_error", line);
                        engine.lastStatus = "error: " + line;
                        engine.emitStatus();
                    }
                }
            } catch (Exception ignored) { }
        }
    }
}
