package com.monoplay.app;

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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public class PlaybackService extends Service {
    public static final String CHANNEL_ID = "hieumusic_playback";
    public static final int NOTIF_ID = 1001;

    public static final String ACTION_PLAY_TRACK = "com.monoplay.app.PLAY_TRACK";
    public static final String ACTION_TOGGLE = "com.monoplay.app.TOGGLE";
    public static final String ACTION_NEXT = "com.monoplay.app.NEXT";
    public static final String ACTION_PREV = "com.monoplay.app.PREV";
    public static final String ACTION_STOP = "com.monoplay.app.STOP";
    public static final String ACTION_SEEK = "com.monoplay.app.SEEK";
    public static final String ACTION_REFRESH_NOTIF = "com.monoplay.app.REFRESH_NOTIF";

    public static final String ACTION_RANDOM = "com.monoplay.app.RANDOM";
    public static final String ACTION_SLEEP = "com.monoplay.app.SLEEP";

    public static final String EXTRA_PLAYLIST_ID = "playlist_id";
    public static final String EXTRA_TRACK_ID = "track_id";
    public static final String EXTRA_SEEK_MS = "seek_ms";

    private static final int PCM_CHUNK_SAMPLES = 4096; // 8 KB reusable buffer

    public final class LocalBinder extends Binder {
        public PlaybackService getService() {
            return PlaybackService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private volatile boolean serviceRunning = false;
    private Thread audioThread;
    private AudioTrack audioTrack;
    private int currentSampleRate = 0;
    /** Audio still queued ahead of the speaker while the blocking stream is kept full. */
    private volatile long outputLatencyMs = 0;

    private MediaSession mediaSession;
    private NotificationManager notifManager;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;
    private Bitmap monoArt;
    private boolean noisyRegistered = false;
    private boolean resumeOnFocusGain = false;
    private final android.os.Handler discordHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable discordTicker = new Runnable() {
        @Override public void run() {
            try {
                DiscordSession.tick(PlaybackService.this);
            } catch (Throwable ignored) {
                return;
            }
            syncDiscordPresence();
            if (serviceRunning) discordHandler.postDelayed(this, 250L);
        }
    };

    private void syncDiscordPresence() {
        try {
            Models.Snapshot snap = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson());
            long heardMs = Math.max(0L, snap.positionMs - outputLatencyMs);
            String line = snap.isPlaying ? Lyrics.lineAt(this, snap.currentTrackId,
                    snap.currentTitle, snap.durationMs, heardMs + Lyrics.leadMs(this)) : "";
            DiscordBridge.nativeUpdate(
                    (snap.queueLen > 0 && snap.currentIndex >= 0
                            ? (snap.currentIndex + 1) + "/" + snap.queueLen + " • " + snap.currentTitle
                            : snap.currentTitle).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    (snap.isPlaying ? DiscordCover.urlFor(this, snap.currentCoverFile) : "")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    (line.isEmpty() ? "Made By THieu" : line)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    heardMs,
                    snap.durationMs,
                    snap.isPlaying
            );
        } catch (Throwable ignored) {
            // Presence must never interrupt audio playback.
        }
    }

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                NativeBridge.nativePause();
                releaseWakeLock();
                updateNotificationAndSession();
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocusGain = false;
            NativeBridge.nativePause();
            releaseWakeLock();
            updateNotificationAndSession();
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            // Short notification sounds: lower the volume instead of stopping.
            AudioTrack t = audioTrack;
            if (t != null) try { t.setVolume(0.25f); } catch (Exception ignored) {}
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            Models.Snapshot snap = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson());
            resumeOnFocusGain = snap.isPlaying;
            NativeBridge.nativePause();
            releaseWakeLock();
            updateNotificationAndSession();
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN && !resumeOnFocusGain) {
            AudioTrack t = audioTrack;
            if (t != null) try { t.setVolume(1f); } catch (Exception ignored) {}
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            AudioTrack t = audioTrack;
            if (t != null) try { t.setVolume(1f); } catch (Exception ignored) {}
            resumeOnFocusGain = false;
            NativeBridge.nativeResume();
            acquireWakeLock();
            updateNotificationAndSession();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        NativeBridge.nativeInit(getFilesDir().getAbsolutePath());
        try {
            DiscordBridge.nativeStart();
            discordHandler.post(discordTicker);
        } catch (Throwable ignored) {
            // Keep the player usable if Discord is unavailable or SDK initialization fails.
        }

        notifManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HieuMusic::Playback");
            wakeLock.setReferenceCounted(false);
        }

        monoArt = createMonochromeArtwork();
        createNotificationChannel();
        initMediaSession();
        registerNoisyReceiver();
        startAudioThread();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifManager != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription(getString(R.string.channel_desc));
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            notifManager.createNotificationChannel(ch);
        }
    }

    private void initMediaSession() {
        mediaSession = new MediaSession(this, "HieuMusicSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            /** Earbuds: one tap skips to the next song, double tap plays/pauses. */
            @Override
            public boolean onMediaButtonEvent(Intent intent) {
                android.view.KeyEvent key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                int code = key == null ? 0 : key.getKeyCode();
                boolean tap = code == android.view.KeyEvent.KEYCODE_HEADSETHOOK
                        || code == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || code == android.view.KeyEvent.KEYCODE_MEDIA_PLAY
                        || code == android.view.KeyEvent.KEYCODE_MEDIA_PAUSE;
                boolean doubleTap = code == android.view.KeyEvent.KEYCODE_MEDIA_NEXT;
                if (!tap && !doubleTap) return super.onMediaButtonEvent(intent);
                if (key.getAction() != android.view.KeyEvent.ACTION_DOWN || key.getRepeatCount() > 0) return true;
                boolean playing = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson()).isPlaying;
                if (!playing) onPlay();
                else if (doubleTap) onPause();
                else onSkipToNext();
                return true;
            }

            @Override
            public void onPlay() {
                requestFocus();
                NativeBridge.nativeResume();
                acquireWakeLock();
                updateNotificationAndSession();
            }

            @Override
            public void onPause() {
                NativeBridge.nativePause();
                releaseWakeLock();
                updateNotificationAndSession();
            }

            @Override
            public void onSkipToNext() {
                requestFocus();
                NativeBridge.nativeNext();
                acquireWakeLock();
                updateNotificationAndSession();
            }

            @Override
            public void onSkipToPrevious() {
                requestFocus();
                NativeBridge.nativePrev();
                acquireWakeLock();
                updateNotificationAndSession();
            }

            @Override
            public void onSeekTo(long pos) {
                NativeBridge.nativeSeekMs(pos);
                updateNotificationAndSession();
            }

            @Override
            public void onStop() {
                handleStop();
            }
        });
        mediaSession.setActive(true);
    }

    private void registerNoisyReceiver() {
        if (noisyRegistered) return;
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
        noisyRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NativeBridge.nativeInit(getFilesDir().getAbsolutePath());
        String action = intent != null ? intent.getAction() : null;

        if (ACTION_RANDOM.equals(action)) {
            ensureForegroundAndNotify();
            acquireWakeLock();
            // Give Android a moment to route audio to the headset.
            discordHandler.postDelayed(this::playRandom, 2000L);
        } else if (ACTION_SLEEP.equals(action)) {
            discordHandler.removeCallbacks(sleepTask);
            int minutes = intent.getIntExtra("minutes", 0);
            if (minutes > 0) discordHandler.postDelayed(sleepTask, minutes * 60_000L);
        } else if (ACTION_PLAY_TRACK.equals(action)) {
            String pid = intent.getStringExtra(EXTRA_PLAYLIST_ID);
            String tid = intent.getStringExtra(EXTRA_TRACK_ID);
            if (pid != null && tid != null) {
                requestFocus();
                String res = NativeBridge.nativePlayTrack(pid, tid);
                if (res != null && res.contains("\"ok\":false")) {
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    h.post(() -> android.widget.Toast.makeText(
                            PlaybackService.this,
                            "Không thể phát file MP3 này",
                            android.widget.Toast.LENGTH_SHORT
                    ).show());
                } else {
                    acquireWakeLock();
                }
                ensureForegroundAndNotify();
            }
        } else if (ACTION_TOGGLE.equals(action)) {
            boolean nowPlaying = NativeBridge.nativeTogglePlayPause();
            if (nowPlaying) {
                requestFocus();
                acquireWakeLock();
            } else {
                releaseWakeLock();
            }
            ensureForegroundAndNotify();
        } else if (ACTION_NEXT.equals(action)) {
            requestFocus();
            boolean playing = NativeBridge.nativeNext();
            if (playing) acquireWakeLock(); else releaseWakeLock();
            ensureForegroundAndNotify();
        } else if (ACTION_PREV.equals(action)) {
            requestFocus();
            boolean playing = NativeBridge.nativePrev();
            if (playing) acquireWakeLock(); else releaseWakeLock();
            ensureForegroundAndNotify();
        } else if (ACTION_SEEK.equals(action)) {
            long ms = intent.getLongExtra(EXTRA_SEEK_MS, 0L);
            NativeBridge.nativeSeekMs(ms);
            updateNotificationAndSession();
        } else if (ACTION_REFRESH_NOTIF.equals(action)) {
            updateNotificationAndSession();
        } else if (ACTION_STOP.equals(action)) {
            handleStop();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private final Runnable sleepTask = () -> {
        resumeOnFocusGain = false;
        NativeBridge.nativePause();
        releaseWakeLock();
        updateNotificationAndSession();
    };

    private void playRandom() {
        java.util.List<Models.TrackItem> all = Models.TrackItem.parseList(
                NativeBridge.nativeGetPlaylistTracksJson(Models.ALL_PLAYLIST_ID));
        if (all.isEmpty()) {
            handleStop();
            return;
        }
        requestFocus();
        String id = all.get(new java.util.Random().nextInt(all.size())).id;
        NativeBridge.nativePlayTrack(Models.ALL_PLAYLIST_ID, id);
        updateNotificationAndSession();
    }

    private void handleStop() {
        resumeOnFocusGain = false;
        NativeBridge.nativeStop();
        releaseWakeLock();
        abandonFocus();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void ensureForegroundAndNotify() {
        Notification n = buildNotification(Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson()));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception ignored) {
            if (notifManager != null) notifManager.notify(NOTIF_ID, n);
        }
        updateMediaSession(Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson()));
    }

    public void updateNotificationAndSession() {
        Models.Snapshot snap = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson());
        updateMediaSession(snap);
        // Also reached from the audio thread; the SDK is main-thread only here.
        discordHandler.post(this::syncDiscordPresence);
        if (notifManager != null && (snap.isPlaying || snap.isPaused || !snap.currentTrackId.isEmpty())) {
            notifManager.notify(NOTIF_ID, buildNotification(snap));
        }
    }

    private void updateMediaSession(Models.Snapshot snap) {
        if (mediaSession == null) return;
        String title = snap.currentTitle.isEmpty() ? "HieuMusic" : snap.currentTitle;
        String artistLine = snap.currentArtist.isEmpty()
                ? snap.activePlaylistName
                : snap.currentArtist + " • " + snap.activePlaylistName;

        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artistLine)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, snap.activePlaylistName)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, snap.durationMs);
        if (monoArt != null) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artworkFor(snap));
        }
        mediaSession.setMetadata(meta.build());

        int state = snap.isPlaying
                ? PlaybackState.STATE_PLAYING
                : (snap.isPaused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_STOPPED);
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_STOP;
        PlaybackState pbState = new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, snap.positionMs, snap.isPlaying ? 1.0f : 0f)
                .build();
        mediaSession.setPlaybackState(pbState);
    }

    private Bitmap artworkFor(Models.Snapshot snap) {
        Bitmap cover = Covers.load(this, snap.currentCoverFile, 512);
        return cover != null ? cover : monoArt;
    }

    private Notification buildNotification(Models.Snapshot snap) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        PendingIntent prevPi = serviceActionPi(ACTION_PREV, 1);
        PendingIntent togglePi = serviceActionPi(ACTION_TOGGLE, 2);
        PendingIntent nextPi = serviceActionPi(ACTION_NEXT, 3);
        PendingIntent stopPi = serviceActionPi(ACTION_STOP, 4);

        String title = snap.currentTitle.isEmpty() ? "HieuMusic" : snap.currentTitle;
        String subtitle = snap.activePlaylistName;
        if (snap.queueLen > 0 && snap.currentIndex >= 0) {
            subtitle = (snap.currentIndex + 1) + "/" + snap.queueLen + " • " + snap.activePlaylistName;
        }

        int toggleIcon = snap.isPlaying ? R.drawable.ic_pause : R.drawable.ic_play;
        String toggleLabel = snap.isPlaying ? "Tạm dừng" : "Phát";

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_note)
                .setLargeIcon(artworkFor(snap))
                .setContentTitle(title)
                .setContentText(subtitle)
                .setContentIntent(contentPi)
                .setDeleteIntent(stopPi)
                .setOngoing(snap.isPlaying)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(Color.BLACK)
                .setColorized(true)
                .addAction(new Notification.Action.Builder(R.drawable.ic_prev, "Trước", prevPi).build())
                .addAction(new Notification.Action.Builder(toggleIcon, toggleLabel, togglePi).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_next, "Tiếp", nextPi).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        return b.build();
    }

    private PendingIntent serviceActionPi(String action, int reqCode) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void startAudioThread() {
        serviceRunning = true;
        audioThread = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            short[] pcm = new short[PCM_CHUNK_SAMPLES];

            String fadeTrack = "";
            int fadeDone = 0;
            long lastMs = 0;

            while (serviceRunning) {
                int n = NativeBridge.nativeReadPcm(pcm);
                if (n > 0) {
                    ensureAudioTrack(NativeBridge.nativeSampleRate());
                    if (audioTrack != null) {
                        if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                            try {
                                audioTrack.play();
                            } catch (Exception ignored) {
                            }
                        }
                        Models.Snapshot now = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson());
                        String id = now.currentTrackId;
                        if (!id.equals(fadeTrack)) {
                            fadeTrack = id;
                            fadeDone = 0;
                            lastMs = 0;
                        }
                        int fade = Settings.prefs(this).getBoolean("fade", true) ? currentSampleRate * 2 : 0;
                        NativeBridge.nativeApplyGain(pcm, n, Settings.volume(this, id), fadeDone, fade);
                        fadeDone = Math.min(fadeDone + n / 2, 10_000_000);
                        audioTrack.write(pcm, 0, n);
                        // Only when playback crosses the mark, so seeking past it does not skip.
                        long cut = Settings.prefs(this).getLong("cut_" + id, 0L);
                        boolean reached = cut > 0 && lastMs < cut && now.positionMs >= cut
                                && now.positionMs - lastMs < 2000;
                        lastMs = now.positionMs;
                        if (reached) {
                            fadeDone = 0;
                            lastMs = 0;
                            if (!NativeBridge.nativeAutoNext()) releaseWakeLock();
                            updateNotificationAndSession();
                        }
                    }
                } else if (n == -2) {
                    // Track automatically advanced in Rust engine -> refresh notification & session.
                    updateNotificationAndSession();
                } else if (n == -1) {
                    // Playlist ended with repeat off.
                    releaseWakeLock();
                    if (audioTrack != null && audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        try {
                            audioTrack.pause();
                            audioTrack.flush();
                        } catch (Exception ignored) {
                        }
                    }
                    updateNotificationAndSession();
                    try {
                        Thread.sleep(60);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                } else {
                    if (audioTrack != null && audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        try {
                            audioTrack.pause();
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        Thread.sleep(35);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
            releaseAudioTrack();
        }, "HieuMusic-Audio");
        audioThread.start();
    }

    private void ensureAudioTrack(int sampleRate) {
        if (sampleRate <= 0) sampleRate = 44100;
        if (audioTrack != null && currentSampleRate == sampleRate) {
            return;
        }
        releaseAudioTrack();
        int minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        // About 350 ms of stereo 16-bit, enough to ride out scheduling stalls on app switches.
        int bufBytes = Math.max(minBuf * 4, sampleRate * 4 * 35 / 100);
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        currentSampleRate = sampleRate;
        outputLatencyMs = audioTrack.getBufferSizeInFrames() * 1000L / sampleRate;
    }

    private void releaseAudioTrack() {
        if (audioTrack != null) {
            try {
                audioTrack.stop();
            } catch (Exception ignored) {
            }
            try {
                audioTrack.release();
            } catch (Exception ignored) {
            }
            audioTrack = null;
            currentSampleRate = 0;
        }
    }

    private void requestFocus() {
        if (audioManager == null) return;
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build();
        audioManager.requestAudioFocus(focusRequest);
    }

    private void abandonFocus() {
        if (audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire(4 * 60 * 60 * 1000L);
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    /** Generates a compact 128x128 RGB_565 monochrome vinyl cover (~32 KB RAM). */
    private Bitmap createMonochromeArtwork() {
        int sz = 128;
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.BLACK);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(Color.parseColor("#333333"));
        p.setStrokeWidth(2f);
        for (int r = 52; r >= 22; r -= 7) {
            c.drawCircle(sz / 2f, sz / 2f, r, p);
        }

        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.WHITE);
        c.drawCircle(sz / 2f, sz / 2f, 16f, p);

        p.setColor(Color.BLACK);
        c.drawCircle(sz / 2f, sz / 2f, 4f, p);
        return bmp;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        serviceRunning = false;
        discordHandler.removeCallbacksAndMessages(null);
        try { DiscordBridge.nativeStop(); } catch (Throwable ignored) {}
        if (audioThread != null) {
            audioThread.interrupt();
        }
        releaseAudioTrack();
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyRegistered = false;
        }
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        releaseWakeLock();
        abandonFocus();
        if (monoArt != null) {
            monoArt.recycle();
            monoArt = null;
        }
        super.onDestroy();
    }
}
