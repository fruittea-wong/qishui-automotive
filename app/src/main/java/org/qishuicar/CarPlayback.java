package org.qishuicar;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONArray;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class CarPlayback extends Service {
    static final int MODE_ORDER = 0;
    static final int MODE_REPEAT_ONE = 1;
    static final int MODE_SHUFFLE = 2;
    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION = 12;
    private static final AtomicInteger ACTIVE_PLAYERS = new AtomicInteger();
    private static final AtomicInteger CREATED_PLAYERS = new AtomicInteger();
    private final Handler main = new Handler();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1), (task, pool) -> {
        if (pool.isShutdown()) return;
        Runnable dropped = pool.getQueue().poll();
        if (dropped instanceof Future<?>) ((Future<?>) dropped).cancel(true);
        pool.execute(task);
    });
    private final ThreadPoolExecutor cacheWorker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(3), (task, pool) -> {
        if (pool.isShutdown()) return;
        Runnable dropped = pool.getQueue().poll();
        if (dropped instanceof Future<?>) ((Future<?>) dropped).cancel(true);
        pool.execute(task);
    });
    private final List<Track> queue = new ArrayList<>();
    private final List<Track> queueView = Collections.unmodifiableList(queue);
    private final IBinder binder = new LocalBinder();
    private final Runnable idle = this::releasePausedPlayer;
    private final Runnable checkpoint = new Runnable() {
        @Override public void run() {
            if (playing()) {
                storePosition();
                int sec = Catalog.checkpointSec(CarPlayback.this);
                if (sec > 0) main.postDelayed(this, sec * 1000L);
            }
        }
    };
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            AppLog.i("player", "audio becoming noisy -> pause");
            pause(false);
        }
    };

    private AudioManager audio;
    private AudioAttributes attributes;
    private MediaSession session;
    private MediaPlayer player;
    private Future<?> resolver;
    private Runnable timeout;
    private Runnable listener;
    private SharedPreferences saved;
    private int index = -1;
    private int resumePosition;
    private int serial;
    private boolean foreground;
    private boolean loading;
    private boolean prepared;
    private boolean wantsPlay;
    private boolean preview;
    private boolean playingCachedFile;
    private String qualityLabel = "";
    private final AtomicInteger cacheVersion = new AtomicInteger();
    private final java.util.Random rng = new java.util.Random();
    private int playMode = MODE_ORDER;
    private String activeSceneId = "";
    private boolean loadingMoreScene;
    private boolean hasFocus;
    private boolean focusRequested;
    private boolean resumeOnFocus;
    private boolean ducked;
    private volatile String activeOfflineId = "";
    private String error = "";
    private final AudioManager.OnAudioFocusChangeListener focusListener =
            change -> main.post(() -> changeFocus(change));

    final class LocalBinder extends Binder {
        CarPlayback service() { return CarPlayback.this; }
    }

    @Override public void onCreate() {
        super.onCreate();
        AppLog.init(this, Catalog.config(this).getString("orientation", "landscape"));
        AppLog.i("service", "onCreate");
        worker.allowCoreThreadTimeOut(true);
        cacheWorker.allowCoreThreadTimeOut(true);
        saved = getSharedPreferences("queue", MODE_PRIVATE);
        restore();
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        session = new MediaSession(this, "QishuiCar");
        session.setSessionActivity(openApp());
        session.setMediaButtonReceiver(PendingIntent.getBroadcast(this, 10,
                new Intent(this, MediaButtonReceiver.class).setAction(Intent.ACTION_MEDIA_BUTTON),
                PendingIntent.FLAG_IMMUTABLE));
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { AppLog.i("media", "session play"); play(); }
            @Override public void onPause() { AppLog.i("media", "session pause"); pause(false); }
            @Override public void onStop() { AppLog.i("media", "session stop"); stopPlayback(); }
            @Override public void onSkipToNext() { AppLog.i("media", "session next"); skip(1); }
            @Override public void onSkipToPrevious() { AppLog.i("media", "session prev"); skip(-1); }
            @Override public void onSeekTo(long pos) { seek(pos); }
        }, main);
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisy, filter);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "媒体播放",
                    NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(channel);
        }
        update();
    }

    @Override public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean fromFgs = intent != null && intent.getBooleanExtra("fgs", false);
        if (fromFgs && Build.VERSION.SDK_INT >= 26 && !foreground) {
            try {
                startForeground(NOTIFICATION, notification());
                foreground = true;
            } catch (RuntimeException ignored) {
                // Handled below if playback starts.
            }
        }
        String action = intent == null ? null : intent.getAction();
        if ("toggle".equals(action)) toggle();
        else if ("play".equals(action)) play();
        else if ("pause".equals(action)) pause(false);
        else if ("next".equals(action)) skip(1);
        else if ("previous".equals(action)) skip(-1);
        else if ("stop".equals(action)) stopPlayback();
        if (fromFgs && foreground && !wantsPlay && !playing() && !loading) {
            demote();
        }
        return START_NOT_STICKY;
    }

    List<Track> tracks() { return queueView; }
    int index() { return index; }
    Track current() { return index >= 0 && index < queue.size() ? queue.get(index) : null; }
    boolean playing() { return prepared && player != null && player.isPlaying(); }
    boolean loading() { return loading; }
    boolean preview() { return preview; }
    boolean playingFromCache() { return playingCachedFile; }
    String qualityLabel() { return qualityLabel; }
    int cacheVersion() { return cacheVersion.get(); }
    int playMode() { return playMode; }
    String activeSceneId() { return activeSceneId; }

    void cyclePlayMode() {
        playMode = (playMode + 1) % 3;
        if (saved != null) saved.edit().putInt("play_mode", playMode).apply();
        AppLog.i("player", "playMode=" + playMode);
        update();
    }

    void removeAt(int pos) {
        if (pos < 0 || pos >= queue.size()) return;
        if (pos == index) {
            boolean wasPlaying = playing() || loading || wantsPlay;
            queue.remove(pos);
            if (queue.isEmpty()) {
                index = -1;
                stopPlayback();
            } else {
                index = Math.min(pos, queue.size() - 1);
                if (wasPlaying) select(index);
                else {
                    releasePlayer();
                    resumePosition = 0;
                }
            }
        } else {
            queue.remove(pos);
            if (pos < index) index--;
        }
        saveQueue();
        update();
    }
    String protectedOfflineId() {
        return activeOfflineId;
    }

    private void refreshProtectedOfflineId() {
        Track track = current();
        activeOfflineId = track != null && (track.offline || playingCachedFile)
                && (prepared || loading || wantsPlay) ? track.id : "";
    }

    void pruneOfflineQueue(List<Track> remaining) {
        Track active = current();
        java.util.HashSet<String> available = new java.util.HashSet<>();
        for (Track track : remaining) available.add(track.id);
        if (active != null && active.offline && !available.contains(active.id)) {
            stopPlayback();
        }
        for (int i = queue.size() - 1; i >= 0; i--) {
            Track entry = queue.get(i);
            if (entry.offline && !available.contains(entry.id)) queue.remove(i);
        }
        index = active == null ? -1 : queue.indexOf(active);
        if (index == -1 && !queue.isEmpty()) index = 0;
        saveQueue();
        update();
    }
    String error() { return error; }
    int duration() { return prepared && player != null ? Math.max(0, player.getDuration()) : 0; }
    int position() { return prepared && player != null ? player.getCurrentPosition() : resumePosition; }

    void listen(Runnable change) {
        listener = change;
        if (change != null) change.run();
    }

    void replace(List<Track> songs, int selected) {
        replaceInternal("", songs, selected);
    }

    void replaceScene(String sceneId, List<Track> songs) {
        replaceInternal(sceneId == null ? "" : sceneId, songs, 0);
    }

    private void replaceInternal(String sceneId, List<Track> songs, int selected) {
        if (songs.isEmpty() || selected < 0 || selected >= songs.size()
                || selected >= Catalog.QUEUE_LIMIT) return;
        activeSceneId = sceneId;
        loadingMoreScene = false;
        List<Track> copy = new ArrayList<>(songs.subList(0, Math.min(songs.size(), Catalog.QUEUE_LIMIT)));
        queue.clear();
        queue.addAll(copy);
        select(selected);
    }

    void append(List<Track> songs) {
        int remaining = Catalog.QUEUE_LIMIT - queue.size();
        if (remaining <= 0 || songs.isEmpty()) return;
        queue.addAll(songs.subList(0, Math.min(songs.size(), remaining)));
        if (index < 0) index = 0;
        saveQueue();
        update();
    }

    void clearQueue() {
        activeSceneId = "";
        loadingMoreScene = false;
        stopPlayback();
        queue.clear();
        index = -1;
        preview = false;
        saveQueue();
        update();
    }

    void select(int selected) {
        if (selected < 0 || selected >= queue.size()) return;
        releasePlayer();
        index = selected;
        resumePosition = 0;
        saveQueue();
        load();
        maybeLoadMoreScene();
    }

    private void maybeLoadMoreScene() {
        if (activeSceneId.isEmpty() || loadingMoreScene) return;
        if (queue.isEmpty() || index < queue.size() - 2) return;
        loadingMoreScene = true;
        final String scene = activeSceneId;
        final List<String> played = new ArrayList<>(queue.size());
        for (Track t : queue) played.add(t.id);
        final Catalog catalog = new Catalog(this);
        cacheWorker.submit(() -> {
            List<Track> more = Collections.emptyList();
            try {
                more = catalog.fetchMoreSceneTracks(scene, played);
            } catch (Exception err) {
                AppLog.w("scene", "auto-more fail err=" + err.getClass().getSimpleName());
            }
            final List<Track> fetched = more;
            main.post(() -> {
                loadingMoreScene = false;
                if (!scene.equals(activeSceneId) || fetched.isEmpty()) return;
                java.util.HashSet<String> existing = new java.util.HashSet<>();
                for (Track t : queue) existing.add(t.id);
                int added = 0;
                for (Track t : fetched) {
                    if (existing.add(t.id)) {
                        queue.add(t);
                        added++;
                    }
                }
                while (queue.size() > Catalog.QUEUE_LIMIT && index > 15) {
                    queue.remove(0);
                    index--;
                }
                while (queue.size() > Catalog.QUEUE_LIMIT) {
                    queue.remove(queue.size() - 1);
                }
                if (added > 0) {
                    AppLog.i("scene", "auto-append added=" + added + " total=" + queue.size());
                    saveQueue();
                    update();
                }
            });
        });
    }

    void skip(int delta) {
        if (delta < 0 && position() > 3000 && prepared) {
            seek(0);
        } else if (delta > 0 && playMode == MODE_SHUFFLE && queue.size() > 1) {
            int nextIdx = rng.nextInt(queue.size() - 1);
            if (nextIdx >= index) nextIdx++;
            select(nextIdx);
        } else if (index + delta >= 0 && index + delta < queue.size()) {
            select(index + delta);
        }
    }

    void handleCommand(String action) {
        if ("toggle".equals(action)) toggle();
        else if ("play".equals(action)) play();
        else if ("pause".equals(action)) pause(false);
        else if ("next".equals(action)) skip(1);
        else if ("previous".equals(action)) skip(-1);
        else if ("stop".equals(action)) stopPlayback();
    }

    void toggle() {
        if (wantsPlay || playing()) pause(false);
        else play();
    }

    private void play() {
        if (current() == null) return;
        if (!prepared && !loading) {
            load();
            return;
        }
        wantsPlay = true;
        refreshProtectedOfflineId();
        if (!promote()) {
            fail("无法启动后台播放服务，请回到应用重试");
            return;
        }
        if (!requestFocus()) {
            fail("暂时无法取得音频焦点");
            return;
        }
        startPrepared();
    }

    private void load() {
        releasePlayer();
        Track track = current();
        if (track == null) return;
        error = "";
        preview = false;
        loading = true;
        wantsPlay = true;
        resumeOnFocus = false;
        refreshProtectedOfflineId();
        if (!promote()) {
            fail("无法启动后台播放服务，请回到应用重试");
            return;
        }
        if (!requestFocus()) {
            fail("暂时无法取得音频焦点");
            return;
        }
        update();
        int loadingSerial = serial;
        AppLog.i("player", "load serial=" + loadingSerial + " idx=" + index + "/" + queue.size()
                + " offline=" + track.offline + " local=" + !track.local.isEmpty());
        Catalog catalog = new Catalog(this);
        timeout = () -> {
            if (loadingSerial == serial && loading) {
                AppLog.w("player", "timeout serial=" + loadingSerial);
                fail("加载超时，请点播放重试");
            }
        };
        main.postDelayed(timeout, 105000);
        resolver = worker.submit(() -> {
            try {
                Catalog.Source source = catalog.resolve(track);
                main.post(() -> prepare(loadingSerial, source));
            } catch (Exception failure) {
                AppLog.w("player", "resolve fail serial=" + loadingSerial + " err="
                        + failure.getClass().getSimpleName());
                String message = Catalog.userMessage(failure, "读取音频失败，请检查网络或文件");
                main.post(() -> {
                    if (loadingSerial == serial) fail(message);
                });
            }
        });
    }

    private void prepare(int loadingSerial, Catalog.Source source) {
        if (loadingSerial != serial) return;
        if (player != null) {
            AppLog.w("player", "releasing stray player before prepare serial=" + loadingSerial);
            releaseMediaPlayer();
        }
        try {
            player = new MediaPlayer();
            int created = CREATED_PLAYERS.incrementAndGet();
            int active = ACTIVE_PLAYERS.incrementAndGet();
            String mode = source.file != null ? "offline"
                    : source.uri != null && "content".equals(source.uri.getScheme()) ? "local" : "stream";
            preview = source.preview;
            playingCachedFile = source.file != null;
            qualityLabel = source.qualityLabel;
            refreshProtectedOfflineId();
            final Track activeTrack = current();
            final boolean shouldAutoCache = source.cacheable && !source.preview
                    && !playingCachedFile && activeTrack != null && activeTrack.local.isEmpty();
            AppLog.i("player", "create #" + created + " active=" + active + " serial=" + loadingSerial
                    + " mode=" + mode + " preview=" + source.preview
                    + (qualityLabel.isEmpty() ? "" : " q=" + qualityLabel));
            if (active > 1) {
                AppLog.e("player", "invariant violation active=" + active);
            }
            player.setAudioAttributes(attributes);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setOnPreparedListener(ready -> {
                if (ready != player) return;
                prepared = true;
                loading = false;
                clearTimeout();
                int end = duration();
                if (activeTrack != null && activeTrack.durationMs == 0 && end > 0
                        && index >= 0 && index < queue.size() && queue.get(index) == activeTrack) {
                    queue.set(index, activeTrack.withDuration(end));
                }
                AppLog.i("player", "prepared serial=" + loadingSerial + " durMs=" + end
                        + " resumeMs=" + resumePosition + " cached=" + playingCachedFile);
                if (resumePosition > 0 && resumePosition < end) ready.seekTo(resumePosition);
                else resumePosition = 0;
                startPrepared();
                if (shouldAutoCache && OfflineStore.autoCacheEnabled(this)) {
                    scheduleAutoCache(activeTrack.withDuration(end));
                }
            });
            player.setOnCompletionListener(ended -> {
                if (ended != player) return;
                AppLog.i("player", "complete serial=" + loadingSerial + " idx=" + index + " mode=" + playMode);
                if (playMode == MODE_REPEAT_ONE && prepared) {
                    resumePosition = 0;
                    ended.seekTo(0);
                    ended.start();
                    update();
                } else if (playMode == MODE_SHUFFLE && queue.size() > 1) {
                    int nextIdx = rng.nextInt(queue.size() - 1);
                    if (nextIdx >= index) nextIdx++;
                    select(nextIdx);
                } else if (index + 1 < queue.size()) {
                    select(index + 1);
                } else {
                    stopPlayback();
                }
            });
            player.setOnErrorListener((failed, what, extra) -> {
                AppLog.w("player", "error serial=" + loadingSerial + " what=" + what + " extra=" + extra
                        + " current=" + (failed == player));
                if (failed == player) fail("这首歌无法播放，请重试或切到下一首");
                return true;
            });
            if (source.file == null) player.setDataSource(this, source.uri, source.headers);
            else try (java.io.FileInputStream input = new java.io.FileInputStream(source.file)) {
                player.setDataSource(input.getFD());
            }
            player.prepareAsync();
            update();
        } catch (IOException | RuntimeException failed) {
            AppLog.w("player", "prepare throw serial=" + loadingSerial + " err="
                    + failed.getClass().getSimpleName());
            fail("无法打开音频，请检查网络或文件权限");
        }
    }

    private void startPrepared() {
        if (prepared && wantsPlay && hasFocus) {
            player.setVolume(ducked ? 0.2f : 1f, ducked ? 0.2f : 1f);
            player.start();
            main.removeCallbacks(idle);
            refreshCheckpointSchedule();
        }
        update();
    }

    void refreshCheckpointSchedule() {
        main.removeCallbacks(checkpoint);
        if (playing()) {
            int sec = Catalog.checkpointSec(this);
            if (sec > 0) main.postDelayed(checkpoint, sec * 1000L);
        }
    }

    void seek(long millis) {
        if (!prepared || player == null) return;
        resumePosition = (int) Math.max(0, Math.min(duration(), millis));
        player.seekTo(resumePosition);
        saved.edit().putInt("position", resumePosition).apply();
        update();
    }

    private void pause(boolean transientLoss) {
        resumeOnFocus = transientLoss && (wantsPlay || resumeOnFocus);
        wantsPlay = false;
        if (playing()) player.pause();
        storePosition();
        if (!transientLoss) {
            if (loading) releasePlayer();
            abandonFocus();
        }
        main.removeCallbacks(checkpoint);
        main.removeCallbacks(idle);
        main.postDelayed(idle, 90000);
        update();
    }

    private void releasePausedPlayer() {
        if (wantsPlay || playing()) return;
        AppLog.i("player", "idle release serial=" + serial);
        resumeOnFocus = false;
        storePosition();
        releasePlayer();
        abandonFocus();
        demote();
        update();
    }

    private void stopPlayback() {
        wantsPlay = false;
        resumeOnFocus = false;
        resumePosition = 0;
        error = "";
        saved.edit().putInt("position", 0).apply();
        releasePlayer();
        abandonFocus();
        demote();
        update();
    }

    private void fail(String message) {
        wantsPlay = false;
        resumeOnFocus = false;
        error = message;
        storePosition();
        releasePlayer();
        abandonFocus();
        demote();
        update();
    }

    private void clearTimeout() {
        if (timeout != null) main.removeCallbacks(timeout);
        timeout = null;
    }

    private void scheduleAutoCache(Track track) {
        if (track == null || track.id.isEmpty()) return;
        final OfflineStore store = new OfflineStore(this);
        cacheWorker.submit(() -> {
            try {
                if (store.has(track.id)) return;
                store.add(track, activeOfflineId, this::protectedOfflineId);
                cacheVersion.incrementAndGet();
                main.post(() -> { if (listener != null) listener.run(); });
            } catch (Exception ignored) {
                AppLog.w("offline", "auto-cache skip err=" + ignored.getClass().getSimpleName());
            }
        });
    }

    private void releasePlayer() {
        serial++;
        clearTimeout();
        main.removeCallbacks(checkpoint);
        main.removeCallbacks(idle);
        if (resolver != null) resolver.cancel(true);
        resolver = null;
        worker.purge();
        releaseMediaPlayer();
        prepared = false;
        loading = false;
        playingCachedFile = false;
        qualityLabel = "";
        activeOfflineId = "";
    }

    private void releaseMediaPlayer() {
        if (player == null) return;
        try {
            player.release();
        } finally {
            player = null;
            int active = ACTIVE_PLAYERS.decrementAndGet();
            AppLog.i("player", "release active=" + active + " serial=" + serial);
        }
    }

    @SuppressWarnings("deprecation")
    private boolean requestFocus() {
        if (hasFocus) return true;
        hasFocus = audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        focusRequested = hasFocus;
        return hasFocus;
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (focusRequested) audio.abandonAudioFocus(focusListener);
        focusRequested = false;
        hasFocus = false;
        ducked = false;
    }

    private void changeFocus(int change) {
        if (!focusRequested) return;
        AppLog.i("focus", "change=" + change + " prepared=" + prepared + " wantsPlay=" + wantsPlay);
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            pause(false);
            releasePausedPlayer();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasFocus = false;
            pause(true);
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            ducked = true;
            if (prepared) player.setVolume(0.2f, 0.2f);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasFocus = true;
            ducked = false;
            if (prepared) player.setVolume(1f, 1f);
            if (resumeOnFocus) {
                resumeOnFocus = false;
                play();
            }
        }
    }

    private boolean promote() {
        if (foreground) return true;
        try {
            startService(new Intent(this, CarPlayback.class));
            startForeground(NOTIFICATION, notification());
            foreground = true;
            session.setActive(true);
            return true;
        } catch (IllegalStateException | SecurityException unavailable) {
            AppLog.w("service", "promote failed err=" + unavailable.getClass().getSimpleName());
            stopSelf();
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private void demote() {
        if (foreground) stopForeground(true);
        foreground = false;
        session.setActive(false);
        stopSelf();
    }

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this, 0, new Intent(this, CarActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent command(String action, int id) {
        return PendingIntent.getService(this, id, new Intent(this, CarPlayback.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE);
    }

    @SuppressWarnings("deprecation")
    private Notification notification() {
        boolean canPause = wantsPlay || playing();
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Track track = current();
        return builder.setSmallIcon(R.drawable.ic_music)
                .setContentTitle(track == null ? "汽水车载" : track.title)
                .setContentText(track == null ? "" : track.artist + (preview ? " · 试听" : ""))
                .setContentIntent(openApp()).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true).setOngoing(canPause)
                .setDeleteIntent(command("stop", 4))
                .addAction(android.R.drawable.ic_media_previous, "上一首", command("previous", 1))
                .addAction(canPause ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        canPause ? "暂停" : "播放", command("toggle", 2))
                .addAction(android.R.drawable.ic_media_next, "下一首", command("next", 3))
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    private void update() {
        refreshProtectedOfflineId();
        Track track = current();
        session.setMetadata(track == null ? null : new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration()).build());
        boolean playing = playing();
        int state = loading ? PlaybackState.STATE_BUFFERING : playing ? PlaybackState.STATE_PLAYING
                : !error.isEmpty() ? PlaybackState.STATE_ERROR
                : track != null ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_NONE;
        session.setPlaybackState(new PlaybackState.Builder().setActions(
                PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP)
                .setState(state, position(), playing ? 1 : 0).build());
        if (foreground && (Build.VERSION.SDK_INT < 33
                || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION, notification());
        }
        if (listener != null) listener.run();
    }

    private void saveQueue() {
        JSONArray entries = new JSONArray();
        try {
            for (Track track : queue) entries.put(track.save());
            saved.edit().putString("tracks", entries.toString()).putInt("index", index)
                    .putInt("position", Math.max(0, position()))
                    .putString("scene_id", activeSceneId).apply();
        } catch (org.json.JSONException ignored) {
            // Queue entries are strings. A future serialization failure leaves the previous snapshot.
        }
    }

    private void restore() {
        try {
            JSONArray entries = new JSONArray(saved.getString("tracks", "[]"));
            for (int i = 0; i < Math.min(entries.length(), Catalog.QUEUE_LIMIT); i++) {
                queue.add(Track.restore(entries.getJSONObject(i)));
            }
            index = saved.getInt("index", -1);
            if (index < 0 || index >= queue.size()) index = queue.isEmpty() ? -1 : 0;
            resumePosition = Math.max(0, saved.getInt("position", 0));
            playMode = Math.max(0, Math.min(2, saved.getInt("play_mode", MODE_ORDER)));
            activeSceneId = saved.getString("scene_id", "");
        } catch (org.json.JSONException badSnapshot) {
            queue.clear();
            index = -1;
            resumePosition = 0;
        }
    }

    private void storePosition() {
        resumePosition = Math.max(0, position());
        saved.edit().putInt("position", resumePosition).apply();
    }

    @Override public void onDestroy() {
        AppLog.i("service", "onDestroy activePlayers=" + ACTIVE_PLAYERS.get());
        listener = null;
        storePosition();
        releasePlayer();
        worker.shutdownNow();
        cacheWorker.shutdownNow();
        abandonFocus();
        unregisterReceiver(noisy);
        session.release();
        if (foreground) stopForeground(true);
        super.onDestroy();
    }
}
