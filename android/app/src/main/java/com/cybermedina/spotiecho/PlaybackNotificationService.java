package com.cybermedina.spotiecho;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media.VolumeProviderCompat;
import androidx.media.app.NotificationCompat.MediaStyle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PlaybackNotificationService extends Service {

    public static final String CHANNEL_ID = "spotiecho_media_playback";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_UPDATE = "com.cybermedina.spotiecho.ACTION_UPDATE";
    public static final String ACTION_PREV = "com.cybermedina.spotiecho.ACTION_PREV";
    public static final String ACTION_PLAY_PAUSE = "com.cybermedina.spotiecho.ACTION_PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.cybermedina.spotiecho.ACTION_NEXT";
    public static final String ACTION_TOGGLE_LIKE = "com.cybermedina.spotiecho.ACTION_TOGGLE_LIKE";

    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ALBUM = "album";
    public static final String EXTRA_COVER_URL = "coverUrl";
    public static final String EXTRA_IS_PLAYING = "isPlaying";
    public static final String EXTRA_DURATION_MS = "durationMs";
    public static final String EXTRA_POSITION_MS = "positionMs";
    public static final String EXTRA_IS_LIKED = "isLiked";

    private static volatile PlaybackNotificationService activeService = null;
    private static volatile boolean desiredRemoteVolume = false;
    private static volatile int desiredRemoteVolumePct = 50;

    private MediaSessionCompat mediaSession;
    private VolumeProviderCompat remoteVolumeProvider = null;
    private boolean remoteVolumeMode = false;
    private int remoteVolumePct = 50;
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean noisyReceiverRegistered = false;

    private String curTitle = "";
    private String curArtist = "";
    private String curAlbum = "";
    private String curCoverUrl = "";
    private Bitmap curBitmap = null;
    private boolean curPlaying = false;
    private boolean curLiked = false;
    private long curDurationMs = 0L;
    private long curPositionMs = 0L;

    private void handleMediaControl(String action, long seekMs) {
        if (MainActivity.isActivityInForeground()) {
            MainActivity.dispatchNativeMediaAction(action, seekMs >= 0L ? (seekMs / 1000.0) : -1);
            return;
        }
        if ("toggle_like".equals(action)) {
            MainActivity.dispatchNativeMediaAction(action, -1);
            return;
        }
        try {
            MobileLibrespotEngine.getInstance(this).handleNotificationControl(action, seekMs);
        } catch (Exception ignored) { }
    }

    private final BroadcastReceiver becomingNoisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()) && curPlaying) {
                android.util.Log.i("SpotiEchoMedia", "Audio becoming noisy (headphones/BT disconnected) -> pausing");
                handleMediaControl("pause", -1L);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        initPowerAndWifiLocks();

        mediaSession = new MediaSessionCompat(this, "SpotiEchoMediaSession");
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                handleMediaControl("play", -1L);
            }

            @Override
            public void onPause() {
                handleMediaControl("pause", -1L);
            }

            @Override
            public void onSkipToNext() {
                handleMediaControl("next", -1L);
            }

            @Override
            public void onSkipToPrevious() {
                handleMediaControl("prev", -1L);
            }

            @Override
            public void onSeekTo(long posMs) {
                handleMediaControl("seek", posMs);
            }

            @Override
            public void onCustomAction(String action, Bundle extras) {
                if (ACTION_TOGGLE_LIKE.equals(action)) {
                    handleMediaControl("toggle_like", -1L);
                }
            }
        });
        mediaSession.setActive(true);
        activeService = this;
        if (desiredRemoteVolume) {
            applyRemoteVolumeMode(true, desiredRemoteVolumePct);
        }
    }

    public static void setRemoteVolumeMode(boolean isRemote, int volumePct) {
        final int clamped = Math.max(0, Math.min(100, volumePct));
        desiredRemoteVolume = isRemote;
        desiredRemoteVolumePct = clamped;
        final PlaybackNotificationService svc = activeService;
        if (svc != null) {
            svc.mainHandler.post(() -> svc.applyRemoteVolumeMode(isRemote, clamped));
        }
    }

    private void applyRemoteVolumeMode(boolean isRemote, int volumePct) {
        if (mediaSession == null) return;
        int clamped = Math.max(0, Math.min(100, volumePct));
        try {
            if (isRemote) {
                if (!remoteVolumeMode || remoteVolumeProvider == null) {
                    remoteVolumePct = clamped;
                    remoteVolumeMode = true;
                    remoteVolumeProvider = new VolumeProviderCompat(
                            VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, 100, clamped) {
                        @Override
                        public void onAdjustVolume(int direction) {
                            if (direction == 0) return;
                            int next = Math.max(0, Math.min(100, remoteVolumePct + (direction > 0 ? 6 : -6)));
                            remoteVolumePct = next;
                            desiredRemoteVolumePct = next;
                            setCurrentVolume(next);
                            MainActivity.dispatchRemoteVolumeToWeb(next);
                        }

                        @Override
                        public void onSetVolumeTo(int volume) {
                            int next = Math.max(0, Math.min(100, volume));
                            remoteVolumePct = next;
                            desiredRemoteVolumePct = next;
                            setCurrentVolume(next);
                            MainActivity.dispatchRemoteVolumeToWeb(next);
                        }
                    };
                    mediaSession.setPlaybackToRemote(remoteVolumeProvider);
                    mediaSession.setActive(true);
                } else if (remoteVolumePct != clamped) {
                    remoteVolumePct = clamped;
                    remoteVolumeProvider.setCurrentVolume(clamped);
                }
            } else if (remoteVolumeMode) {
                remoteVolumeMode = false;
                remoteVolumeProvider = null;
                mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC);
            }
        } catch (Exception ignored) { }
    }

    private void initPowerAndWifiLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpotiEcho:PlaybackWakeLock");
                wakeLock.setReferenceCounted(false);
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "SpotiEcho:PlaybackWifiLock");
                wifiLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) { }
    }

    private void syncRuntimeLocksAndAudioFocus(boolean playing) {
        // Note: Chromium WebView's AudioFocusDelegate natively manages Android AudioFocus for Web Playback SDK.
        // Requesting a second AudioFocus here would steal focus from our own WebView and pause playback!
        if (playing) {
            registerBecomingNoisy();
            try {
                if (wakeLock != null && !wakeLock.isHeld()) {
                    wakeLock.acquire(4 * 60 * 60 * 1000L);
                }
                // Note: Android ForegroundService (mediaPlayback) keeps network alive without
                // pinning the Wi-Fi radio in high-power WIFI_MODE_FULL_LOW_LATENCY mode.
            } catch (Exception ignored) { }
        } else {
            unregisterBecomingNoisy();
            releasePowerAndWifiLocks();
        }
    }

    private void releasePowerAndWifiLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) { }
    }

    private void registerBecomingNoisy() {
        if (noisyReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(becomingNoisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(becomingNoisyReceiver, filter);
            }
            noisyReceiverRegistered = true;
        } catch (Exception ignored) { }
    }

    private void unregisterBecomingNoisy() {
        if (!noisyReceiverRegistered) return;
        try {
            unregisterReceiver(becomingNoisyReceiver);
        } catch (Exception ignored) { }
        noisyReceiverRegistered = false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_PREV.equals(action)) {
            handleMediaControl("prev", -1L);
            return START_STICKY;
        }
        if (ACTION_PLAY_PAUSE.equals(action)) {
            handleMediaControl(curPlaying ? "pause" : "play", -1L);
            return START_STICKY;
        }
        if (ACTION_NEXT.equals(action)) {
            handleMediaControl("next", -1L);
            return START_STICKY;
        }
        if (ACTION_TOGGLE_LIKE.equals(action)) {
            handleMediaControl("toggle_like", -1L);
            return START_STICKY;
        }

        if (ACTION_UPDATE.equals(action)) {
            String title = intent.getStringExtra(EXTRA_TITLE);
            if (title == null || title.trim().isEmpty()) {
                syncRuntimeLocksAndAudioFocus(false);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            }
            curTitle = title.trim();
            curArtist = intent.getStringExtra(EXTRA_ARTIST);
            if (curArtist == null) curArtist = "SpotiEcho";
            curAlbum = intent.getStringExtra(EXTRA_ALBUM);
            if (curAlbum == null) curAlbum = "";
            curPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, false);
            curDurationMs = Math.max(0L, intent.getLongExtra(EXTRA_DURATION_MS, 0L));
            curPositionMs = Math.max(0L, intent.getLongExtra(EXTRA_POSITION_MS, 0L));
            if (intent.hasExtra(EXTRA_IS_LIKED)) {
                curLiked = intent.getBooleanExtra(EXTRA_IS_LIKED, false);
            }

            syncRuntimeLocksAndAudioFocus(curPlaying);

            String nextCover = intent.getStringExtra(EXTRA_COVER_URL);
            if (nextCover == null) nextCover = "";
            boolean coverChanged = !nextCover.equals(curCoverUrl);
            if (coverChanged) {
                curCoverUrl = nextCover;
                if (nextCover.isEmpty() || nextCover.startsWith("data:")) {
                    curBitmap = null;
                } else {
                    loadCoverAsync(nextCover);
                }
            }

            publishNotification();
        }
        return START_STICKY;
    }

    private void loadCoverAsync(final String urlStr) {
        artExecutor.execute(() -> {
            Bitmap bmp = NativeMediaDiskCache.getInstance(PlaybackNotificationService.this)
                .getOrDownloadCoverBitmap(urlStr);
            if (bmp != null && urlStr.equals(curCoverUrl)) {
                curBitmap = bmp;
                publishNotification();
            }
        });
    }

    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile boolean isForegroundActive = false;
    public static boolean isRunningInForeground() {
        return isForegroundActive;
    }
    private final Runnable deferredDemoteForeground = () -> {
        if (!curPlaying && isForegroundActive) {
            try {
                stopForeground(STOP_FOREGROUND_DETACH);
                isForegroundActive = false;
                android.util.Log.i("SpotiEchoMedia", "Demoted foreground service after 30s idle pause");
            } catch (Exception ignored) { }
        }
    };

    private void publishNotification() {
        if (mediaSession == null) return;

        MediaMetadataCompat.Builder metaBuilder = new MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, curTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, curArtist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, curAlbum)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, curDurationMs);
        if (curBitmap != null) {
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, curBitmap);
        }
        mediaSession.setMetadata(metaBuilder.build());

        long actions = PlaybackStateCompat.ACTION_PLAY
            | PlaybackStateCompat.ACTION_PAUSE
            | PlaybackStateCompat.ACTION_PLAY_PAUSE
            | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
            | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            | PlaybackStateCompat.ACTION_SEEK_TO;

        int heartIcon = curLiked ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline;
        String heartLabel = curLiked ? "Quitar de Me gusta" : "Me gusta";

        PlaybackStateCompat state = new PlaybackStateCompat.Builder()
            .setActions(actions)
            .addCustomAction(new PlaybackStateCompat.CustomAction.Builder(
                ACTION_TOGGLE_LIKE,
                heartLabel,
                heartIcon
            ).build())
            .setState(
                curPlaying ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                curPositionMs,
                curPlaying ? 1.0f : 0.0f
            )
            .build();
        mediaSession.setPlaybackState(state);

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spotiecho)
            .setContentTitle(curTitle)
            .setContentText(curArtist)
            .setSubText(curAlbum.isEmpty() ? null : curAlbum)
            .setContentIntent(contentIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(curPlaying)
            .setShowWhen(false)
            .addAction(android.R.drawable.ic_media_previous, "Anterior", serviceActionIntent(ACTION_PREV, 1))
            .addAction(
                curPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                curPlaying ? "Pausar" : "Reproducir",
                serviceActionIntent(ACTION_PLAY_PAUSE, 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", serviceActionIntent(ACTION_NEXT, 3))
            .addAction(heartIcon, heartLabel, serviceActionIntent(ACTION_TOGGLE_LIKE, 4))
            .setStyle(new MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));

        if (curBitmap != null) {
            builder.setLargeIcon(curBitmap);
        }

        Notification notification = builder.build();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (curPlaying) {
                mainHandler.removeCallbacks(deferredDemoteForeground);
                if (!isForegroundActive) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                    } else {
                        startForeground(NOTIFICATION_ID, notification);
                    }
                    isForegroundActive = true;
                } else if (nm != null) {
                    nm.notify(NOTIFICATION_ID, notification);
                }
            } else {
                if (nm != null) nm.notify(NOTIFICATION_ID, notification);
                // Keep ForegroundService active for 30s so background track transitions
                // (end_of_track -> next track) never lose FGS priority on Android 12+/16!
                mainHandler.removeCallbacks(deferredDemoteForeground);
                if (isForegroundActive) {
                    mainHandler.postDelayed(deferredDemoteForeground, 30_000L);
                }
            }
            android.util.Log.i("SpotiEchoMedia", "Notification published: " + curTitle + " playing=" + curPlaying + " fgs=" + isForegroundActive);
        } catch (Exception e) {
            android.util.Log.e("SpotiEchoMedia", "Failed to publish notification", e);
        }
    }

    private PendingIntent serviceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, PlaybackNotificationService.class);
        i.setAction(action);
        return PendingIntent.getService(
            this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "Reproducción de SpotiEcho",
                NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Controles de reproducción y pantalla de bloqueo");
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        android.util.Log.i("SpotiEchoMedia", "App swiped from Recents (onTaskRemoved) -> stopping audio engine & removing notification");
        try {
            MobileLibrespotEngine.getInstance(this).stop();
        } catch (Exception ignored) { }
        syncRuntimeLocksAndAudioFocus(false);
        try {
            if (mediaSession != null) {
                mediaSession.setActive(false);
            }
        } catch (Exception ignored) { }
        mainHandler.removeCallbacks(deferredDemoteForeground);
        isForegroundActive = false;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Exception ignored) { }
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (activeService == this) {
            activeService = null;
        }
        mainHandler.removeCallbacks(deferredDemoteForeground);
        isForegroundActive = false;
        unregisterBecomingNoisy();
        releasePowerAndWifiLocks();
        artExecutor.shutdownNow();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
