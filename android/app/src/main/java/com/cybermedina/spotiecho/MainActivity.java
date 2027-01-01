package com.cybermedina.spotiecho;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.HapticFeedbackConstants;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.splashscreen.SplashScreen;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;
import com.getcapacitor.BridgeWebViewClient;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends BridgeActivity {

    private static WeakReference<MainActivity> activeInstance = new WeakReference<>(null);
    private static volatile boolean activityInForeground = false;

    public static boolean isActivityInForeground() {
        MainActivity act = activeInstance.get();
        return activityInForeground && act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private volatile boolean webContentReady = false;
    private volatile boolean currentImmersive = false;
    private volatile boolean currentHideStatusBarOnly = false;
    private volatile boolean currentLightIcons = false;
    private volatile boolean isNetworkOffline = false;
    private volatile boolean isNetworkMetered = false;
    private volatile boolean isNetworkSaveData = false;
    private volatile boolean awaitingMicPermission = false;
    private volatile boolean devicesModalOpen = false;
    private volatile boolean remoteDeviceActive = false;
    private volatile int remoteDeviceVolumePct = 50;
    private volatile String currentNetworkJson = "{\"type\":\"unknown\",\"isMetered\":false,\"online\":true,\"saveData\":false,\"downstreamKbps\":0}";

    private ImageView resumeSnapshotView;
    private Bitmap resumeSnapshotBitmap;
    private long resumeVisualStateReqId = 100L;
    private Runnable snapshotHideFallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private OtaBundleManager otaManager;
    private NativeMediaDiskCache mediaCache;
    private MobileLibrespotEngine audioEngine;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile String cachedCellularNetType = "";
    private Object telephonyDisplayCallback = null;
    private Vibrator vibrator;
    private boolean hapticHasLowTick = false;
    private boolean hapticHasTick = false;
    private boolean hapticHasClick = false;
    private boolean hapticHasThud = false;
    private boolean hapticHasQuickRise = false;
    private AudioManager audioManager;
    private BroadcastReceiver volumeChangeReceiver;
    private boolean volumeReceiverRegistered = false;
    private volatile int lastPushedVolumePct = -1;
    private volatile long lastAppVolumeSetMs = 0L;
    private android.app.Dialog oauthDialog;
    private WebView oauthWebView;
    private static final int REQ_RECORD_AUDIO = 9201;
    private SpeechRecognizer speechRecognizer;
    private volatile boolean voiceListening = false;
    private volatile long lastVoiceRmsMs = 0L;
    private String pendingVoiceLang = "es-419";

    public static boolean showInAppOAuthDialog(final String url, final MobileLibrespotEngine engine) {
        final MainActivity act = activeInstance.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) return false;
        act.runOnUiThread(() -> {
            if (act.isFinishing() || act.isDestroyed()) return;
            act.dismissOAuthDialogInternal();
            try {
                android.app.Dialog dialog = new android.app.Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                android.widget.LinearLayout root = new android.widget.LinearLayout(act);
                root.setOrientation(android.widget.LinearLayout.VERTICAL);
                root.setBackgroundColor(0xFF121212);

                float dp = act.getResources().getDisplayMetrics().density;
                android.widget.LinearLayout header = new android.widget.LinearLayout(act);
                header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                header.setGravity(android.view.Gravity.CENTER_VERTICAL);
                header.setBackgroundColor(0xFF181818);
                int padH = (int) (14 * dp);
                int padV = (int) (10 * dp);
                header.setPadding(padH, (int) (36 * dp), padH, padV);

                android.widget.TextView title = new android.widget.TextView(act);
                title.setText("Autorizar audio nativo (Spotify)");
                title.setTextColor(0xFFFFFFFF);
                title.setTextSize(15f);
                title.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));
                header.addView(title);

                android.widget.TextView chromeBtn = new android.widget.TextView(act);
                chromeBtn.setText("Chrome");
                chromeBtn.setTextColor(0xFF1DB954);
                chromeBtn.setTextSize(14f);
                chromeBtn.setPadding((int) (10 * dp), (int) (6 * dp), (int) (14 * dp), (int) (6 * dp));
                chromeBtn.setOnClickListener(v -> {
                    if (engine != null) {
                        engine.recordDiag("INFO", "[OAuth WebView] User tapped external Chrome fallback");
                        engine.openAuthUrlExternally(url);
                    }
                    act.dismissOAuthDialogInternal();
                });
                header.addView(chromeBtn);

                android.widget.TextView closeBtn = new android.widget.TextView(act);
                closeBtn.setText("✕");
                closeBtn.setTextColor(0xFFCCCCCC);
                closeBtn.setTextSize(18f);
                closeBtn.setPadding((int) (8 * dp), (int) (4 * dp), (int) (4 * dp), (int) (4 * dp));
                closeBtn.setOnClickListener(v -> {
                    if (engine != null) engine.recordDiag("INFO", "[OAuth WebView] User dismissed OAuth dialog");
                    act.dismissOAuthDialogInternal();
                });
                header.addView(closeBtn);
                root.addView(header, new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ));

                WebView wv = new WebView(act);
                WebSettings ws = wv.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setDatabaseEnabled(true);
                ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                ws.setSupportMultipleWindows(false);
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(wv, true);

                wv.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                        String u = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
                        if (u.startsWith("http://127.0.0.1:8898/")) {
                            if (engine != null) engine.recordDiag("INFO", "[OAuth WebView] Redirecting to 127.0.0.1:8898 callback");
                            return false;
                        }
                        return false;
                    }

                    @Override
                    public void onPageStarted(WebView view, String pageUrl, android.graphics.Bitmap favicon) {
                        if (pageUrl != null && pageUrl.startsWith("http://127.0.0.1:8898/")) {
                            if (engine != null) engine.recordDiag("INFO", "[OAuth WebView] Callback page started on 127.0.0.1:8898");
                        }
                    }

                    @Override
                    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                        if (request != null && request.isForMainFrame() && engine != null) {
                            String u = request.getUrl() != null ? request.getUrl().toString() : "";
                            String desc = (error != null && error.getDescription() != null) ? error.getDescription().toString() : "unknown";
                            int code = error != null ? error.getErrorCode() : 0;
                            engine.recordDiag("ERR", "[OAuth WebView] Load error (" + code + ") " + desc + " url=" + (u.length() > 80 ? u.substring(0, 80) : u));
                        }
                    }
                });

                root.addView(wv, new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                ));

                dialog.setContentView(root);
                dialog.setCancelable(true);
                dialog.setOnDismissListener(d -> {
                    if (act.oauthWebView != null) {
                        try { act.oauthWebView.destroy(); } catch (Exception ignored) { }
                        act.oauthWebView = null;
                    }
                    act.oauthDialog = null;
                });

                act.oauthDialog = dialog;
                act.oauthWebView = wv;
                dialog.show();
                wv.loadUrl(url);
                if (engine != null) engine.recordDiag("INFO", "[OAuth WebView] Opened in-app Spotify OAuth dialog");
            } catch (Exception e) {
                if (engine != null) {
                    engine.recordDiag("ERR", "[OAuth WebView] Failed to open dialog: " + e.getMessage());
                    engine.openAuthUrlExternally(url);
                }
            }
        });
        return true;
    }

    public static void dismissInAppOAuthDialog() {
        final MainActivity act = activeInstance.get();
        if (act == null) return;
        act.runOnUiThread(act::dismissOAuthDialogInternal);
    }

    private void dismissOAuthDialogInternal() {
        if (oauthDialog != null) {
            try {
                if (oauthDialog.isShowing()) oauthDialog.dismiss();
            } catch (Exception ignored) { }
            oauthDialog = null;
        }
        if (oauthWebView != null) {
            try { oauthWebView.destroy(); } catch (Exception ignored) { }
            oauthWebView = null;
        }
    }

    public static void dispatchNativeMediaAction(String action, double seekSec) {
        MainActivity act = activeInstance.get();
        if (act == null || act.isFinishing()) return;
        act.runOnUiThread(() -> {
            WebView wv = (act.bridge != null) ? act.bridge.getWebView() : null;
            if (wv == null) return;
            String js = String.format(
                Locale.US,
                "(function(){ if(typeof window.handleNativeMediaAction==='function'){ window.handleNativeMediaAction('%s', %.3f); } })()",
                action, seekSec
            );
            wv.evaluateJavascript(js, null);
        });
    }

    private void evalJsOnUi(final String js) {
        runOnUiThread(() -> {
            WebView wv = (bridge != null) ? bridge.getWebView() : null;
            if (wv != null && !isFinishing() && !isDestroyed()) {
                wv.evaluateJavascript(js, null);
            }
        });
    }

    private final OtaBundleManager.OtaListener otaListener = new OtaBundleManager.OtaListener() {
        @Override
        public void onOtaReady(String remoteBuild) {
            String safe = remoteBuild.replace("'", "");
            evalJsOnUi("(function(){ if(typeof window.onNativeOtaReady==='function'){ window.onNativeOtaReady('" + safe + "'); } })()");
        }

        @Override
        public void onOtaStatus(String status) {
            String safe = status.replace("'", "");
            evalJsOnUi("(function(){ if(typeof window.onNativeOtaStatus==='function'){ window.onNativeOtaStatus('" + safe + "'); } })()");
        }
    };

    private class NativeSystemBarsBridge {
        @JavascriptInterface
        public void setImmersive(boolean immersive, boolean lightStatusBarIcons) {
            currentImmersive = immersive;
            currentLightIcons = lightStatusBarIcons;
            runOnUiThread(MainActivity.this::applySystemBarsState);
        }

        @JavascriptInterface
        public void setIosStatusBarMode(boolean enabled) {
            currentHideStatusBarOnly = enabled;
            runOnUiThread(MainActivity.this::applySystemBarsState);
        }

        @JavascriptInterface
        public String getSystemStatusJson() {
            return buildSystemStatusJson();
        }

        @JavascriptInterface
        public void onAppReady() {
            webContentReady = true;
        }

        @JavascriptInterface
        public String getNetworkState() {
            return currentNetworkJson;
        }

        @JavascriptInterface
        public void haptic(String kind) {
            performNativeHaptic(kind != null ? kind : "tick");
        }

        @JavascriptInterface
        public int getSystemVolume() {
            return getSystemMusicVolumePercent();
        }

        @JavascriptInterface
        public void setSystemVolume(int percent) {
            setSystemMusicVolumePercent(percent);
        }

        @JavascriptInterface
        public void setDevicesModalOpen(boolean open) {
            devicesModalOpen = open;
        }

        @JavascriptInterface
        public void setRemoteVolumeState(boolean isRemote, int volumePct) {
            int clamped = Math.max(0, Math.min(100, volumePct));
            remoteDeviceActive = isRemote;
            remoteDeviceVolumePct = clamped;
            PlaybackNotificationService.setRemoteVolumeMode(isRemote, clamped);
        }

        @JavascriptInterface
        public void setKeepScreenOn(boolean enabled) {
            runOnUiThread(() -> {
                Window w = getWindow();
                if (w == null) return;
                if (enabled) {
                    w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public void checkOtaUpdate(boolean force) {
            if (otaManager != null && !isNetworkOffline) {
                otaManager.checkForUpdateAsync(force, isNetworkMetered, otaListener);
            }
        }

        @JavascriptInterface
        public void applyOtaUpdate() {
            if (otaManager != null) {
                otaManager.activatePendingBuildNow();
            }
            runOnUiThread(() -> {
                WebView wv = (bridge != null) ? bridge.getWebView() : null;
                if (wv != null) {
                    wv.loadUrl(OtaBundleManager.REMOTE_BASE_URL);
                }
            });
        }

        @JavascriptInterface
        public void updateMediaNotification(
            String title,
            String artist,
            String album,
            String coverUrl,
            boolean isPlaying,
            long durationMs,
            long positionMs
        ) {
            startMediaNotificationService(title, artist, album, coverUrl, isPlaying, durationMs, positionMs, false, false);
        }

        @JavascriptInterface
        public void updateMediaNotificationV2(
            String title,
            String artist,
            String album,
            String coverUrl,
            boolean isPlaying,
            long durationMs,
            long positionMs,
            boolean isLiked
        ) {
            startMediaNotificationService(title, artist, album, coverUrl, isPlaying, durationMs, positionMs, isLiked, true);
        }

        @JavascriptInterface
        public String getAudioEngineDeviceName() {
            if (audioEngine != null && audioEngine.isBinaryAvailable()) {
                return MobileLibrespotEngine.DEVICE_NAME;
            }
            return "";
        }

        @JavascriptInterface
        public void startAudioEngine(String accessToken, int bitrateKbps) {
            PlaybackNotificationService.setSpotifyAccessToken(accessToken);
            if (audioEngine != null && audioEngine.isBinaryAvailable()) {
                audioEngine.start(accessToken, bitrateKbps);
            }
        }

        @JavascriptInterface
        public void updateSpotifyToken(String accessToken) {
            PlaybackNotificationService.setSpotifyAccessToken(accessToken);
        }

        @JavascriptInterface
        public void stopAudioEngine() {
            if (audioEngine != null) {
                audioEngine.stop();
            }
        }

        @JavascriptInterface
        public void setAudioEngineBitrate(int bitrateKbps, boolean immediate) {
            if (audioEngine != null) {
                audioEngine.setBitrate(bitrateKbps, immediate);
            }
        }

        @JavascriptInterface
        public String getAudioEngineStatus() {
            if (audioEngine == null) return "{\"running\":false,\"available\":false}";
            return audioEngine.getStatusJson();
        }

        @JavascriptInterface
        public String getPlaybackClockJson() {
            if (audioEngine == null) return "{\"trackId\":\"\",\"posMs\":0,\"flowing\":false,\"loading\":false,\"playing\":false}";
            return audioEngine.getPlaybackClockJson();
        }

        @JavascriptInterface
        public void notifyTrackLoading(String trackId) {
            if (audioEngine != null) {
                audioEngine.notifyTrackLoading(trackId);
            }
        }

        @JavascriptInterface
        public void notifyTrackSeeked(long posMs) {
            if (audioEngine != null) {
                audioEngine.notifyTrackSeeked(posMs);
            }
        }

        @JavascriptInterface
        public long clearAudioEngineCache() {
            if (audioEngine == null) return 0L;
            return audioEngine.clearAudioCache();
        }

        @JavascriptInterface
        public boolean isAudioEngineReady() {
            return audioEngine != null && audioEngine.isSpircReady();
        }

        @JavascriptInterface
        public boolean sendAudioEngineCommand(String cmdLine) {
            return audioEngine != null && audioEngine.sendCommand(cmdLine);
        }

        @JavascriptInterface
        public String getNativeAppVersionJson() {
            try {
                android.content.pm.PackageInfo pInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
                String vName = pInfo.versionName != null ? pInfo.versionName : "1.0";
                long vCode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    ? pInfo.getLongVersionCode()
                    : pInfo.versionCode;
                return "{\"versionName\":\"" + vName.replace("\"", "") + "\",\"versionCode\":" + vCode + "}";
            } catch (Exception e) {
                return "{\"versionName\":\"1.0\",\"versionCode\":1}";
            }
        }

        @JavascriptInterface
        public boolean openExternalUrl(String url) {
            if (url == null) return false;
            String clean = url.trim();
            if (!clean.startsWith("https://") && !clean.startsWith("http://")) return false;
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(clean));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            } catch (Exception e) {
                android.util.Log.w("SpotiEcho", "openExternalUrl failed: " + e.getMessage());
                return false;
            }
        }

        @JavascriptInterface
        public boolean canInstallApkPackages() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    return getPackageManager().canRequestPackageInstalls();
                } catch (Exception ignored) { }
            }
            return true;
        }

        @JavascriptInterface
        public boolean downloadAndInstallApk(String downloadUrl, String versionName) {
            return startInAppApkUpdate(downloadUrl, versionName);
        }

        @JavascriptInterface
        public String getNativeLogsText() {
            if (audioEngine == null) return "";
            return audioEngine.exportDiagnosticLogText();
        }

        @JavascriptInterface
        public void clearNativeLogs() {
            if (audioEngine != null) {
                audioEngine.clearDiagnosticLogs();
            }
        }

        @JavascriptInterface
        public boolean shareDiagnosticReport(String fullText) {
            if (fullText == null || fullText.isEmpty()) return false;
            try {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_SUBJECT, "SpotiEcho Diagnostic Report");
                send.putExtra(Intent.EXTRA_TEXT, fullText);
                Intent chooser = Intent.createChooser(send, "Compartir reporte de diagnóstico");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(chooser);
                return true;
            } catch (Exception e) {
                android.util.Log.w("SpotiEcho", "shareDiagnosticReport failed: " + e.getMessage());
                return false;
            }
        }

        @JavascriptInterface
        public boolean isVoiceSearchAvailable() {
            try {
                return SpeechRecognizer.isRecognitionAvailable(MainActivity.this);
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean startVoiceSearch(String langTag) {
            final String safeLang = (langTag != null && !langTag.trim().isEmpty()) ? langTag.trim() : "es-419";
            if (!SpeechRecognizer.isRecognitionAvailable(MainActivity.this)) {
                return false;
            }
            mainHandler.post(() -> startVoiceSearchInternal(safeLang));
            return true;
        }

        @JavascriptInterface
        public void stopVoiceSearch() {
            mainHandler.post(() -> stopVoiceSearchInternal(false));
        }

        @JavascriptInterface
        public boolean isKaraokeSupported() {
            return audioEngine != null;
        }

        @JavascriptInterface
        public String getKaraokeStatus() {
            if (audioEngine == null) {
                return "{\"enabled\":false,\"vocalLevel\":0.2,\"modelReady\":false,\"downloading\":false,\"progress\":0,\"engineMode\":\"auto\",\"activeEngine\":\"off\",\"rtf\":0,\"inferMs\":0,\"autoThrottled\":false,\"error\":\"no_engine\"}";
            }
            return audioEngine.getKaraokeStatusJson();
        }

        @JavascriptInterface
        public boolean setKaraokeEnabled(boolean enabled, float vocalLevel) {
            if (audioEngine == null) return false;
            audioEngine.setKaraokeEnabled(enabled, vocalLevel);
            return true;
        }

        @JavascriptInterface
        public boolean setKaraokeVocalLevel(float vocalLevel) {
            if (audioEngine == null) return false;
            audioEngine.setKaraokeVocalLevel(vocalLevel);
            return true;
        }

        @JavascriptInterface
        public boolean setKaraokeEngineMode(String mode) {
            if (audioEngine == null) return false;
            audioEngine.setKaraokeEngineMode(mode);
            return true;
        }

        @JavascriptInterface
        public boolean downloadKaraokeModel() {
            if (audioEngine == null) return false;
            audioEngine.downloadKaraokeModel();
            return true;
        }

        @JavascriptInterface
        public boolean deleteKaraokeModel() {
            if (audioEngine == null) return false;
            return audioEngine.deleteKaraokeModel();
        }
    }

    private void emitKaraokeEvent(String jsonPayload) {
        if (jsonPayload == null || jsonPayload.isEmpty()) return;
        evalJsOnUi("(function(){ if(typeof window.onNativeKaraokeEvent==='function'){ window.onNativeKaraokeEvent(" + jsonPayload + "); } })()");
    }

    private void emitVoiceEvent(String event, String text, double level, String message) {
        StringBuilder sb = new StringBuilder("{\"event\":\"").append(escapeJsSingle(event)).append("\"");
        if (text != null) sb.append(",\"text\":\"").append(escapeJsSingle(text)).append("\"");
        if (level >= 0.0) sb.append(",\"level\":").append(String.format(Locale.US, "%.2f", level));
        if (message != null) sb.append(",\"message\":\"").append(escapeJsSingle(message)).append("\"");
        sb.append("}");
        final String payload = sb.toString();
        evalJsOnUi("(function(){ if(typeof window.onNativeVoiceEvent==='function'){ window.onNativeVoiceEvent(" + payload + "); } })()");
    }

    private static String escapeJsSingle(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ");
    }

    private void playVoiceCueTone(int toneType, int durationMs) {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55);
            tg.startTone(toneType, durationMs);
            mainHandler.postDelayed(() -> {
                try { tg.release(); } catch (Exception ignored) { }
            }, durationMs + 120L);
        } catch (Exception ignored) { }
    }

    private void startVoiceSearchInternal(String langTag) {
        pendingVoiceLang = (langTag != null && !langTag.isEmpty()) ? langTag : "es-419";
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            awaitingMicPermission = true;
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        launchSpeechRecognizerOnUi(pendingVoiceLang);
    }

    private void launchSpeechRecognizerOnUi(String langTag) {
        stopVoiceSearchInternal(false);
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            emitVoiceEvent("error", null, -1.0, "Reconocimiento de voz no disponible en este dispositivo");
            return;
        }
        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    voiceListening = true;
                    playVoiceCueTone(ToneGenerator.TONE_PROP_BEEP, 90);
                    emitVoiceEvent("ready", null, 0.2, null);
                }

                @Override
                public void onBeginningOfSpeech() {
                    emitVoiceEvent("rms", null, 0.45, null);
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                    long now = System.currentTimeMillis();
                    if (now - lastVoiceRmsMs < 55L) return;
                    lastVoiceRmsMs = now;
                    double norm = Math.max(0.08, Math.min(1.0, (rmsdB + 2.0) / 12.0));
                    emitVoiceEvent("rms", null, norm, null);
                }

                @Override
                public void onBufferReceived(byte[] buffer) { }

                @Override
                public void onEndOfSpeech() {
                    voiceListening = false;
                }

                @Override
                public void onError(int error) {
                    voiceListening = false;
                    String msg;
                    switch (error) {
                        case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                            msg = "Permiso de micrófono requerido";
                            break;
                        case SpeechRecognizer.ERROR_NETWORK:
                        case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                            msg = "Sin conexión para reconocimiento de voz";
                            break;
                        case SpeechRecognizer.ERROR_NO_MATCH:
                        case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                            msg = "No escuché nada, intenta de nuevo";
                            break;
                        default:
                            msg = "No se pudo reconocer la voz";
                            break;
                    }
                    stopVoiceSearchInternal(false);
                    emitVoiceEvent("error", null, -1.0, msg);
                }

                @Override
                public void onResults(Bundle results) {
                    voiceListening = false;
                    ArrayList<String> list = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    String best = (list != null && !list.isEmpty() && list.get(0) != null) ? list.get(0).trim() : "";
                    stopVoiceSearchInternal(false);
                    if (!best.isEmpty()) {
                        emitVoiceEvent("result", best, -1.0, null);
                    } else {
                        emitVoiceEvent("error", null, -1.0, "No escuché nada, intenta de nuevo");
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    ArrayList<String> list = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    if (list != null && !list.isEmpty() && list.get(0) != null) {
                        String partial = list.get(0).trim();
                        if (!partial.isEmpty()) {
                            emitVoiceEvent("partial", partial, -1.0, null);
                        }
                    }
                }

                @Override
                public void onEvent(int eventType, Bundle params) { }
            });

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            voiceListening = true;
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            android.util.Log.w("SpotiEchoVoice", "startListening failed: " + e.getMessage());
            stopVoiceSearchInternal(false);
            emitVoiceEvent("error", null, -1.0, "Error al iniciar el micrófono");
        }
    }

    private void stopVoiceSearchInternal(boolean notifyEnd) {
        voiceListening = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.cancel(); } catch (Exception ignored) { }
            try { speechRecognizer.destroy(); } catch (Exception ignored) { }
            speechRecognizer = null;
        }
        if (notifyEnd) {
            emitVoiceEvent("end", null, -1.0, null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            awaitingMicPermission = false;
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                mainHandler.post(() -> launchSpeechRecognizerOnUi(pendingVoiceLang));
            } else {
                emitVoiceEvent("error", null, -1.0, "Permiso de micrófono denegado");
            }
        }
    }

    private void startMediaNotificationService(
        String title,
        String artist,
        String album,
        String coverUrl,
        boolean isPlaying,
        long durationMs,
        long positionMs,
        boolean isLiked,
        boolean hasLikedFlag
    ) {
        Intent intent = new Intent(MainActivity.this, PlaybackNotificationService.class);
        intent.setAction(PlaybackNotificationService.ACTION_UPDATE);
        intent.putExtra(PlaybackNotificationService.EXTRA_TITLE, title != null ? title : "");
        intent.putExtra(PlaybackNotificationService.EXTRA_ARTIST, artist != null ? artist : "");
        intent.putExtra(PlaybackNotificationService.EXTRA_ALBUM, album != null ? album : "");
        intent.putExtra(PlaybackNotificationService.EXTRA_COVER_URL, coverUrl != null ? coverUrl : "");
        intent.putExtra(PlaybackNotificationService.EXTRA_IS_PLAYING, isPlaying);
        intent.putExtra(PlaybackNotificationService.EXTRA_DURATION_MS, durationMs);
        intent.putExtra(PlaybackNotificationService.EXTRA_POSITION_MS, positionMs);
        if (hasLikedFlag) {
            intent.putExtra(PlaybackNotificationService.EXTRA_IS_LIKED, isLiked);
        }
        try {
            if (isPlaying && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(MainActivity.this, intent);
            } else {
                startService(intent);
            }
        } catch (Exception e) {
            android.util.Log.e("SpotiEchoMedia", "Failed to start PlaybackNotificationService", e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen splashScreen = SplashScreen.installSplashScreen(this);
        // Keep native splash until local bundle paints Home (tight failsafe since boot is now <250ms local!)
        splashScreen.setKeepOnScreenCondition(() -> !webContentReady);
        mainHandler.postDelayed(() -> webContentReady = true, 1400);

        otaManager = new OtaBundleManager(this);
        mediaCache = NativeMediaDiskCache.getInstance(this);
        audioEngine = MobileLibrespotEngine.getInstance(this);
        audioEngine.setKaraokeListener(this::emitKaraokeEvent);
        audioEngine.setListener(new MobileLibrespotEngine.EngineListener() {
            @Override
            public void onStatusChanged(String statusJson) {
                evalJsOnUi("(function(){ if(typeof window.onNativeAudioEngineStatus==='function'){ window.onNativeAudioEngineStatus(" + statusJson + "); } })()");
            }

            @Override
            public void onPlayerEvent(String eventJson) {
                evalJsOnUi("(function(){ if(typeof window.onNativeLibrespotEvent==='function'){ window.onNativeLibrespotEvent(" + eventJson + "); } })()");
            }
        });
        initVibrator();
        initAudioManager();
        initNetworkMonitor();

        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        activeInstance = new WeakReference<>(this);
        configureWindow();
        configureWebViewForSpotify();
        configureNativeBackHandler();
        requestNotificationPermissionIfNeeded();

        // Silent background OTA check 3.5s after launch (never blocks startup!)
        mainHandler.postDelayed(() -> {
            if (otaManager != null && !isNetworkOffline) {
                otaManager.checkForUpdateAsync(false, isNetworkMetered, otaListener);
            }
        }, 3500);
    }

    private void ensureResumeSnapshotView() {
        if (resumeSnapshotView != null) return;
        ViewGroup content = findViewById(android.R.id.content);
        if (content == null) return;
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.setVisibility(View.GONE);
        iv.setClickable(false);
        iv.setFocusable(false);
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        );
        content.addView(iv, lp);
        resumeSnapshotView = iv;
    }

    private void captureLastFrameSnapshot() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (!webContentReady || isFinishing() || isDestroyed()) return;
        Window window = getWindow();
        View decor = window != null ? window.getDecorView() : null;
        if (window == null || decor == null) return;
        int w = decor.getWidth();
        int h = decor.getHeight();
        if (w < 64 || h < 64) return;
        // 0.75x scale keeps snapshot sharp while taking <6ms and minimal RAM
        int sw = Math.max(64, (w * 3) / 4);
        int sh = Math.max(64, (h * 3) / 4);
        try {
            final Bitmap bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565);
            PixelCopy.request(window, bmp, copyResult -> {
                if (copyResult == PixelCopy.SUCCESS && !isFinishing() && !isDestroyed()) {
                    if (activityInForeground) {
                        bmp.recycle();
                        hideResumeSnapshotNow();
                        return;
                    }
                    ensureResumeSnapshotView();
                    if (resumeSnapshotView != null) {
                        Bitmap prev = resumeSnapshotBitmap;
                        resumeSnapshotBitmap = bmp;
                        resumeSnapshotView.animate().cancel();
                        resumeSnapshotView.setAlpha(1f);
                        resumeSnapshotView.setImageBitmap(bmp);
                        resumeSnapshotView.setVisibility(View.VISIBLE);
                        resumeSnapshotView.bringToFront();
                        if (prev != null && !prev.isRecycled()) {
                            prev.recycle();
                        }
                    } else {
                        bmp.recycle();
                    }
                } else {
                    bmp.recycle();
                }
            }, mainHandler);
        } catch (Exception ignored) { }
    }

    private void hideResumeSnapshotAnimated() {
        if (snapshotHideFallback != null) {
            mainHandler.removeCallbacks(snapshotHideFallback);
            snapshotHideFallback = null;
        }
        if (resumeSnapshotView == null || resumeSnapshotView.getVisibility() != View.VISIBLE) return;
        resumeSnapshotView.animate().cancel();
        resumeSnapshotView.animate()
            .alpha(0f)
            .setDuration(85L)
            .withEndAction(() -> {
                if (resumeSnapshotView != null) {
                    resumeSnapshotView.setVisibility(View.GONE);
                    resumeSnapshotView.setImageDrawable(null);
                }
                if (resumeSnapshotBitmap != null && !resumeSnapshotBitmap.isRecycled()) {
                    resumeSnapshotBitmap.recycle();
                    resumeSnapshotBitmap = null;
                }
            })
            .start();
    }

    private void hideResumeSnapshotNow() {
        if (snapshotHideFallback != null) {
            mainHandler.removeCallbacks(snapshotHideFallback);
            snapshotHideFallback = null;
        }
        if (resumeSnapshotView != null) {
            resumeSnapshotView.animate().cancel();
            resumeSnapshotView.setVisibility(View.GONE);
            resumeSnapshotView.setImageDrawable(null);
        }
        if (resumeSnapshotBitmap != null && !resumeSnapshotBitmap.isRecycled()) {
            resumeSnapshotBitmap.recycle();
        }
        resumeSnapshotBitmap = null;
    }

    private final Runnable snapshotWatchdog = () -> {
        // Nunca dejar una captura vieja encima de la app en primer plano
        if (activityInForeground) hideResumeSnapshotNow();
    };

    private void revealWebViewAfterSnapshot() {
        mainHandler.removeCallbacks(snapshotWatchdog);
        mainHandler.postDelayed(snapshotWatchdog, 900L);
        mainHandler.postDelayed(snapshotWatchdog, 2500L);
        if (resumeSnapshotView == null || resumeSnapshotView.getVisibility() != View.VISIBLE) return;
        if (snapshotHideFallback != null) {
            mainHandler.removeCallbacks(snapshotHideFallback);
            snapshotHideFallback = null;
        }
        snapshotHideFallback = this::hideResumeSnapshotAnimated;
        mainHandler.postDelayed(snapshotHideFallback, 420L);

        WebView webView = getBridge() != null ? getBridge().getWebView() : null;
        if (webView != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            final long reqId = ++resumeVisualStateReqId;
            try {
                webView.postVisualStateCallback(reqId, new WebView.VisualStateCallback() {
                    @Override
                    public void onComplete(long requestId) {
                        if (requestId == reqId) {
                            // Wait 2 real compositor frames so WebView GPU tiles are uploaded before fading snapshot
                            webView.postOnAnimation(() -> webView.postOnAnimation(() -> hideResumeSnapshotAnimated()));
                        }
                    }
                });
            } catch (Exception e) {
                hideResumeSnapshotAnimated();
            }
        } else {
            hideResumeSnapshotAnimated();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        activityInForeground = true;
        PlaybackNotificationService.onAppBackgroundChanged(false);
        activeInstance = new WeakReference<>(this);
        applySystemBarsState();
        revealWebViewAfterSnapshot();
        refreshNetworkState(true);
        if (audioEngine != null && !isNetworkOffline && !audioEngine.isSpircReady()) {
            audioEngine.onNetworkRestored();
        }
        registerVolumeReceiver();
        pushSystemVolumeToJs(true);
    }

    @Override
    public void onPause() {
        activityInForeground = false;
        PlaybackNotificationService.onAppBackgroundChanged(true);
        if (!awaitingMicPermission) {
            stopVoiceSearchInternal(true);
            captureLastFrameSnapshot();
        }
        unregisterVolumeReceiver();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applySystemBarsState();
        }
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (devicesModalOpen && event != null) {
            int code = event.getKeyCode();
            if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    boolean isUp = (code == android.view.KeyEvent.KEYCODE_VOLUME_UP);
                    if (remoteDeviceActive) {
                        int next = Math.max(0, Math.min(100, remoteDeviceVolumePct + (isUp ? 6 : -6)));
                        remoteDeviceVolumePct = next;
                        PlaybackNotificationService.setRemoteVolumeMode(true, next);
                        dispatchRemoteVolumeToWeb(next);
                    } else {
                        try {
                            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                            if (am != null) {
                                // Flag 0: adjust local volume WITHOUT showing Android's system volume popup over the modal
                                am.adjustStreamVolume(
                                    AudioManager.STREAM_MUSIC,
                                    isUp ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                                    0
                                );
                            }
                        } catch (Exception ignored) { }
                    }
                    performNativeHaptic("tick");
                }
                // Consume both ACTION_DOWN and ACTION_UP so system volume UI stays hidden while modal is open
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    public static void dispatchRemoteVolumeToWeb(int pct) {
        final int clamped = Math.max(0, Math.min(100, pct));
        final MainActivity act = activeInstance.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.remoteDeviceVolumePct = clamped;
        act.mainHandler.post(() -> {
            try {
                if (act.getBridge() != null && act.getBridge().getWebView() != null) {
                    act.getBridge().getWebView().evaluateJavascript(
                        "if(window.onNativeRemoteVolumeRequested){window.onNativeRemoteVolumeRequested(" + clamped + ");}",
                        null
                    );
                }
            } catch (Exception ignored) { }
        });
    }

    @Override
    public void onDestroy() {
        if (snapshotHideFallback != null) {
            mainHandler.removeCallbacks(snapshotHideFallback);
            snapshotHideFallback = null;
        }
        if (resumeSnapshotView != null) {
            resumeSnapshotView.setImageDrawable(null);
            resumeSnapshotView = null;
        }
        if (resumeSnapshotBitmap != null && !resumeSnapshotBitmap.isRecycled()) {
            resumeSnapshotBitmap.recycle();
            resumeSnapshotBitmap = null;
        }
        stopVoiceSearchInternal(false);
        dismissOAuthDialogInternal();
        unregisterVolumeReceiver();
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) { }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && telephonyDisplayCallback != null) {
            try {
                android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null && telephonyDisplayCallback instanceof android.telephony.TelephonyCallback) {
                    tm.unregisterTelephonyCallback((android.telephony.TelephonyCallback) telephonyDisplayCallback);
                }
            } catch (Throwable ignored) { }
            telephonyDisplayCallback = null;
        }
        if (otaManager != null) {
            otaManager.shutdown();
        }
        super.onDestroy();
    }

    private void initVibrator() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vibrator = vm.getDefaultVibrator();
            } else {
                //noinspection deprecation
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator != null && vibrator.hasVibrator() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                hapticHasTick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK);
                hapticHasClick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK);
                hapticHasQuickRise = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    hapticHasLowTick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK);
                    hapticHasThud = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD);
                }
            }
        } catch (Exception ignored) { }
    }

    private void initAudioManager() {
        try {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        } catch (Exception ignored) { }
    }

    private int getSystemMusicVolumePercent() {
        try {
            if (audioManager == null) return 100;
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return 100;
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int pct = Math.round((cur * 100f) / max);
            return Math.max(0, Math.min(100, pct));
        } catch (Exception ignored) {
            return 100;
        }
    }

    private void setSystemMusicVolumePercent(int percent) {
        try {
            if (audioManager == null) return;
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return;
            int clamped = Math.max(0, Math.min(100, percent));
            int targetIndex = Math.round((clamped / 100f) * max);
            int currentIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            lastAppVolumeSetMs = System.currentTimeMillis();
            lastPushedVolumePct = clamped;
            if (targetIndex != currentIndex) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0);
            }
        } catch (Exception ignored) { }
    }

    private void pushSystemVolumeToJs(boolean force) {
        int pct = getSystemMusicVolumePercent();
        if (!force && pct == lastPushedVolumePct) return;
        lastPushedVolumePct = pct;
        evalJsOnUi("(function(){ if(typeof window.onNativeVolumeChanged==='function'){ window.onNativeVolumeChanged(" + pct + "); } })()");
    }

    private void registerVolumeReceiver() {
        if (volumeReceiverRegistered) return;
        try {
            if (volumeChangeReceiver == null) {
                volumeChangeReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) return;
                        int streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                        if (streamType != -1 && streamType != AudioManager.STREAM_MUSIC) return;
                        // Ignore echo from our own setSystemVolume() call to keep slider drag smooth
                        if (System.currentTimeMillis() - lastAppVolumeSetMs < 180L) return;
                        pushSystemVolumeToJs(false);
                    }
                };
            }
            IntentFilter filter = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeChangeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(volumeChangeReceiver, filter);
            }
            volumeReceiverRegistered = true;
        } catch (Exception ignored) { }
    }

    private void unregisterVolumeReceiver() {
        if (!volumeReceiverRegistered || volumeChangeReceiver == null) return;
        try {
            unregisterReceiver(volumeChangeReceiver);
        } catch (Exception ignored) { }
        volumeReceiverRegistered = false;
    }

    private void vibrateTouchEffect(VibrationEffect effect) {
        if (vibrator == null || effect == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            VibrationAttributes attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH);
            vibrator.vibrate(effect, attrs);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(effect);
        }
    }

    private void performNativeHaptic(String kind) {
        try {
            if (vibrator != null && vibrator.hasVibrator()) {
                // 1. Samsung / Android 11+ Linear Resonant Actuator (LRA) HD Primitives
                //    Routed via VibrationAttributes.USAGE_TOUCH on Android 13+ for crisp One UI HD haptics.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    VibrationEffect hd = null;
                    switch (kind) {
                        case "slider_tick":
                        case "tick":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.38f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.28f)
                                    .compose();
                            }
                            break;
                        case "slider_mid":
                            if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.46f)
                                    .compose();
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.52f)
                                    .compose();
                            }
                            break;
                        case "slider_bound":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasThud) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.62f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.52f)
                                    .compose();
                            }
                            break;
                        case "popover_open":
                            if (hapticHasQuickRise) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.32f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.34f)
                                    .compose();
                            }
                            break;
                        case "menu_select":
                            if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.42f)
                                    .compose();
                            }
                            break;
                        case "popover_close":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.22f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.20f)
                                    .compose();
                            }
                            break;
                        case "sheet_open":
                            if (hapticHasQuickRise) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.38f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.40f)
                                    .compose();
                            }
                            break;
                        case "sheet_dismiss":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasThud) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.45f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.44f)
                                    .compose();
                            }
                            break;
                        case "device_switch":
                            if (hapticHasTick && hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.40f)
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.72f, 28)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.65f)
                                    .compose();
                            }
                            break;
                        case "dock_lift":
                            if (hapticHasQuickRise) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.36f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.38f)
                                    .compose();
                            }
                            break;
                        case "dock_edge":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasThud) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.46f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.42f)
                                    .compose();
                            }
                            break;
                        case "play":
                            if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.45f)
                                    .compose();
                            }
                            break;
                        case "pause":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.38f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.32f)
                                    .compose();
                            }
                            break;
                        case "lyric_jump":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.30f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.24f)
                                    .compose();
                            }
                            break;
                        case "np_panel":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.35f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.30f)
                                    .compose();
                            }
                            break;
                        case "toggle_on":
                            if (hapticHasTick && hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f)
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.68f, 16)
                                    .compose();
                            } else if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.58f)
                                    .compose();
                            }
                            break;
                        case "toggle_off":
                        case "unlike":
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hapticHasLowTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.50f)
                                    .compose();
                            } else if (hapticHasTick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.36f)
                                    .compose();
                            }
                            break;
                        case "like":
                            if (hapticHasQuickRise && hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.55f)
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, 36)
                                    .compose();
                            }
                            break;
                        case "snap":
                        case "heavy":
                        case "tap":
                        default:
                            if (hapticHasClick) {
                                hd = VibrationEffect.startComposition()
                                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.62f)
                                    .compose();
                            }
                            break;
                    }
                    if (hd != null) {
                        vibrateTouchEffect(hd);
                        return;
                    }
                }

                // 2. Android 10+ predefined effects fallback (also routed through USAGE_TOUCH on API 33+)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    int effectId;
                    switch (kind) {
                        case "slider_bound":
                        case "snap":
                        case "tap":
                        case "toggle_on":
                            effectId = VibrationEffect.EFFECT_CLICK;
                            break;
                        case "heavy":
                            effectId = VibrationEffect.EFFECT_HEAVY_CLICK;
                            break;
                        case "like":
                            effectId = VibrationEffect.EFFECT_DOUBLE_CLICK;
                            break;
                        case "slider_tick":
                        case "toggle_off":
                        case "unlike":
                        case "tick":
                        default:
                            effectId = VibrationEffect.EFFECT_TICK;
                            break;
                    }
                    vibrateTouchEffect(VibrationEffect.createPredefined(effectId));
                    return;
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    long ms = "heavy".equals(kind) ? 12 : ("snap".equals(kind) ? 8 : 5);
                    vibrateTouchEffect(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                    return;
                }
            }

            // 3. View HapticFeedbackConstants fallback (uses Samsung One UI native constants on API 34+)
            runOnUiThread(() -> {
                try {
                    WebView wv = (bridge != null) ? bridge.getWebView() : null;
                    if (wv == null) return;
                    int flag = HapticFeedbackConstants.CLOCK_TICK;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        if ("slider_tick".equals(kind) || "tick".equals(kind)) {
                            flag = HapticFeedbackConstants.SEGMENT_FREQUENT_TICK;
                        } else if ("toggle_on".equals(kind)) {
                            flag = HapticFeedbackConstants.TOGGLE_ON;
                        } else if ("toggle_off".equals(kind)) {
                            flag = HapticFeedbackConstants.TOGGLE_OFF;
                        } else if ("slider_bound".equals(kind) || "snap".equals(kind)) {
                            flag = HapticFeedbackConstants.CONFIRM;
                        }
                    } else if ("heavy".equals(kind)) {
                        flag = HapticFeedbackConstants.LONG_PRESS;
                    }
                    wv.performHapticFeedback(flag);
                } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    private void initNetworkMonitor() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            refreshNetworkState(false);
            if (connectivityManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(@NonNull Network network) {
                        refreshNetworkState(true);
                    }

                    @Override
                    public void onLost(@NonNull Network network) {
                        refreshNetworkState(true);
                    }

                    @Override
                    public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                        refreshNetworkState(true);
                    }
                };
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) { }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerTelephonyDisplayCallbackApi31();
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private void registerTelephonyDisplayCallbackApi31() {
        try {
            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return;
            class DisplayInfoCb extends android.telephony.TelephonyCallback
                    implements android.telephony.TelephonyCallback.DisplayInfoListener {
                @Override
                public void onDisplayInfoChanged(@NonNull android.telephony.TelephonyDisplayInfo info) {
                    String mapped = mapTelephonyDisplayInfo(info);
                    if (!mapped.isEmpty() && !mapped.equals(cachedCellularNetType)) {
                        cachedCellularNetType = mapped;
                        refreshNetworkState(true);
                    }
                }
            }
            DisplayInfoCb cb = new DisplayInfoCb();
            tm.registerTelephonyCallback(getMainExecutor(), cb);
            telephonyDisplayCallback = cb;
        } catch (Throwable ignored) { }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static String mapTelephonyDisplayInfo(android.telephony.TelephonyDisplayInfo info) {
        if (info == null) return "";
        int ovr = info.getOverrideNetworkType();
        if (ovr == android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
                || ovr == android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED) {
            return "5G";
        }
        if (ovr == android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA
                || ovr == android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO) {
            return "LTE";
        }
        return mapDataNetworkType(info.getNetworkType());
    }

    private static String mapDataNetworkType(int netType) {
        switch (netType) {
            case android.telephony.TelephonyManager.NETWORK_TYPE_NR:
                return "5G";
            case android.telephony.TelephonyManager.NETWORK_TYPE_LTE:
            case android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN:
                return "LTE";
            case android.telephony.TelephonyManager.NETWORK_TYPE_UMTS:
            case android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_0:
            case android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_A:
            case android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA:
            case android.telephony.TelephonyManager.NETWORK_TYPE_HSUPA:
            case android.telephony.TelephonyManager.NETWORK_TYPE_HSPA:
            case android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_B:
            case android.telephony.TelephonyManager.NETWORK_TYPE_EHRPD:
            case android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP:
            case android.telephony.TelephonyManager.NETWORK_TYPE_TD_SCDMA:
                return "3G";
            case android.telephony.TelephonyManager.NETWORK_TYPE_GPRS:
            case android.telephony.TelephonyManager.NETWORK_TYPE_EDGE:
            case android.telephony.TelephonyManager.NETWORK_TYPE_CDMA:
            case android.telephony.TelephonyManager.NETWORK_TYPE_1xRTT:
            case android.telephony.TelephonyManager.NETWORK_TYPE_IDEN:
            case android.telephony.TelephonyManager.NETWORK_TYPE_GSM:
                return "E";
            default:
                return "";
        }
    }

    private void refreshNetworkState(boolean notifyJs) {
        String type = "none";
        boolean online = false;
        boolean metered = false;
        boolean saveData = false;
        int downstreamKbps = 0;

        try {
            if (connectivityManager != null) {
                Network active = connectivityManager.getActiveNetwork();
                NetworkCapabilities caps = active != null ? connectivityManager.getNetworkCapabilities(active) : null;
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    online = true;
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        type = "wifi";
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        type = "ethernet";
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        type = "cellular";
                    } else {
                        type = "unknown";
                    }
                    metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                        || "cellular".equals(type);
                    downstreamKbps = Math.max(0, caps.getLinkDownstreamBandwidthKbps());
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    saveData = connectivityManager.getRestrictBackgroundStatus()
                        == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED;
                }
            }
        } catch (Exception ignored) { }

        String nextJson = String.format(
            Locale.US,
            "{\"type\":\"%s\",\"isMetered\":%b,\"online\":%b,\"saveData\":%b,\"downstreamKbps\":%d}",
            type, metered, online, saveData, downstreamKbps
        );

        boolean changed = !nextJson.equals(currentNetworkJson);
        boolean wasOffline = isNetworkOffline;
        isNetworkOffline = !online;
        isNetworkMetered = metered;
        isNetworkSaveData = saveData;
        currentNetworkJson = nextJson;

        if (wasOffline && online && audioEngine != null) {
            audioEngine.onNetworkRestored();
        }

        if (notifyJs && changed) {
            evalJsOnUi("(function(){ if(typeof window.onNativeNetworkChange==='function'){ window.onNativeNetworkChange(" + nextJson + "); } })()");
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    new String[]{ Manifest.permission.POST_NOTIFICATIONS },
                    2001
                );
            }
        }
    }

    private void configureNativeBackHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView webView = (bridge != null) ? bridge.getWebView() : null;
                if (webView == null) {
                    moveTaskToBack(true);
                    return;
                }
                webView.evaluateJavascript(
                    "(function(){ return (typeof window.handleNativeBackPress === 'function') ? Boolean(window.handleNativeBackPress()) : false; })()",
                    result -> {
                        if (!"true".equals(result)) {
                            moveTaskToBack(true);
                        }
                    }
                );
            }
        });
    }

    private void configureWindow() {
        Window window = getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#0c0f14")));
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
        applySystemBarsState();
    }

    private void applySystemBarsState() {
        Window window = getWindow();
        if (window == null) return;
        View decorView = window.getDecorView();
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, decorView);
        if (controller == null) return;

        controller.setSystemBarsBehavior(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        );
        boolean isPortraitPhone = getResources().getConfiguration().orientation
            == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        if (currentImmersive && !isPortraitPhone) {
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else if (currentImmersive || currentHideStatusBarOnly) {
            controller.hide(WindowInsetsCompat.Type.statusBars());
            controller.show(WindowInsetsCompat.Type.navigationBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
        controller.setAppearanceLightStatusBars(currentLightIcons);
        controller.setAppearanceLightNavigationBars(currentLightIcons);
        int bgColor = currentLightIcons ? Color.parseColor("#F4F5F7") : Color.parseColor("#0C0F14");
        window.setBackgroundDrawable(new ColorDrawable(bgColor));
        WebView wv = getBridge() != null ? getBridge().getWebView() : null;
        if (wv != null) {
            wv.setBackgroundColor(bgColor);
        }
    }

    private String buildSystemStatusJson() {
        int batteryPct = 100;
        boolean isCharging = false;
        boolean isPowerSave = false;
        int signalLevel = 4;
        String netType = "wifi";
        int wifiLevel = 3;
        int cutoutDp = 34;

        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent bat = registerReceiver(null, ifilter);
            if (bat != null) {
                int level = bat.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) {
                    batteryPct = Math.max(0, Math.min(100, Math.round((level * 100f) / scale)));
                }
                int status = bat.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                isCharging = (status == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                    || status == android.os.BatteryManager.BATTERY_STATUS_FULL);
            }
        } catch (Exception ignored) { }

        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                isPowerSave = pm.isPowerSaveMode();
            }
        } catch (Exception ignored) { }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null) {
                    android.telephony.SignalStrength ss = tm.getSignalStrength();
                    if (ss != null) {
                        signalLevel = Math.max(0, Math.min(4, ss.getLevel()));
                    }
                }
            }
        } catch (Exception ignored) { }

        try {
            if (connectivityManager != null) {
                Network active = connectivityManager.getActiveNetwork();
                NetworkCapabilities caps = active != null ? connectivityManager.getNetworkCapabilities(active) : null;
                if (caps == null) {
                    netType = "none";
                    wifiLevel = 0;
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    netType = "wifi";
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        int rssi = caps.getSignalStrength();
                        if (rssi != Integer.MIN_VALUE && rssi < 0) {
                            wifiLevel = rssi >= -60 ? 3 : (rssi >= -72 ? 2 : 1);
                        }
                    }
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    String resolved = cachedCellularNetType;
                    if (resolved == null || resolved.isEmpty()) {
                        try {
                            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
                            if (tm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                @SuppressWarnings("MissingPermission")
                                int dataType = tm.getDataNetworkType();
                                resolved = mapDataNetworkType(dataType);
                            }
                        } catch (Throwable ignored) { }
                    }
                    if (resolved != null && !resolved.isEmpty()) {
                        netType = resolved;
                    } else {
                        int downKbps = caps.getLinkDownstreamBandwidthKbps();
                        netType = downKbps >= 50000 ? "5G" : "LTE";
                    }
                } else {
                    netType = "none";
                }
            }
        } catch (Exception ignored) { }

        try {
            Window w = getWindow();
            if (w != null && w.getDecorView() != null) {
                android.view.WindowInsets rootInsets = w.getDecorView().getRootWindowInsets();
                float density = getResources().getDisplayMetrics().density;
                if (rootInsets != null && density > 0f) {
                    int topPx = 0;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && rootInsets.getDisplayCutout() != null) {
                        topPx = rootInsets.getDisplayCutout().getSafeInsetTop();
                    }
                    if (topPx <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        topPx = rootInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top;
                    }
                    if (topPx > 0) {
                        cutoutDp = Math.max(24, Math.min(54, Math.round(topPx / density)));
                    }
                }
            }
        } catch (Exception ignored) { }

        return String.format(
            Locale.US,
            "{\"batteryPct\":%d,\"isCharging\":%b,\"isPowerSave\":%b,\"signalLevel\":%d,\"netType\":\"%s\",\"wifiLevel\":%d,\"cutoutDp\":%d}",
            batteryPct, isCharging, isPowerSave, signalLevel, netType, wifiLevel, cutoutDp
        );
    }

    private volatile boolean apkDownloadInProgress = false;

    private void emitApkInstallProgress(String status, int pct, String detail) {
        String safeStatus = status == null ? "" : status.replace("'", "");
        String safeDetail = detail == null ? "" : detail.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
        String js = String.format(
            Locale.US,
            "(function(){ if(typeof window.onNativeApkInstallProgress==='function'){ window.onNativeApkInstallProgress({status:'%s',pct:%d,detail:'%s'}); } })()",
            safeStatus, pct, safeDetail
        );
        evalJsOnUi(js);
    }

    private boolean startInAppApkUpdate(final String downloadUrl, final String versionName) {
        if (downloadUrl == null || !downloadUrl.startsWith("https://github.com/CyberMedina/echopotify-android/releases/download/")) {
            emitApkInstallProgress("error", 0, "URL de APK no autorizada");
            return false;
        }
        if (apkDownloadInProgress) {
            return true;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                if (!getPackageManager().canRequestPackageInstalls()) {
                    emitApkInstallProgress("permission_required", 0, "Activa 'Instalar apps desconocidas' y vuelve a tocar Actualizar");
                    runOnUiThread(() -> {
                        try {
                            Intent permIntent = new Intent(
                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:" + getPackageName())
                            );
                            permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(permIntent);
                        } catch (Exception e) {
                            emitApkInstallProgress("error", 0, "No se pudo abrir ajustes de instalación: " + e.getMessage());
                        }
                    });
                    return false;
                }
            } catch (Exception ignored) { }
        }

        apkDownloadInProgress = true;
        emitApkInstallProgress("downloading", 0, "Conectando…");

        new Thread(() -> {
            java.io.File outFile = null;
            try {
                java.io.File dir = new java.io.File(getCacheDir(), "apk_updates");
                if (!dir.exists()) dir.mkdirs();
                // Clean old cached APKs
                java.io.File[] old = dir.listFiles();
                if (old != null) {
                    for (java.io.File f : old) {
                        try { f.delete(); } catch (Exception ignored) { }
                    }
                }
                String safeVer = (versionName != null ? versionName : "latest").replaceAll("[^0-9A-Za-z._-]", "");
                if (safeVer.isEmpty()) safeVer = "latest";
                outFile = new java.io.File(dir, "SpotiEcho-" + safeVer + ".apk");

                String currentUrl = downloadUrl;
                java.net.HttpURLConnection conn = null;
                for (int hops = 0; hops < 6; hops++) {
                    java.net.URL u = new java.net.URL(currentUrl);
                    conn = (java.net.HttpURLConnection) u.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setRequestProperty("User-Agent", "SpotiEcho-Android-Updater");
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.isEmpty()) throw new java.io.IOException("Redirect vacío");
                        currentUrl = loc;
                        continue;
                    }
                    if (code != 200) {
                        throw new java.io.IOException("HTTP " + code);
                    }
                    break;
                }
                if (conn == null) throw new java.io.IOException("No se pudo conectar");

                long total = conn.getContentLengthLong();
                long downloaded = 0L;
                int lastPct = -1;
                try (java.io.InputStream in = conn.getInputStream();
                     java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        downloaded += n;
                        int pct = total > 0 ? (int) Math.min(99, (downloaded * 100L) / total) : 0;
                        if (pct >= lastPct + 4 || (lastPct < 0 && downloaded > 0)) {
                            lastPct = pct;
                            String mb = String.format(Locale.US, "%.1f MB", downloaded / (1024.0 * 1024.0));
                            emitApkInstallProgress("downloading", pct, mb);
                        }
                    }
                } finally {
                    conn.disconnect();
                }

                if (outFile.length() < 1024 * 1024) {
                    throw new java.io.IOException("Archivo APK incompleto (" + outFile.length() + " B)");
                }

                emitApkInstallProgress("installing", 100, "Abriendo instalador…");
                final java.io.File apkToInstall = outFile;
                runOnUiThread(() -> {
                    try {
                        android.net.Uri apkUri = androidx.core.content.FileProvider.getUriForFile(
                            MainActivity.this,
                            getPackageName() + ".fileprovider",
                            apkToInstall
                        );
                        Intent installIntent = new Intent(Intent.ACTION_VIEW);
                        installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
                        installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(installIntent);
                    } catch (Exception e) {
                        emitApkInstallProgress("error", 0, "Error abriendo instalador: " + e.getMessage());
                    }
                });
            } catch (Exception e) {
                android.util.Log.e("SpotiEcho", "In-app APK download failed", e);
                emitApkInstallProgress("error", 0, e.getMessage() != null ? e.getMessage() : "Error de descarga");
            } finally {
                apkDownloadInProgress = false;
            }
        }, "spotiecho-apk-updater").start();
        return true;
    }

    private void configureWebViewForSpotify() {
        if (this.bridge == null) return;
        WebView webView = this.bridge.getWebView();
        if (webView == null) return;

        webView.setBackgroundColor(Color.parseColor("#0c0f14"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Keep WebView renderer alive while in background (waivedWhenNotVisible=false) so returning
            // to the app shows the exact live screen immediately instead of re-spawning a blank renderer.
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.addJavascriptInterface(new NativeSystemBarsBridge(), "SpotiEchoNative");

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settings.setOffscreenPreRaster(true);
        }

        String ua = settings.getUserAgentString();
        if (ua != null && ua.contains("; wv")) {
            settings.setUserAgentString(ua.replace("; wv", ""));
        }

        webView.setWebViewClient(new BridgeWebViewClient(this.bridge) {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // 1. Instant local App Shell (APK bundled assets + incremental OTA -> <10ms, works offline!)
                if (otaManager != null) {
                    WebResourceResponse shellResp = otaManager.interceptAppShell(request);
                    if (shellResp != null) return shellResp;
                }
                // 2. 200 MB persistent Disk LRU Cache for Spotify covers, logos & Motion Artwork MP4s (with Range 206)
                if (mediaCache != null) {
                    WebResourceResponse mediaResp = mediaCache.interceptMedia(request, isNetworkOffline, isNetworkSaveData);
                    if (mediaResp != null) return mediaResp;
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                super.onPageCommitVisible(view, url);
                mainHandler.postDelayed(() -> webContentReady = true, 220);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                mainHandler.postDelayed(() -> webContentReady = true, 80);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                android.util.Log.w("SpotiEchoWebView", "WebView render process gone (didCrash="
                    + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail != null && detail.didCrash())
                    + ") -> recreating Activity cleanly with Splash");
                runOnUiThread(() -> {
                    hideResumeSnapshotNow();
                    if (!isFinishing() && !isDestroyed()) {
                        recreate();
                    }
                });
                return true;
            }
        });

        webView.setWebChromeClient(new BridgeWebChromeClient(this.bridge) {
            @Override
            public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                if (request == null) return;
                String[] resources = request.getResources();
                for (String resource : resources) {
                    if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(resource)) {
                        runOnUiThread(() ->
                            request.grant(new String[]{ PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID })
                        );
                        return;
                    }
                }
                super.onPermissionRequest(request);
            }
        });
    }
}
