package com.duffyduck.mxrust;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;

/**
 * Foreground media-playback service: MediaSession (lock screen, headset /
 * Bluetooth buttons, system seek bar) + MediaStyle notification with
 * previous / play-pause / next / stop actions. Playback itself stays in
 * PlayerActivity's ExoPlayer (kept alive in the back stack); this service
 * keeps the process foregrounded and routes controls via PlaybackHolder.
 */
public class PlaybackService extends Service {
    public static final String EXTRA_TITLE = "title";
    public static final String ACTION_TOGGLE = "com.duffyduck.mxrust.TOGGLE";
    public static final String ACTION_NEXT = "com.duffyduck.mxrust.NEXT";
    public static final String ACTION_PREV = "com.duffyduck.mxrust.PREV";
    public static final String ACTION_STOP = "com.duffyduck.mxrust.STOP";
    public static final String ACTION_UPDATE = "com.duffyduck.mxrust.UPDATE";
    private static final String CHANNEL = "playback";
    private static final int NOTIF_ID = 1;

    /** True while the foreground service is up; PlayerActivity checks
     *  this instead of restarting the service on every app-switch. */
    public static volatile boolean running = false;
    private MediaSession session;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String artUri = "";
    private Bitmap art;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        I18n.load(this);
        session = new MediaSession(this, "MxRust");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { toggleIf(false); }
            @Override public void onPause() { toggleIf(true); }
            @Override public void onSkipToNext() { if (ctl() != null) ctl().next(); refresh(); }
            @Override public void onSkipToPrevious() { if (ctl() != null) ctl().previous(); refresh(); }
            @Override public void onSeekTo(long pos) { if (ctl() != null) ctl().seekTo(pos); refresh(); }
            @Override public void onStop() { stopAll(); }
        });
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setActive(true);
    }

    private PlaybackHolder.Controller ctl() { return PlaybackHolder.controller; }

    private void toggleIf(boolean wantPlaying) {
        PlaybackHolder.Controller c = ctl();
        if (c != null && c.isPlaying() == wantPlaying) c.togglePlayPause();
        refresh();
        handler.postDelayed(this::refresh, 350);
    }

    private void stopAll() {
        running = false;
        PlaybackHolder.Controller c = ctl();
        if (c != null) c.stopPlayback();
        stopForeground(true);
        stopSelf();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) { stopAll(); return START_NOT_STICKY; }
        PlaybackHolder.Controller c = ctl();
        if (c != null) {
            if (ACTION_TOGGLE.equals(action)) c.togglePlayPause();
            else if (ACTION_NEXT.equals(action)) c.next();
            else if (ACTION_PREV.equals(action)) c.previous();
        }
        refresh();
        if (!ACTION_UPDATE.equals(action))
            handler.postDelayed(this::refresh, 350);
        return START_STICKY;
    }

    /** Rebuild session state + notification from the live player. */
    private void refresh() {
        PlaybackHolder.Controller c = ctl();
        String title = c != null && c.title() != null ? c.title() : "MX Rust";
        boolean playing = c != null && c.isPlaying();
        long pos = c != null ? c.positionMs() : 0;
        long dur = c != null ? c.durationMs() : 0;
        float speed = c != null ? c.speed() : 1f;
        String uri = c != null ? c.uri() : null;

        if (uri != null && !uri.equals(artUri)) {
            artUri = uri;
            art = null;
            final String loadUri = uri;
            new Thread(() -> {
                Bitmap bmp = loadArt(loadUri);
                if (bmp != null && loadUri.equals(artUri)) {
                    art = bmp;
                    handler.post(this::refresh);
                }
            }).start();
        }

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_STOP;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        pos, playing ? speed : 0f, SystemClock.elapsedRealtime())
                .build());
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "MX Rust");
        if (dur > 0) meta.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        if (art != null) meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(meta.build());

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    I18n.t("پخش در پس‌زمینه", "Background play", "Фоновое воспроизведение", "التشغيل في الخلفية"),
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, PlayerActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText("MX Rust")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(contentPi)
                .setDeleteIntent(actionIntent(ACTION_STOP, 4))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_previous,
                        I18n.t("قبلی", "Previous", "Назад", "السابق"), actionIntent(ACTION_PREV, 1))
                .addAction(playing ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        playing ? I18n.t("توقف", "Pause", "Пауза", "إيقاف مؤقت")
                                : I18n.t("پخش", "Play", "Воспроизвести", "تشغيل"),
                        actionIntent(ACTION_TOGGLE, 2))
                .addAction(android.R.drawable.ic_media_next,
                        I18n.t("بعدی", "Next", "Вперёд", "التالي"), actionIntent(ACTION_NEXT, 3))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        if (art != null) b.setLargeIcon(art);
        if (dur > 0) {
            b.setProgress((int) Math.min(dur, Integer.MAX_VALUE),
                    (int) Math.min(pos, Integer.MAX_VALUE), false);
        }
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) {
            try { startForeground(NOTIF_ID, n); } catch (Throwable ignored2) {}
        }
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Bitmap loadArt(String uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, Uri.parse(uri));
            byte[] pic = r.getEmbeddedPicture();
            Bitmap bmp = null;
            if (pic != null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= 256) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
            } else if (Build.VERSION.SDK_INT >= 27) {
                // Video: a small frame as artwork (never full-size).
                bmp = r.getScaledFrameAtTime(5_000_000,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144);
            }
            if (bmp != null && bmp.getWidth() > 256) {
                int h = Math.max(1, bmp.getHeight() * 256 / bmp.getWidth());
                bmp = Bitmap.createScaledBitmap(bmp, 256, h, true);
            }
            return bmp;
        } catch (Throwable t) {
            return null;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

    @Override public void onDestroy() {
        running = false;
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        super.onDestroy();
    }
}
