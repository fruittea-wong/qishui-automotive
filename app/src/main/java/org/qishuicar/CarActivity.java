package org.qishuicar;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.media.AudioManager;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class CarActivity extends Activity {
    private Theme theme = Theme.ALL[0];
    private int BACKGROUND, PANEL, BORDER, RAISED, RAISED_BORDER, TROUGH, INPUT_BG;
    private int TEXT, MUTED, ACCENT, ACCENT_TEXT, ACCENT_SOFT, ACCENT_BORDER, LYRIC;
    private int DANGER_BG, DANGER_BORDER, DANGER_TEXT, DIVIDER, RIPPLE_LIGHT;
    private static final int[][] SCENE_GRADIENTS = {
            {0xff222536, 0xff3b2f5c},
            {0xff1b2738, 0xff264363},
            {0xff1a2e2a, 0xff264d44},
            {0xff331f27, 0xff542d3a},
            {0xff2e281d, 0xff4f4027},
            {0xff212b33, 0xff2f424f}
    };
    private static final int OPEN_AUDIO = 42;
    private static final int EXPORT_LOG = 43;
    private static final String ORIENT_LANDSCAPE = "landscape";
    private static final String ORIENT_PORTRAIT = "portrait";
    private static final String ORIENT_AUTO = "auto";
    private static final int PLAY = 0, SEARCH = 1, SETTINGS = 2, SCENES = 3, OFFLINE = 4,
            ACCOUNT = 5, PHONE = 6;
    private final Handler main = new Handler();
    private final ThreadPoolExecutor searchWorker = new ThreadPoolExecutor(2, 2, 20, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1), (task, pool) -> {
        if (pool.isShutdown()) return;
        Runnable dropped = pool.getQueue().poll();
        if (dropped instanceof Future<?>) ((Future<?>) dropped).cancel(true);
        pool.execute(task);
    });
    private final ThreadPoolExecutor features = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(3), new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor storage = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(2), new ThreadPoolExecutor.AbortPolicy());
    private final Runnable qrPoll = this::pollQr;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateProgress();
            if (page == 0 && playback != null && playback.playing()) main.postDelayed(this, 500);
        }
    };

    private LinearLayout root;
    private TextView miniTitle, cacheCurrent, playModeBtn, lyricView, accountStatus, verifyHost, logStatus;
    private Glyph miniToggle;
    private ImageView qrImage, artImage;
    private Bitmap qrBitmapRef, artBitmap, coverBitmap;
    private int artTargetPx;
    private String qrToken = "";
    private String loadedExtrasId = "";
    private Catalog.Lyrics currentLyrics;
    private DirectQr.Session directQr;
    private Future<?> accountJob, sceneJob, extrasJob;
    private int screenSerial, sceneRequestSerial, seenCacheVersion = -1;
    private boolean accountBusy, cacheBusy, smsAvailable;
    private long loginDeadline, smsRetryAt;
    private List<Track> cachedTracks = Collections.emptyList();
    private final java.util.HashMap<String, Long> cachedSizes = new java.util.HashMap<>();
    private CarPlayback playback;
    private boolean bound;
    private int page;
    private int searchSequence;
    private Future<?> searchJob;
    private String queryValue = "";
    private String searchMessage = "";
    private String searchKind = "playlist";
    private String openCollectionTitle = "";
    private int collectionReturnPage = SEARCH;
    private String activeSceneId = "";
    private boolean scenesShowMine;
    private List<Track> results = Collections.emptyList();
    private List<Catalog.SearchItem> collectionResults = Collections.emptyList();
    private CollectionAdapter collectionAdapter;
    private final List<Track> queueSnapshot = new ArrayList<>();
    private int lastQueueIndex = -2;
    private ListView queueList;
    private TracksAdapter queueAdapter;
    private TracksAdapter resultsAdapter;
    private TextView searchStatus;
    private EditText query;
    private TextView title;
    private TextView subtitle;
    private TextView position;
    private TextView length;
    private TextView queueCount;
    private TextView clearQueue;
    private SeekBar seek;
    private Glyph previous;
    private Glyph playButton;
    private Glyph next;
    private boolean dragging;
    private boolean visible;
    private boolean awaitingSystemPicker;
    private int settingsScrollY;
    private ScrollView settingsScroll;
    private PlaybackAction pending;
    private final Runnable bgReleaseUi = () -> {
        if (!visible && !isFinishing() && !isDestroyed() && !awaitingSystemPicker
                && Catalog.bgReleaseUi(this)) {
            AppLog.i("mem", "bg release ui -> finish activity");
            finish();
        }
    };

    private interface PlaybackAction { void run(CarPlayback service); }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            playback = ((CarPlayback.LocalBinder) service).service();
            playback.listen(CarActivity.this::renderPlayback);
            PlaybackAction action = pending;
            pending = null;
            if (action != null && visible) action.run(playback);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            playback = null;
            renderPlayer();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        applyTheme();
        applyOrientation();
        AppLog.init(this, orientationMode());
        searchWorker.allowCoreThreadTimeOut(true);
        features.allowCoreThreadTimeOut(true);
        storage.allowCoreThreadTimeOut(true);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        // Keep display space available for large controls on older 480-line head units.
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (state != null) {
            page = state.getInt("page");
            queryValue = state.getString("query", "");
        }
        showPage(page);
        applyWindowBars();
        if (state == null) {
            acceptShare(getIntent());
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && !Catalog.config(this).getBoolean("notif_asked", false)) {
                Catalog.config(this).edit().putBoolean("notif_asked", true).apply();
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 44);
            }
        }
        disk(() -> {
            List<Track> snapshot = new OfflineStore(this).tracks();
            main.post(() -> {
                if (!isDestroyed() && page != OFFLINE) {
                    cachedTracks = snapshot;
                    renderPlayback();
                }
            });
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptShare(intent);
    }

    private void acceptShare(Intent intent) {
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text == null) return;
            queryValue = text.length() > 1500 ? text.subSequence(0, 1500).toString() : text.toString();
            showPage(1);
            search();
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        if (query != null) queryValue = query.getText().toString();
        out.putInt("page", page);
        out.putString("query", queryValue);
        super.onSaveInstanceState(out);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        awaitingSystemPicker = false;
        main.removeCallbacks(bgReleaseUi);
        if (page == PLAY && artImage != null && artTargetPx > 0 && Catalog.showCover(this)) {
            bindArt(artImage, artTargetPx);
        }
        bound = bindService(new Intent(this, CarPlayback.class), connection, BIND_AUTO_CREATE);
    }

    @Override protected void onStop() {
        visible = false;
        AppLog.i("ui", "onStop page=" + page);
        main.removeCallbacks(qrPoll);
        main.removeCallbacks(tick);
        main.removeCallbacks(bgReleaseUi);
        if (searchJob != null) searchJob.cancel(true);
        if (accountJob != null) accountJob.cancel(true);
        if (sceneJob != null) sceneJob.cancel(true);
        if (extrasJob != null) extrasJob.cancel(true);
        extrasJob = null;
        loadedExtrasId = "";
        currentLyrics = null;
        searchWorker.purge();
        features.purge();
        accountBusy = false;
        if (page == ACCOUNT && !qrToken.isEmpty()) {
            qrToken = "";
            directQr = null;
            if (verifyHost != null) verifyHost.setVisibility(View.GONE);
            if (accountStatus != null) accountStatus.setText("返回后请刷新二维码");
        }
        clearBitmaps();
        if (page != SEARCH) {
            results = Collections.emptyList();
        }
        queueSnapshot.clear();
        lastQueueIndex = -2;
        if (queueAdapter != null) queueAdapter.notifyDataSetChanged();
        if (playback != null) playback.listen(null);
        if (bound) unbindService(connection);
        playback = null;
        bound = false;
        if (Catalog.bgReleaseUi(this) && !isChangingConfigurations() && !awaitingSystemPicker) {
            main.postDelayed(bgReleaseUi, 10000);
        }
        super.onStop();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        AppLog.i("mem", "onTrimMemory level=" + level);
        if (!visible) clearBitmaps();
        if (level >= TRIM_MEMORY_RUNNING_LOW && page != SEARCH) {
            results = Collections.emptyList();
        }
        if (!visible && level >= TRIM_MEMORY_MODERATE && !awaitingSystemPicker
                && Catalog.bgReleaseUi(this)) {
            main.removeCallbacks(bgReleaseUi);
            bgReleaseUi.run();
        }
    }

    @Override protected void onDestroy() {
        if (searchJob != null) searchJob.cancel(true);
        if (accountJob != null) accountJob.cancel(true);
        if (sceneJob != null) sceneJob.cancel(true);
        if (extrasJob != null) extrasJob.cancel(true);
        clearBitmaps();
        searchWorker.shutdownNow();
        features.shutdownNow();
        storage.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void withPlayback(PlaybackAction action) {
        if (playback != null) action.run(playback);
        else pending = action;
    }

    private void showPage(int selected) {
        if (selected == SETTINGS && settingsScroll != null) {
            settingsScrollY = settingsScroll.getScrollY();
        } else if (selected != SETTINGS) {
            settingsScrollY = 0;
        }
        settingsScroll = null;
        if (query != null && selected != page) queryValue = query.getText().toString();
        if (page == ACCOUNT || page == PHONE) {
            main.removeCallbacks(qrPoll);
            if (accountJob != null) accountJob.cancel(true);
            features.purge();
            accountBusy = false;
            if (selected != ACCOUNT) {
                qrToken = "";
                directQr = null;
            }
        }
        if (sceneJob != null) {
            sceneJob.cancel(true);
            sceneJob = null;
        }
        if (extrasJob != null) {
            extrasJob.cancel(true);
            extrasJob = null;
            features.purge();
        }
        loadedExtrasId = "";
        currentLyrics = null;
        clearBitmaps();
        artImage = null;
        artTargetPx = 0;
        qrImage = null;
        logStatus = null;
        playModeBtn = null;
        lyricView = null;
        page = selected;
        screenSerial++;
        miniTitle = null;
        miniToggle = null;
        main.removeCallbacks(tick);
        seek = null;
        queueAdapter = null;
        resultsAdapter = null;
        query = null;
        root = vertical();
        root.setBackgroundColor(BACKGROUND);
        boolean compact = isCompact();
        int padH = dp(compact ? 12 : 16);
        root.setPadding(padH, dp(8), padH, dp(10));
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(padH + safe.left, dp(8) + safe.top,
                        padH + safe.right, dp(10) + safe.bottom);
                return insets;
            });
        }
        setContentView(root);
        String[] names = {"播放", "场景", "搜索", "离线音乐", "账号"};
        int[] pages = {PLAY, SCENES, SEARCH, OFFLINE, ACCOUNT};
        if (compact) {
            HorizontalScrollView scroller = new HorizontalScrollView(this);
            scroller.setHorizontalScrollBarEnabled(false);
            LinearLayout nav = horizontal();
            nav.setGravity(Gravity.CENTER_VERTICAL);
            for (int i = 0; i < names.length; i++) {
                final int tab = pages[i];
                boolean active = tab == selected || (tab == ACCOUNT && (selected == PHONE || selected == SETTINGS));
                TextView button = navTab(names[i], active, 14, () -> { if (page != tab) showPage(tab); });
                button.setPadding(dp(9), 0, dp(9), 0);
                button.setMinWidth(dp(48));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(46));
                if (i > 0) params.leftMargin = dp(4);
                nav.addView(button, params);
            }
            scroller.addView(nav);
            LinearLayout.LayoutParams navParams = fullHeight(50);
            navParams.bottomMargin = dp(4);
            root.addView(scroller, navParams);
        } else {
            LinearLayout nav = horizontal();
            nav.setGravity(Gravity.CENTER_VERTICAL);
            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.ic_launcher);
            clipRounded(logo, dp(8));
            LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            logoLp.rightMargin = dp(10);
            nav.addView(logo, logoLp);
            TextView brand = label("汽水车载", 20, TEXT, true);
            brand.setSingleLine(true);
            brand.setEllipsize(TextUtils.TruncateAt.END);
            nav.addView(brand, new LinearLayout.LayoutParams(0, dp(52), 1));
            for (int i = 0; i < names.length; i++) {
                final int tab = pages[i];
                boolean active = tab == selected || (tab == ACCOUNT && (selected == PHONE || selected == SETTINGS));
                TextView button = navTab(names[i], active, 16, () -> { if (page != tab) showPage(tab); });
                button.setPadding(dp(14), 0, dp(14), 0);
                button.setMinWidth(dp(i == 3 ? 84 : 60));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(44));
                params.leftMargin = dp(6);
                nav.addView(button, params);
            }
            LinearLayout.LayoutParams navLp = fullHeight(52);
            navLp.bottomMargin = dp(6);
            root.addView(nav, navLp);
        }
        if (page == PLAY) showPlayer();
        else if (page == SEARCH) showSearch();
        else if (page == SCENES) showScenes();
        else if (page == OFFLINE) showOffline();
        else if (page == SETTINGS) showSettings();
        else showAccount();
        showFooter();
    }

    private void showFooter() {
        if (page == PLAY) {
            renderPlayback();
            return;
        }
        boolean compact = isCompact();
        LinearLayout footer = horizontal();
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(12), dp(4), dp(8), dp(4));
        footer.setBackground(bordered(PANEL, BORDER, 14));
        miniTitle = label("", 14, TEXT, false);
        miniTitle.setSingleLine(true);
        miniTitle.setEllipsize(TextUtils.TruncateAt.END);
        miniTitle.setOnClickListener(v -> showPage(PLAY));
        footer.addView(miniTitle, new LinearLayout.LayoutParams(0, dp(42), 1));
        int btnW = dp(compact ? 42 : 46);
        int btnH = dp(40);
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(btnW, btnH);
        prevLp.leftMargin = dp(6);
        footer.addView(glyph(0, "上一首", () -> withPlayback(service -> service.skip(-1))), prevLp);
        miniToggle = glyph(1, "播放", () -> withPlayback(CarPlayback::toggle));
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(dp(compact ? 48 : 54), btnH);
        toggleLp.leftMargin = dp(6);
        footer.addView(miniToggle, toggleLp);
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(btnW, btnH);
        nextLp.leftMargin = dp(6);
        footer.addView(glyph(2, "下一首", () -> withPlayback(service -> service.skip(1))), nextLp);
        LinearLayout.LayoutParams footerLp = fullHeight(50);
        footerLp.topMargin = dp(8);
        root.addView(footer, footerLp);
        renderPlayback();
    }

    private void renderPlayback() {
        if (playback != null) {
            int ver = playback.cacheVersion();
            if (ver != seenCacheVersion) {
                seenCacheVersion = ver;
                reloadCachedSnapshot();
            }
        }
        if (miniTitle != null) {
            Track track = playback == null ? null : playback.current();
            miniTitle.setText(track == null ? "汽水车载" : track.title);
        }
        if (miniToggle != null) {
            miniToggle.setPlaying(playback != null && (playback.playing() || playback.loading()));
        }
        renderPlayer();
    }

    private void showPlayer() {
        boolean compact = isCompact();
        boolean shortScreen = !compact && getResources().getConfiguration().screenHeightDp < 440;
        LinearLayout area = compact ? vertical() : horizontal();
        LinearLayout card = vertical();
        card.setPadding(dp(compact || shortScreen ? 14 : 20),
                dp(compact || shortScreen ? 8 : 16),
                dp(compact || shortScreen ? 14 : 20),
                dp(compact || shortScreen ? 6 : 12));
        card.setBackground(bordered(PANEL, BORDER, 16));
        LinearLayout.LayoutParams cardParams = compact
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -1, 1.35f);
        if (compact) cardParams.bottomMargin = dp(8);
        else cardParams.rightMargin = dp(10);
        area.addView(card, cardParams);

        TextView now = label("正在播放", shortScreen ? 12 : 14, ACCENT, true);
        card.addView(now, fullHeight(shortScreen ? 18 : 22));
        LinearLayout song = vertical();
        song.setGravity(Gravity.CENTER_VERTICAL);
        title = label("还没有曲目", compact || shortScreen ? 22 : 30, TEXT, true);
        title.setMaxLines(shortScreen ? 1 : 2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        subtitle = label("在搜索页粘贴链接或导入音频", shortScreen ? 14 : compact ? 15 : 17, MUTED, false);
        subtitle.setMaxLines(shortScreen ? 1 : 2);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        song.addView(title, new LinearLayout.LayoutParams(-1, -2));
        song.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout songActions = horizontal();
        songActions.setGravity(Gravity.CENTER_VERTICAL);
        cacheCurrent = button("缓存此曲", false, this::cacheCurrent);
        cacheCurrent.setTextSize(shortScreen ? 13 : 14);
        cacheCurrent.setPadding(dp(14), 0, dp(14), 0);
        int pillH = dp(shortScreen ? 36 : compact ? 38 : 40);
        songActions.addView(cacheCurrent, new LinearLayout.LayoutParams(-2, pillH));
        playModeBtn = styledButton("顺序", shortScreen ? 13 : 14, MUTED, true,
                RAISED, RAISED_BORDER, 20, RIPPLE_LIGHT,
                () -> withPlayback(CarPlayback::cyclePlayMode));
        playModeBtn.setPadding(dp(14), 0, dp(14), 0);
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(-2, pillH);
        modeLp.leftMargin = dp(8);
        songActions.addView(playModeBtn, modeLp);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = dp(shortScreen ? 6 : 8);
        song.addView(songActions, actionsLp);
        LinearLayout featured = horizontal();
        featured.setGravity(Gravity.CENTER_VERTICAL);
        if (Catalog.showCover(this) && !compact && getResources().getConfiguration().screenWidthDp >= 560) {
            artImage = new ImageView(this);
            artTargetPx = dp(shortScreen ? 76 : 112);
            artImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
            clipRounded(artImage, dp(12));
            bindArt(artImage, artTargetPx);
            LinearLayout.LayoutParams image = new LinearLayout.LayoutParams(artTargetPx, artTargetPx);
            image.rightMargin = dp(shortScreen ? 12 : 16);
            featured.addView(artImage, image);
        }
        featured.addView(song, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(featured, compact ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(-1, 0, 1));

        lyricView = label("", shortScreen ? 12 : 13, LYRIC, false);
        lyricView.setSingleLine(true);
        lyricView.setEllipsize(TextUtils.TruncateAt.END);
        lyricView.setGravity(Gravity.CENTER);
        lyricView.setVisibility(Catalog.showLyrics(this) ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams lyrLp = fullHeight(shortScreen ? 18 : 22);
        lyrLp.topMargin = dp(2);
        card.addView(lyricView, lyrLp);

        seek = new SeekBar(this);
        seek.setPadding(dp(10), 0, dp(10), 0);
        seek.setMax(1000);
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(RAISED_BORDER));
        seek.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seek.setContentDescription("播放进度");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                withPlayback(service -> service.seek((long) service.duration() * bar.getProgress() / 1000));
            }
            @Override public void onProgressChanged(SeekBar bar, int percent, boolean fromUser) {
                if (!fromUser || playback == null) return;
                long time = (long) playback.duration() * percent / 1000;
                position.setText(clock(time));
                if (!dragging) playback.seek(time);
            }
        });
        card.addView(seek, fullHeight(shortScreen ? 28 : 38));
        LinearLayout times = horizontal();
        position = label("0:00", 13, MUTED, false);
        length = label("0:00", 13, MUTED, false);
        length.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        times.addView(position, new LinearLayout.LayoutParams(0, -1, 1));
        times.addView(length, new LinearLayout.LayoutParams(0, -1, 1));
        card.addView(times, fullHeight(20));
        LinearLayout controls = horizontal();
        controls.setGravity(Gravity.CENTER);
        previous = glyph(0, "上一首", () -> withPlayback(service -> service.skip(-1)));
        playButton = glyph(1, "播放", () -> withPlayback(CarPlayback::toggle));
        next = glyph(2, "下一首", () -> withPlayback(service -> service.skip(1)));
        int btnH = dp(shortScreen ? 48 : 56);
        controls.addView(previous, new LinearLayout.LayoutParams(dp(shortScreen ? 52 : 58), btnH));
        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(dp(shortScreen ? 68 : 78), btnH);
        center.setMargins(dp(12), 0, dp(12), 0);
        controls.addView(playButton, center);
        controls.addView(next, new LinearLayout.LayoutParams(dp(shortScreen ? 52 : 58), btnH));
        card.addView(controls, fullHeight(shortScreen ? 50 : 59));

        LinearLayout queue = vertical();
        queue.setPadding(dp(12), dp(compact ? 8 : 12), dp(12), dp(6));
        queue.setBackground(bordered(PANEL, BORDER, 16));
        area.addView(queue, compact
                ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout caption = horizontal();
        caption.setGravity(Gravity.CENTER_VERTICAL);
        queueCount = label("播放队列", 19, TEXT, true);
        queueCount.setPadding(dp(8), 0, 0, 0);
        caption.addView(queueCount, new LinearLayout.LayoutParams(0, dp(48), 1));
        clearQueue = dangerButton("清空", () -> new android.app.AlertDialog.Builder(this)
                .setTitle("清空播放队列？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", (dialog, choice) -> withPlayback(CarPlayback::clearQueue))
                .show());
        clearQueue.setTextSize(14);
        caption.addView(clearQueue, new LinearLayout.LayoutParams(dp(64), dp(38)));
        queue.addView(caption, fullHeight(52));
        queueList = new ListView(this);
        queueList.setDivider(null);
        queue.addView(queueList, new LinearLayout.LayoutParams(-1, 0, 1));
        queueAdapter = new TracksAdapter(queueSnapshot, true);
        queueList.setAdapter(queueAdapter);
        queueList.setOnItemClickListener((parent, row, i, id) -> withPlayback(service -> service.select(i)));
        queueList.setOnItemLongClickListener((parent, row, i, id) -> {
            if (i < 0 || i >= queueSnapshot.size()) return false;
            Track target = queueSnapshot.get(i);
            new android.app.AlertDialog.Builder(this)
                    .setTitle("从播放队列移除「" + target.title + "」？")
                    .setMessage("不会删除已缓存的离线文件。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("移除", (d, w) -> withPlayback(service -> service.removeAt(i)))
                    .show();
            return true;
        });
        root.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));
        lastQueueIndex = -2;
        renderPlayer();
    }

    private void renderPlayer() {
        if (page != 0 || seek == null) return;
        Track track = playback == null ? null : playback.current();
        title.setText(track == null ? "还没有曲目" : track.title);
        boolean active = playback != null && (playback.playing() || playback.loading());
        String status = "去「场景」选歌单，或去「搜索」找歌";
        if (track != null) {
            status = track.artist;
            if (!playback.error().isEmpty()) status = playback.error();
            else if (playback.loading()) status = "正在加载音频…";
            else if (track.offline || playback.playingFromCache()) status += (status.isEmpty() ? "" : " · ") + "已缓存";
            else if (playback.preview()) status += (status.isEmpty() ? "" : " · ") + "试听（VIP 曲目）";
            else if (!playback.qualityLabel().isEmpty()) {
                status += (status.isEmpty() ? "" : " · ") + playback.qualityLabel();
            }
        }
        subtitle.setText(status);
        boolean isPreview = playback != null && playback.preview();
        boolean cached = track != null && (track.offline || (playback != null && playback.playingFromCache()) || hasCachedTrack(track.id));
        if (isPreview && !cached) {
            cacheCurrent.setText("仅试听");
            cacheCurrent.setTextColor(MUTED);
            cacheCurrent.setBackground(rippleBordered(RAISED, BORDER, 20, 0x00000000));
            cacheCurrent.setEnabled(false);
        } else {
            cacheCurrent.setText(cached ? "已缓存 ▾" : cacheBusy ? "缓存中…" : "缓存此曲");
            cacheCurrent.setTextColor(cached ? ACCENT : TEXT);
            cacheCurrent.setBackground(rippleBordered(
                    cached ? ACCENT_SOFT : RAISED, cached ? ACCENT : RAISED_BORDER, 20, RIPPLE_LIGHT));
            cacheCurrent.setEnabled(track != null && (!cacheBusy || cached));
        }
        if (playModeBtn != null) {
            int mode = playback == null ? CarPlayback.MODE_ORDER : playback.playMode();
            playModeBtn.setText(mode == CarPlayback.MODE_REPEAT_ONE ? "单曲循环"
                    : mode == CarPlayback.MODE_SHUFFLE ? "随机" : "顺序");
            boolean highlightMode = mode != CarPlayback.MODE_ORDER;
            playModeBtn.setTextColor(highlightMode ? ACCENT : MUTED);
            playModeBtn.setBackground(rippleBordered(
                    highlightMode ? ACCENT_SOFT : RAISED,
                    highlightMode ? ACCENT_BORDER : RAISED_BORDER, 20, RIPPLE_LIGHT));
        }
        playButton.setEnabled(track != null);
        playButton.setPlaying(active);
        int current = playback == null ? -1 : playback.index();
        int total = playback == null ? 0 : playback.tracks().size();
        boolean shuffle = playback != null && playback.playMode() == CarPlayback.MODE_SHUFFLE;
        previous.setEnabled(current > 0 || track != null);
        next.setEnabled(current >= 0 && (current + 1 < total || (shuffle && total > 1)));
        clearQueue.setVisibility(total == 0 ? View.GONE : View.VISIBLE);
        queueCount.setText(total == 0 ? "播放队列" : "播放队列  ·  " + total);
        List<Track> tracks = playback == null ? Collections.emptyList() : playback.tracks();
        if (!queueSnapshot.equals(tracks) || lastQueueIndex != current) {
            queueSnapshot.clear();
            queueSnapshot.addAll(tracks);
            queueAdapter.notifyDataSetChanged();
            if (current >= 0 && (current < queueList.getFirstVisiblePosition()
                    || current > queueList.getLastVisiblePosition())) queueList.setSelection(current);
            lastQueueIndex = current;
        }
        main.removeCallbacks(tick);
        ensureTrackExtras(track);
        if (visible) tick.run();
        else updateProgress();
    }

    private void updateProgress() {
        if (seek == null || page != 0 || dragging) return;
        int total = playback == null ? 0 : playback.duration();
        if (total == 0 && playback != null && playback.current() != null) {
            total = (int) Math.min(Integer.MAX_VALUE, playback.current().durationMs);
        }
        int now = playback == null ? 0 : playback.position();
        boolean canSeek = playback != null && playback.duration() > 0;
        seek.setEnabled(canSeek);
        seek.setProgress(total == 0 ? 0 : (int) ((long) Math.min(now, total) * 1000 / total));
        position.setText(clock(now));
        length.setText(clock(total));
        if (lyricView != null && lyricView.getVisibility() == View.VISIBLE) {
            String line = currentLyrics == null ? "" : currentLyrics.lineAt(now);
            lyricView.setText(line);
        }
    }

    private void ensureTrackExtras(Track track) {
        if (!visible || page != PLAY) return;
        final boolean wantCover = Catalog.showCover(this) && artImage != null;
        final boolean wantLyrics = Catalog.showLyrics(this);
        String id = track == null ? "" : track.id;
        if (id.equals(loadedExtrasId)) return;
        if (extrasJob != null) {
            extrasJob.cancel(true);
            extrasJob = null;
            features.purge();
        }
        loadedExtrasId = id;
        currentLyrics = null;
        if (lyricView != null) lyricView.setText("");
        setCoverBitmap(null);
        if (!wantCover && !wantLyrics) return;
        if (track == null || !track.local.isEmpty() || !id.matches("[0-9]{10,24}")) return;
        final int targetPx = Math.max(120, artTargetPx);
        final int serial = screenSerial;
        final Catalog catalog = new Catalog(this);
        try {
            extrasJob = features.submit(() -> {
            try {
                Catalog.TrackExtras extras = catalog.fetchTrackExtras(id);
                if (Thread.currentThread().isInterrupted()) return;
                if (wantLyrics) {
                    main.post(() -> {
                        if (isDestroyed() || !visible || serial != screenSerial || !id.equals(loadedExtrasId)) return;
                        currentLyrics = extras.lyrics;
                        updateProgress();
                    });
                }
                if (wantCover && !extras.coverUrl.isEmpty() && artImage != null) {
                    byte[] bytes = catalog.fetchCoverBytes(extras.coverUrl);
                    if (bytes == null || Thread.currentThread().isInterrupted()) return;
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                    int sample = 1;
                    int minSide = Math.min(bounds.outWidth, bounds.outHeight);
                    while (minSide > 0 && minSide / (sample * 2) >= targetPx) sample *= 2;
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                    if (bmp == null) return;
                    main.post(() -> {
                        if (isDestroyed() || !visible || serial != screenSerial
                                || !id.equals(loadedExtrasId) || artImage == null) {
                            if (!bmp.isRecycled()) bmp.recycle();
                            return;
                        }
                        setCoverBitmap(bmp);
                    });
                }
            } catch (Exception ignored) {
                // Keep placeholder cover and empty lyric line.
            }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            loadedExtrasId = "";
        }
    }

    private void showSearch() {
        boolean compact = isCompact();
        LinearLayout tools = horizontal();
        tools.setGravity(Gravity.CENTER_VERTICAL);

        // Unified dark rounded search bar (input + clear + search button)
        LinearLayout barBox = horizontal();
        barBox.setGravity(Gravity.CENTER_VERTICAL);
        barBox.setPadding(dp(12), dp(3), dp(3), dp(3));
        barBox.setBackground(bordered(PANEL, RAISED_BORDER, 14));
        query = new EditText(this);
        query.setSingleLine(true);
        query.setTextSize(15);
        query.setTextColor(TEXT);
        query.setHintTextColor(MUTED);
        query.setHint(compact ? "关键词 / 链接" : "搜歌单、歌手、专辑，或粘贴单曲链接");
        query.setText(queryValue);
        query.setBackground(null);
        query.setPadding(dp(4), 0, dp(4), 0);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        query.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_SEARCH
                    || action == EditorInfo.IME_ACTION_DONE
                    || (action == EditorInfo.IME_NULL && event != null
                    && event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                search();
                return true;
            }
            return false;
        });
        barBox.addView(query, new LinearLayout.LayoutParams(0, -1, 1));
        TextView clearInput = styledButton("×", 18, MUTED, false, 0x00000000, 0x00000000, 18, RIPPLE_LIGHT, () -> {
            query.setText("");
            queryValue = "";
            results = Collections.emptyList();
            collectionResults = Collections.emptyList();
            openCollectionTitle = "";
            searchMessage = "";
            showPage(SEARCH);
        });
        clearInput.setVisibility(queryValue.isEmpty() ? View.GONE : View.VISIBLE);
        query.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                clearInput.setVisibility(s.length() == 0 ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        barBox.addView(clearInput, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView goBtn = styledButton("搜索", 14, ACCENT_TEXT, true, ACCENT, ACCENT, 10, 0x30000000, this::search);
        goBtn.setPadding(dp(16), 0, dp(16), 0);
        LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(-2, dp(40));
        goLp.leftMargin = dp(4);
        barBox.addView(goBtn, goLp);

        tools.addView(barBox, new LinearLayout.LayoutParams(0, dp(48), 1));
        TextView importBtn = button(compact ? "导入" : "导入音频", false, this::chooseAudio);
        importBtn.setTextSize(14);
        importBtn.setPadding(dp(compact ? 12 : 16), 0, dp(compact ? 12 : 16), 0);
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(-2, dp(48));
        impLp.leftMargin = dp(8);
        tools.addView(importBtn, impLp);
        root.addView(tools, fullHeight(52));

        if (!openCollectionTitle.isEmpty()) {
            LinearLayout bar = horizontal();
            bar.setGravity(Gravity.CENTER_VERTICAL);
            TextView back = button("← 返回", false, () -> {
                openCollectionTitle = "";
                showPage(collectionReturnPage);
            });
            back.setTextSize(13);
            back.setPadding(dp(12), 0, dp(12), 0);
            bar.addView(back, new LinearLayout.LayoutParams(-2, dp(38)));
            TextView heading = label(openCollectionTitle, 16, TEXT, true);
            heading.setSingleLine(true);
            heading.setEllipsize(TextUtils.TruncateAt.END);
            heading.setPadding(dp(10), 0, dp(10), 0);
            bar.addView(heading, new LinearLayout.LayoutParams(0, dp(38), 1));
            TextView playAll = button("播放全部", true, () -> {
                if (results.isEmpty()) return;
                List<Track> selection = new ArrayList<>(results);
                showPage(PLAY);
                withPlayback(service -> service.replace(selection, 0));
            });
            playAll.setTextSize(13);
            playAll.setPadding(dp(14), 0, dp(14), 0);
            bar.addView(playAll, new LinearLayout.LayoutParams(-2, dp(38)));
            LinearLayout.LayoutParams barLp = fullHeight(44);
            barLp.topMargin = dp(6);
            root.addView(bar, barLp);
        } else {
            LinearLayout kindRow = horizontal();
            kindRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout seg = segmentGroup();
            boolean hasBridge = new Catalog(this).connected();
            String[][] tabs = hasBridge
                    ? new String[][]{{"playlist", "歌单"}, {"artist", "歌手"}, {"album", "专辑"}, {"track", "单曲"}}
                    : new String[][]{{"playlist", "歌单"}, {"artist", "歌手"}, {"album", "专辑"}};
            if (!hasBridge && "track".equals(searchKind)) searchKind = "playlist";
            for (int i = 0; i < tabs.length; i++) {
                final String kind = tabs[i][0];
                TextView tab = segmentButton(tabs[i][1], kind.equals(searchKind), () -> {
                    if (kind.equals(searchKind)) return;
                    searchKind = kind;
                    collectionResults = Collections.emptyList();
                    results = Collections.emptyList();
                    searchMessage = "";
                    showPage(SEARCH);
                    if (!queryValue.trim().isEmpty()) search();
                });
                tab.setPadding(dp(16), 0, dp(16), 0);
                seg.addView(tab, new LinearLayout.LayoutParams(-2, -1));
            }
            kindRow.addView(seg, new LinearLayout.LayoutParams(-2, dp(38)));
            LinearLayout.LayoutParams kindLp = fullHeight(42);
            kindLp.topMargin = dp(6);
            root.addView(kindRow, kindLp);
        }

        searchStatus = label(searchMessage, 13, MUTED, false);
        searchStatus.setGravity(Gravity.CENTER_VERTICAL);
        searchStatus.setPadding(dp(4), 0, dp(4), 0);
        searchStatus.setVisibility(searchMessage.isEmpty() ? View.GONE : View.VISIBLE);
        root.addView(searchStatus, fullHeight(26));

        boolean showingTracks = !openCollectionTitle.isEmpty() || "track".equals(searchKind)
                || (!results.isEmpty() && collectionResults.isEmpty());
        resultsAdapter = new TracksAdapter(results, false);
        collectionAdapter = new CollectionAdapter(collectionResults);
        boolean isEmptyIdle = openCollectionTitle.isEmpty() && results.isEmpty()
                && collectionResults.isEmpty() && searchMessage.isEmpty();

        if (isEmptyIdle) {
            ScrollView idleScroll = new ScrollView(this);
            LinearLayout idle = vertical();
            idle.setPadding(dp(16), dp(14), dp(16), dp(14));
            idle.setBackground(bordered(PANEL, BORDER, 16));
            List<String> history = loadSearchHistory();
            if (!history.isEmpty()) {
                LinearLayout hHead = horizontal();
                hHead.setGravity(Gravity.CENTER_VERTICAL);
                hHead.addView(label("最近搜索", 14, MUTED, true), new LinearLayout.LayoutParams(0, dp(28), 1));
                TextView hClear = styledButton("清空", 12, MUTED, false, 0x00000000, 0x00000000, 12, RIPPLE_LIGHT, () -> {
                    Catalog.config(this).edit().remove("search_history").apply();
                    showPage(SEARCH);
                });
                hClear.setPadding(dp(10), 0, dp(10), 0);
                hHead.addView(hClear, new LinearLayout.LayoutParams(-2, dp(28)));
                idle.addView(hHead);
                idle.addView(chipRow(history), chipRowLp());
            }
            TextView recLabel = label("快捷搜索", 14, MUTED, true);
            LinearLayout.LayoutParams rlp = fullHeight(28);
            if (!history.isEmpty()) rlp.topMargin = dp(10);
            idle.addView(recLabel, rlp);
            List<String> presets = java.util.Arrays.asList("周杰伦", "林俊杰", "开车", "民谣", "怀旧", "治愈");
            idle.addView(chipRow(presets), chipRowLp());
            idleScroll.addView(idle);
            LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(-1, 0, 1);
            wrapLp.topMargin = dp(6);
            root.addView(idleScroll, wrapLp);
            return;
        }

        LinearLayout listCard = vertical();
        listCard.setPadding(dp(6), dp(4), dp(6), dp(4));
        listCard.setBackground(bordered(PANEL, BORDER, 16));
        ListView list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(DIVIDER));
        list.setDividerHeight(1);
        if (showingTracks) {
            list.setAdapter(resultsAdapter);
            list.setOnItemClickListener((parent, row, i, id) -> {
                List<Track> selection = new ArrayList<>(results);
                hideKeyboard();
                showPage(PLAY);
                withPlayback(service -> service.replace(selection, i));
            });
        } else {
            list.setAdapter(collectionAdapter);
            list.setOnItemClickListener((parent, row, i, id) -> {
                Catalog.SearchItem item = collectionAdapter.getItem(i);
                openCollection(item);
            });
        }
        listCard.addView(list, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, 0, 1);
        cardLp.topMargin = dp(4);
        root.addView(listCard, cardLp);
    }

    private LinearLayout.LayoutParams chipRowLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        return lp;
    }

    private HorizontalScrollView chipRow(List<String> terms) {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = horizontal();
        for (int i = 0; i < terms.size(); i++) {
            final String term = terms.get(i);
            TextView chip = styledButton(term, 14, TEXT, false,
                    RAISED, RAISED_BORDER, 20, RIPPLE_LIGHT, () -> {
                queryValue = term;
                if (query != null) query.setText(term);
                search();
            });
            chip.setPadding(dp(16), 0, dp(16), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(38));
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(chip, lp);
        }
        hsv.addView(row);
        return hsv;
    }

    private List<String> loadSearchHistory() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(Catalog.config(this).getString("search_history", "[]"));
            for (int i = 0; i < Math.min(6, arr.length()); i++) {
                String s = arr.optString(i).trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } catch (Exception ignored) {
            // Return empty.
        }
        return out;
    }

    private void saveSearchHistory(String term) {
        String clean = term == null ? "" : term.trim();
        if (clean.isEmpty() || clean.length() > 40 || clean.startsWith("http")) return;
        List<String> list = loadSearchHistory();
        list.remove(clean);
        list.add(0, clean);
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(6, list.size()); i++) arr.put(list.get(i));
        Catalog.config(this).edit().putString("search_history", arr.toString()).apply();
    }

    private void openCollection(Catalog.SearchItem item) {
        if (item == null) return;
        collectionReturnPage = page == ACCOUNT ? ACCOUNT : SEARCH;
        if (searchJob != null) searchJob.cancel(true);
        searchWorker.purge();
        int sequence = ++searchSequence;
        openCollectionTitle = item.title;
        results = Collections.emptyList();
        showSearchMessage("正在加载歌曲…");
        showPage(SEARCH);
        Catalog catalog = new Catalog(this);
        searchJob = searchWorker.submit(() -> {
            List<Track> found;
            String msg;
            try {
                found = catalog.collectionTracks(item.kind, item.id);
                msg = found.isEmpty() ? "这里暂时没有歌曲" : "共 " + found.size() + " 首，点选即可播放";
            } catch (Exception failure) {
                found = Collections.emptyList();
                msg = Catalog.userMessage(failure, "加载失败，请检查网络");
            }
            List<Track> response = found;
            String status = msg;
            main.post(() -> {
                if (isDestroyed() || sequence != searchSequence) return;
                results = response;
                if (resultsAdapter != null) resultsAdapter.setTracks(results);
                showSearchMessage(status);
            });
        });
    }

    private void search() {
        if (query == null) return;
        queryValue = query.getText().toString().trim();
        if (queryValue.isEmpty()) {
            showSearchMessage("请输入关键词、单曲链接或 ID");
            return;
        }
        if (queryValue.length() > 1500) {
            showSearchMessage("输入内容过长");
            return;
        }
        hideKeyboard();
        saveSearchHistory(queryValue);
        if (searchJob != null) searchJob.cancel(true);
        searchWorker.purge();
        int sequence = ++searchSequence;
        String term = queryValue;
        Catalog catalog = new Catalog(this);
        boolean trackMode = catalog.looksLikeTrackLinkOrId(term) || "track".equals(searchKind);
        String activeKind = searchKind;
        openCollectionTitle = "";
        results = Collections.emptyList();
        collectionResults = Collections.emptyList();
        searchMessage = "正在搜索…";
        showPage(SEARCH);
        searchJob = searchWorker.submit(() -> {
            if (trackMode) {
                List<Track> found;
                String message;
                try {
                    found = catalog.find(term);
                    message = found.isEmpty() ? "没有找到歌曲" : "";
                } catch (Exception failure) {
                    found = Collections.emptyList();
                    message = Catalog.userMessage(failure, "搜索失败，请检查网络");
                }
                List<Track> response = found;
                String status = message;
                main.post(() -> {
                    if (isDestroyed() || sequence != searchSequence) return;
                    results = response;
                    collectionResults = Collections.emptyList();
                    searchMessage = status;
                    showPage(SEARCH);
                });
            } else {
                List<Catalog.SearchItem> found;
                String message;
                try {
                    found = catalog.searchCollections(activeKind, term);
                    message = found.isEmpty() ? "没有找到相关内容" : "点选查看并播放歌曲";
                } catch (Exception failure) {
                    found = Collections.emptyList();
                    message = Catalog.userMessage(failure, "搜索失败，请检查网络");
                }
                List<Catalog.SearchItem> response = found;
                String status = message;
                main.post(() -> {
                    if (isDestroyed() || sequence != searchSequence) return;
                    collectionResults = response;
                    results = Collections.emptyList();
                    searchMessage = status;
                    showPage(SEARCH);
                });
            }
        });
    }

    private void showSearchMessage(String message) {
        searchMessage = message;
        if (page == 1 && searchStatus != null) {
            searchStatus.setText(message);
            searchStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void chooseAudio() {
        Intent browse = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        browse.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            awaitingSystemPicker = true;
            startActivityForResult(browse, OPEN_AUDIO);
        } catch (android.content.ActivityNotFoundException noPicker) {
            awaitingSystemPicker = false;
            toast("车机未提供系统文件选择器");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        awaitingSystemPicker = false;
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == EXPORT_LOG) {
            Uri uri = data.getData();
            if (uri == null) return;
            disk(() -> {
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new java.io.IOException("open failed");
                    AppLog.exportTo(this, out);
                    main.post(() -> { if (!isDestroyed()) toast("日志已导出"); });
                } catch (Exception failed) {
                    AppLog.w("log", "export failed err=" + failed.getClass().getSimpleName());
                    main.post(() -> { if (!isDestroyed()) toast("导出日志失败"); });
                }
            });
            return;
        }
        if (request != OPEN_AUDIO) return;
        ClipData clip = data.getClipData();
        ArrayList<Track> tracks = new ArrayList<>();
        if (clip == null) addAudio(tracks, data.getData());
        else for (int i = 0; i < Math.min(clip.getItemCount(), Catalog.QUEUE_LIMIT); i++) {
            addAudio(tracks, clip.getItemAt(i).getUri());
        }
        if (tracks.isEmpty()) return;
        showPage(0);
        withPlayback(service -> {
            if (service.tracks().size() >= Catalog.QUEUE_LIMIT) {
                toast("队列已满");
                return;
            }
            service.append(tracks);
        });
    }

    private void addAudio(List<Track> tracks, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) return;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ephemeral) {
            toast("该文件来源只授予了临时访问权限");
        }
        String title = "本地音频";
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) title = cursor.getString(0);
        } catch (RuntimeException unavailable) {
            // Some providers support reading the file without a display-name query.
        }
        tracks.add(Track.local(uri, title));
    }

    private interface Fetch<T> { T run() throws Exception; }
    private interface Receive<T> { void run(T value); }

    private <T> Future<?> feature(Fetch<T> task, Receive<T> result, Receive<String> failure) {
        int serial = screenSerial;
        try {
            return features.submit(() -> {
                try {
                    T value = task.run();
                    main.post(() -> {
                        if (screenSerial == serial && !isDestroyed()) result.run(value);
                    });
                } catch (Exception error) {
                    String detail = message(error, "服务暂不可用，请稍后重试");
                    main.post(() -> {
                        if (screenSerial == serial && !isDestroyed()) failure.run(detail);
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            failure.run("正在处理请求，请稍后重试");
            return null;
        }
    }

    private static String message(Exception error, String fallback) {
        return Catalog.userMessage(error, fallback);
    }

    private void showScenes() {
        boolean compact = isCompact();
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = label(scenesShowMine ? "我的歌单" : "场景与榜单", compact ? 19 : 21, TEXT, true);
        header.addView(heading, new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout seg = segmentGroup();
        seg.addView(segmentButton("场景榜单", !scenesShowMine, () -> {
            if (!scenesShowMine) return;
            scenesShowMine = false;
            showPage(SCENES);
        }), new LinearLayout.LayoutParams(dp(compact ? 86 : 100), -1));
        seg.addView(segmentButton("我的歌单", scenesShowMine, () -> {
            if (scenesShowMine) return;
            scenesShowMine = true;
            showPage(SCENES);
        }), new LinearLayout.LayoutParams(dp(compact ? 86 : 100), -1));
        header.addView(seg, new LinearLayout.LayoutParams(-2, dp(42)));
        root.addView(header, fullHeight(46));

        TextView status = label(scenesShowMine ? "正在加载我的歌单…" : "正在加载场景与榜单…", 13, MUTED, false);
        root.addView(status, fullHeight(26));

        ScrollView scroll = new ScrollView(this);
        LinearLayout grid = vertical();
        scroll.addView(grid);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        int columns = compact ? 2 : 3;
        int cardH = dp(compact ? 82 : 86);

        if (scenesShowMine) {
            if (!DirectQr.isLoggedIn(this)) {
                status.setText("尚未登录");
                LinearLayout empty = vertical();
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(dp(20), dp(36), dp(20), dp(20));
                TextView msg = label("扫码登录后即可查看「我喜欢的音乐」和「我的歌单」", 15, MUTED, false);
                msg.setGravity(Gravity.CENTER);
                empty.addView(msg, new LinearLayout.LayoutParams(-1, -2));
                TextView go = button("去扫码登录", true, () -> showPage(ACCOUNT));
                go.setPadding(dp(24), 0, dp(24), 0);
                LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(-2, dp(44));
                goLp.topMargin = dp(14);
                empty.addView(go, goLp);
                grid.addView(empty);
                return;
            }
            feature(() -> new Catalog(this).myPlaylists(), playlists -> {
                status.setText(playlists.isEmpty() ? "暂无歌单" : "点选歌单立即播放（去「账号」页可逐首浏览）");
                LinearLayout row = null;
                ArrayList<LinearLayout> cards = new ArrayList<>();
                ArrayList<Integer> palettes = new ArrayList<>();
                for (int i = 0; i < playlists.size(); i++) {
                    final Catalog.SearchItem pl = playlists.get(i);
                    final int palette = (i + 3) % SCENE_GRADIENTS.length;
                    if (cards.size() % columns == 0) {
                        row = horizontal();
                        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, cardH);
                        rowLp.topMargin = dp(8);
                        grid.addView(row, rowLp);
                    }
                    LinearLayout cell = sceneCard(pl.title, pl.subtitle, palette,
                            pl.id.equals(activeSceneId), compact);
                    cell.setOnClickListener(v -> {
                        activeSceneId = pl.id;
                        highlightCard(cards, palettes, cell);
                        playPlaylistDirect(pl, status);
                    });
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
                    if (cards.size() % columns < columns - 1) params.rightMargin = dp(8);
                    row.addView(cell, params);
                    cards.add(cell);
                    palettes.add(palette);
                }
                padGridRow(row, cards.size(), columns);
                addBottomRefresh(grid, "刷新我的歌单", () -> showPage(SCENES));
                scroll.post(() -> scroll.scrollTo(0, 0));
            }, error -> {
                status.setText(error);
                addBottomRefresh(grid, "重新加载", () -> showPage(SCENES));
            });
            return;
        }

        feature(() -> new Catalog(this).sceneList(), values -> {
            ArrayList<LinearLayout> cards = new ArrayList<>();
            ArrayList<Integer> palettes = new ArrayList<>();
            status.setText(values.isEmpty() ? "暂时没有场景" : "点选任意场景或榜单立即播放");
            LinearLayout row = null;
            for (int i = 0; i < values.size(); i++) {
                final Catalog.SceneItem scene = values.get(i);
                final int palette = i % SCENE_GRADIENTS.length;
                if (cards.size() % columns == 0) {
                    row = horizontal();
                    LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, cardH);
                    rowLp.topMargin = dp(8);
                    grid.addView(row, rowLp);
                }
                LinearLayout cell = sceneCard(scene.name, scene.group, palette,
                        scene.id.equals(activeSceneId), compact);
                cell.setOnClickListener(v -> {
                    activeSceneId = scene.id;
                    highlightCard(cards, palettes, cell);
                    if (sceneJob != null) sceneJob.cancel(true);
                    int reqSerial = ++sceneRequestSerial;
                    status.setText("正在加载「" + scene.name + "」…");
                    sceneJob = feature(() -> new Catalog(this).sceneTracks(scene), songs -> {
                        if (reqSerial != sceneRequestSerial) return;
                        if (songs.isEmpty()) {
                            status.setText("「" + scene.name + "」暂时没有返回歌曲");
                            return;
                        }
                        showPage(PLAY);
                        withPlayback(service -> {
                            if (scene.chart) service.replace(songs, 0);
                            else service.replaceScene(scene.id, songs);
                        });
                    }, error -> {
                        if (reqSerial != sceneRequestSerial) return;
                        status.setText(error);
                    });
                });
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
                if (cards.size() % columns < columns - 1) params.rightMargin = dp(8);
                row.addView(cell, params);
                cards.add(cell);
                palettes.add(palette);
            }
            padGridRow(row, cards.size(), columns);
            addBottomRefresh(grid, "刷新场景与榜单", () -> showPage(SCENES));
            scroll.post(() -> scroll.scrollTo(0, 0));
        }, error -> {
            status.setText(error);
            addBottomRefresh(grid, "重新加载", () -> showPage(SCENES));
        });
    }

    private void playPlaylistDirect(Catalog.SearchItem pl, TextView status) {
        if (sceneJob != null) sceneJob.cancel(true);
        int reqSerial = ++sceneRequestSerial;
        status.setText("正在加载「" + pl.title + "」…");
        sceneJob = feature(() -> new Catalog(this).collectionTracks("playlist", pl.id), songs -> {
            if (reqSerial != sceneRequestSerial) return;
            if (songs.isEmpty()) {
                status.setText("「" + pl.title + "」里暂时没有歌曲");
                return;
            }
            showPage(PLAY);
            withPlayback(service -> service.replace(songs, 0));
        }, error -> {
            if (reqSerial != sceneRequestSerial) return;
            status.setText(error);
        });
    }

    private LinearLayout sceneCard(String name, String sub, int palette, boolean selected, boolean compact) {
        LinearLayout cell = vertical();
        cell.setGravity(Gravity.BOTTOM | Gravity.START);
        cell.setPadding(dp(14), dp(10), dp(14), dp(12));
        cell.setBackground(sceneCardBg(palette, selected));
        cell.setFocusable(true);
        TextView nameView = label(name, compact ? 15 : 17, 0xfff5f7f8, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        TextView subView = label(sub, 12, 0xffd0d8de, false);
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.END);
        cell.addView(nameView);
        cell.addView(subView);
        return cell;
    }

    private void highlightCard(List<LinearLayout> cards, List<Integer> palettes, LinearLayout target) {
        for (int k = 0; k < cards.size(); k++) {
            cards.get(k).setBackground(sceneCardBg(palettes.get(k), cards.get(k) == target));
        }
    }

    private void padGridRow(LinearLayout row, int count, int columns) {
        int rem = count % columns;
        if (rem == 0 || row == null) return;
        for (int r = rem; r < columns; r++) {
            View spacer = new View(this);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, -1, 1);
            if (r < columns - 1) sp.rightMargin = dp(8);
            row.addView(spacer, sp);
        }
    }

    private void addBottomRefresh(LinearLayout grid, String text, Runnable action) {
        LinearLayout wrap = horizontal();
        wrap.setGravity(Gravity.CENTER);
        TextView btn = styledButton("↻  " + text, 14, MUTED, true,
                RAISED, RAISED_BORDER, 22, RIPPLE_LIGHT, action);
        btn.setPadding(dp(22), 0, dp(22), 0);
        wrap.addView(btn, new LinearLayout.LayoutParams(-2, dp(42)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(16);
        lp.bottomMargin = dp(12);
        grid.addView(wrap, lp);
    }

    private void showAccount() {
        boolean compact = isCompact();
        Catalog catalog = new Catalog(this);
        if (!catalog.connected() && DirectQr.isLoggedIn(this)) {
            showLoggedInAccount(compact);
            return;
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout area = compact ? vertical() : horizontal();
        area.setPadding(dp(14), dp(10), dp(14), dp(12));
        area.setBackground(bordered(PANEL, BORDER, 16));
        LinearLayout intro = vertical();
        intro.addView(label("汽水账号", compact ? 22 : 26, TEXT, true), fullHeight(compact ? 40 : 52));
        TextView hint = label("无需配置服务器，可直接用抖音 / 汽水音乐 App 扫码登录。\n不登录也能直接听免费场景与榜单。", 14, MUTED, false);
        intro.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        TextView settingsBtn = button("设置与缓存", false, () -> showPage(SETTINGS));
        LinearLayout.LayoutParams sbLp = fullHeight(48);
        sbLp.topMargin = dp(12);
        intro.addView(settingsBtn, sbLp);
        LinearLayout.LayoutParams left = compact
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, .8f);
        if (compact) left.bottomMargin = dp(12);
        else left.rightMargin = dp(14);
        area.addView(intro, left);
        LinearLayout form = vertical();
        area.addView(form, compact
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1.2f));
        LinearLayout tabs = segmentGroup();
        tabs.addView(segmentButton("扫码登录", page == ACCOUNT, () -> { if (page != ACCOUNT) showPage(ACCOUNT); }),
                new LinearLayout.LayoutParams(0, -1, 1));
        tabs.addView(segmentButton("手机号登录", page == PHONE, () -> { if (page != PHONE) showPage(PHONE); }),
                new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams tabsLp = fullHeight(46);
        tabsLp.bottomMargin = dp(4);
        form.addView(tabs, tabsLp);
        accountStatus = label("正在查询登录状态", 14, MUTED, false);
        accountStatus.setMinHeight(dp(42));
        form.addView(accountStatus, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout inputs = vertical();
        inputs.setVisibility(View.GONE);
        form.addView(inputs);
        TextView logout = dangerButton("退出登录", () -> {
            if (!new Catalog(this).connected()) {
                DirectQr.logout(this);
                qrToken = "";
                directQr = null;
                showPage(ACCOUNT);
                toast("已退出登录");
                return;
            }
            auth("logout", new JSONObject(), response -> {
                qrToken = "";
                smsRetryAt = 0;
                AppLog.i("auth", "logout success");
                if (playback != null && playback.current() != null && !playback.current().offline
                        && playback.current().local.isEmpty()) playback.clearQueue();
                showPage(ACCOUNT);
            }, accountStatus::setText);
        });
        logout.setVisibility(View.GONE);
        form.addView(logout, fullHeight(48));
        verifyHost = null;
        if (page == ACCOUNT) {
            LinearLayout qr = horizontal();
            qr.setGravity(Gravity.CENTER_VERTICAL);
            qrImage = new ImageView(this);
            qrImage.setContentDescription("汽水账号登录二维码");
            qrImage.setVisibility(View.GONE);
            qr.addView(qrImage, new LinearLayout.LayoutParams(dp(128), dp(128)));
            LinearLayout actions = vertical();
            actions.setPadding(dp(9), 0, 0, 0);
            TextView create = button("获取 / 刷新二维码", true, this::startQr);
            actions.addView(create, fullHeight(48));
            verifyHost = button("在服务主机打开验证", false, () -> auth("qr/verify-host",
                    json("token", qrToken), response -> accountStatus.setText("请在私有服务主机浏览器完成验证"),
                    accountStatus::setText));
            verifyHost.setVisibility(View.GONE);
            actions.addView(verifyHost, fullHeight(48));
            qr.addView(actions, new LinearLayout.LayoutParams(0, -2, 1));
            inputs.addView(qr);
        } else {
            EditText phone = field("手机号（+86）", "");
            phone.setInputType(InputType.TYPE_CLASS_PHONE);
            phone.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(11)});
            inputs.addView(phone, fullHeight(48));
            LinearLayout sms = horizontal();
            EditText code = field("6 位验证码", "");
            code.setInputType(InputType.TYPE_CLASS_NUMBER);
            code.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(6)});
            sms.addView(code, new LinearLayout.LayoutParams(0, dp(48), 1));
            TextView send = button("获取验证码", false, () -> {
                String number = phone.getText().toString().trim();
                if (!number.matches("1[3-9][0-9]{9}")) {
                    accountStatus.setText("请输入有效的 11 位手机号");
                    return;
                }
                if (android.os.SystemClock.elapsedRealtime() < smsRetryAt) {
                    accountStatus.setText("请稍候再获取验证码");
                    return;
                }
                auth("sms/send", json("phone", "+86" + number), response -> {
                    smsRetryAt = android.os.SystemClock.elapsedRealtime() + 60000;
                    accountStatus.setText("验证码已发送");
                }, accountStatus::setText);
            });
            sms.addView(send, new LinearLayout.LayoutParams(dp(112), dp(48)));
            inputs.addView(sms, fullHeight(51));
            inputs.addView(button("登录", true, () -> {
                String pin = code.getText().toString().trim();
                if (!pin.matches("[0-9]{6}")) {
                    accountStatus.setText("请输入 6 位验证码");
                    return;
                }
                hideKeyboard();
                auth("sms/verify", json("code", pin), response -> {
                    code.setText("");
                    phone.setText("");
                    showPage(ACCOUNT);
                }, accountStatus::setText);
            }), fullHeight(48));
        }
        scroll.addView(area);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (!catalog.connected()) {
            boolean logged = DirectQr.isLoggedIn(this);
            logout.setVisibility(logged ? View.VISIBLE : View.GONE);
            inputs.setVisibility(!logged && page == ACCOUNT ? View.VISIBLE : View.GONE);
            if (logged) {
                accountStatus.setText("已登录汽水账号（本机直连）");
            } else if (page == PHONE) {
                accountStatus.setText("手机验证码登录暂未开放，请切换上方「扫码登录」");
            } else {
                accountStatus.setText("请用手机扫码登录");
                if (visible) startQr();
            }
            return;
        }
        accountJob = feature(catalog::account, account -> {
            boolean logged = account.optBoolean("logged_in");
            smsAvailable = account.optBoolean("sms_available");
            logout.setVisibility(logged ? View.VISIBLE : View.GONE);
            inputs.setVisibility(!logged && (page != PHONE || smsAvailable) ? View.VISIBLE : View.GONE);
            accountStatus.setText(logged ? "已登录汽水账号" : page == PHONE && !smsAvailable
                    ? "私有服务尚未接入手机号验证码，可以使用扫码登录" : "请选择登录方式");
        }, accountStatus::setText);
    }

    private void showLoggedInAccount(boolean compact) {
        LinearLayout area = compact ? vertical() : horizontal();
        LinearLayout leftCard = vertical();
        leftCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        leftCard.setBackground(bordered(PANEL, BORDER, 16));
        leftCard.addView(label("已登录", compact ? 20 : 22, ACCENT, true), fullHeight(36));
        leftCard.addView(label("汽水账号（本机直连）\n点击右侧歌单可浏览并播放全部歌曲。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));
        TextView settingsBtn = button("设置与缓存", false, () -> showPage(SETTINGS));
        LinearLayout.LayoutParams sbLp = fullHeight(44);
        sbLp.topMargin = dp(14);
        leftCard.addView(settingsBtn, sbLp);
        TextView logoutBtn = dangerButton("退出登录", () -> new android.app.AlertDialog.Builder(this)
                .setTitle("退出当前汽水账号？")
                .setNegativeButton("取消", null)
                .setPositiveButton("退出", (d, w) -> {
                    DirectQr.logout(this);
                    qrToken = "";
                    directQr = null;
                    showPage(ACCOUNT);
                    toast("已退出登录");
                }).show());
        LinearLayout.LayoutParams loLp = fullHeight(44);
        loLp.topMargin = dp(8);
        leftCard.addView(logoutBtn, loLp);
        LinearLayout.LayoutParams leftLp = compact
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -1, 0.72f);
        if (compact) leftLp.bottomMargin = dp(8);
        else leftLp.rightMargin = dp(10);
        area.addView(leftCard, leftLp);

        LinearLayout rightCard = vertical();
        rightCard.setPadding(dp(14), dp(10), dp(14), dp(8));
        rightCard.setBackground(bordered(PANEL, BORDER, 16));
        LinearLayout rHead = horizontal();
        rHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView rTitle = label("我的歌单", 17, TEXT, true);
        rHead.addView(rTitle, new LinearLayout.LayoutParams(0, dp(36), 1));
        TextView rRefresh = styledButton("↻ 刷新", 13, MUTED, true,
                RAISED, RAISED_BORDER, 18, RIPPLE_LIGHT, () -> showPage(ACCOUNT));
        rRefresh.setPadding(dp(12), 0, dp(12), 0);
        rHead.addView(rRefresh, new LinearLayout.LayoutParams(-2, dp(32)));
        rightCard.addView(rHead, fullHeight(38));
        TextView rStatus = label("正在读取我喜欢的音乐与歌单…", 13, MUTED, false);
        rightCard.addView(rStatus, fullHeight(26));
        ListView list = new ListView(this);
        list.setDivider(null);
        rightCard.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        area.addView(rightCard, compact
                ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(0, -1, 1.28f));
        root.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));

        feature(() -> new Catalog(this).myPlaylists(), playlists -> {
            rTitle.setText(playlists.isEmpty() ? "我的歌单" : "我的歌单 · " + playlists.size());
            rStatus.setVisibility(playlists.isEmpty() ? View.VISIBLE : View.GONE);
            if (playlists.isEmpty()) rStatus.setText("暂时没有歌单");
            CollectionAdapter adapter = new CollectionAdapter(playlists);
            list.setAdapter(adapter);
            list.setOnItemClickListener((parent, view, pos, id) -> openCollection(adapter.getItem(pos)));
        }, rStatus::setText);
    }

    private static JSONObject json(String key, String value) {
        JSONObject object = new JSONObject();
        try { object.put(key, value); }
        catch (org.json.JSONException impossible) { throw new IllegalArgumentException(impossible); }
        return object;
    }

    private void auth(String action, JSONObject data, Receive<JSONObject> success, Receive<String> failure) {
        if (accountBusy) return;
        accountBusy = true;
        Catalog catalog = new Catalog(this);
        accountJob = feature(() -> catalog.auth(action, data), result -> {
            accountBusy = false;
            success.run(result);
        }, error -> {
            accountBusy = false;
            failure.run(error);
        });
    }

    private void startQr() {
        if (accountBusy || qrImage == null) return;
        main.removeCallbacks(qrPoll);
        qrToken = "";
        directQr = null;
        setQrBitmap(null);
        if (verifyHost != null) verifyHost.setVisibility(View.GONE);
        qrImage.setVisibility(View.GONE);
        accountStatus.setText("正在获取二维码…");
        if (!new Catalog(this).connected()) {
            accountBusy = true;
            accountJob = feature(() -> DirectQr.start(this), session -> {
                accountBusy = false;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap bmp = BitmapFactory.decodeByteArray(session.pngBytes, 0, session.pngBytes.length, opts);
                if (bmp == null) {
                    accountStatus.setText("二维码显示失败，请刷新");
                    return;
                }
                directQr = session;
                qrToken = session.token;
                setQrBitmap(bmp);
                qrImage.setVisibility(View.VISIBLE);
                loginDeadline = android.os.SystemClock.elapsedRealtime() + 180000;
                accountStatus.setText("请用抖音或汽水音乐 App 扫码并确认");
                if (visible) main.postDelayed(qrPoll, 3000);
            }, error -> {
                accountBusy = false;
                accountStatus.setText(error);
            });
            return;
        }
        auth("qr/start", new JSONObject(), response -> {
            JSONArray matrix = response.optJSONArray("matrix");
            Bitmap bitmap = qrBitmap(matrix);
            qrToken = response.optString("token");
            if (bitmap == null || qrToken.isEmpty()) {
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                qrToken = "";
                accountStatus.setText("二维码无效，请刷新");
                return;
            }
            setQrBitmap(bitmap);
            qrImage.setVisibility(View.VISIBLE);
            int pollMs = Math.max(3000, Math.min(60000, response.optInt("poll_ms", 3000)));
            loginDeadline = android.os.SystemClock.elapsedRealtime() + 180000;
            accountStatus.setText("请在手机上扫码并确认登录");
            if (visible) main.postDelayed(qrPoll, pollMs);
        }, accountStatus::setText);
    }

    private void pollQr() {
        if (!visible || page != ACCOUNT || qrToken.isEmpty()) return;
        if (accountBusy) {
            main.postDelayed(qrPoll, 3000);
            return;
        }
        if (android.os.SystemClock.elapsedRealtime() >= loginDeadline) {
            qrToken = "";
            directQr = null;
            accountStatus.setText("二维码已过期，请刷新");
            setQrBitmap(null);
            qrImage.setVisibility(View.GONE);
            verifyHost.setVisibility(View.GONE);
            return;
        }
        if (directQr != null && !new Catalog(this).connected()) {
            final DirectQr.Session session = directQr;
            accountBusy = true;
            accountJob = feature(() -> DirectQr.poll(this, session), poll -> {
                accountBusy = false;
                handleQrPollStatus(poll.status, poll.pollMs, false);
            }, error -> {
                accountBusy = false;
                accountStatus.setText(error);
                if (visible) main.postDelayed(qrPoll, 5000);
            });
            return;
        }
        auth("qr/poll", json("token", qrToken), response -> {
            String status = response.optString("status");
            int nextMs = Math.max(3000, Math.min(60000, response.optInt("poll_ms", 3000)));
            handleQrPollStatus(status, nextMs, true);
        }, error -> {
            accountStatus.setText(error);
            if (visible) main.postDelayed(qrPoll, 5000);
        });
    }

    private void handleQrPollStatus(String status, int nextMs, boolean allowHostVerify) {
        if ("success".equals(status)) {
            qrToken = "";
            directQr = null;
            setQrBitmap(null);
            AppLog.i("auth", "qr login success");
            showPage(ACCOUNT);
            toast("登录成功");
            return;
        }
        if ("expired".equals(status) || "failed".equals(status) || "canceled".equals(status)) {
            qrToken = "";
            directQr = null;
            setQrBitmap(null);
            if (qrImage != null) qrImage.setVisibility(View.GONE);
            if (verifyHost != null) verifyHost.setVisibility(View.GONE);
            AppLog.i("auth", "qr login ended status=" + status);
            accountStatus.setText("canceled".equals(status)
                    ? "已在手机端取消登录，请刷新二维码"
                    : "expired".equals(status) ? "二维码已过期，请刷新"
                    : "登录未完成，请刷新二维码重试");
            return;
        }
        if ("verify_host".equals(status)) {
            if (allowHostVerify && verifyHost != null) {
                if (verifyHost.getVisibility() != View.VISIBLE) {
                    loginDeadline = android.os.SystemClock.elapsedRealtime() + 600000;
                }
                verifyHost.setVisibility(View.VISIBLE);
                accountStatus.setText("需要二次验证，请在私有服务主机上完成");
            } else {
                qrToken = "";
                directQr = null;
                setQrBitmap(null);
                if (qrImage != null) qrImage.setVisibility(View.GONE);
                accountStatus.setText("当前触发了安全二次验证，请稍后刷新重试");
                return;
            }
        } else {
            accountStatus.setText("scanned".equals(status) ? "已扫码，请在手机上确认" : "等待手机扫码");
        }
        if (visible) main.postDelayed(qrPoll, nextMs);
    }

    private static Bitmap qrBitmap(JSONArray matrix) {
        if (matrix == null || matrix.length() < 21 || matrix.length() > 121) return null;
        int size = matrix.length();
        int pixels = (size + 8) * 4;
        Bitmap bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        Paint ink = new Paint();
        ink.setColor(Color.BLACK);
        for (int y = 0; y < size; y++) {
            String row = matrix.optString(y);
            if (row.length() != size) {
                bitmap.recycle();
                return null;
            }
            for (int x = 0; x < size; x++) {
                int left = (x + 4) * 4;
                int top = (y + 4) * 4;
                if (row.charAt(x) == '1') canvas.drawRect(left, top, left + 4, top + 4, ink);
            }
        }
        return bitmap;
    }

    private boolean hasCachedTrack(String id) {
        for (Track track : cachedTracks) if (track.id.equals(id)) return true;
        return false;
    }

    private void reloadCachedSnapshot() {
        OfflineStore store = new OfflineStore(this);
        disk(() -> {
            List<Track> snapshot = store.tracks();
            java.util.HashMap<String, Long> sizes = new java.util.HashMap<>();
            for (Track t : snapshot) sizes.put(t.id, store.sizeOf(t));
            main.post(() -> {
                if (isDestroyed()) return;
                cachedTracks = snapshot;
                cachedSizes.clear();
                cachedSizes.putAll(sizes);
                if (page == OFFLINE) showPage(OFFLINE);
                else {
                    if (queueAdapter != null) queueAdapter.notifyDataSetChanged();
                    renderPlayer();
                }
            });
        });
    }

    private void cacheCurrent() {
        Track track = playback == null ? null : playback.current();
        if (track == null) return;
        boolean cached = track.offline || (playback != null && playback.playingFromCache()) || hasCachedTrack(track.id);
        if (cached) {
            Long sz = cachedSizes.get(track.id);
            String sizeText = sz != null && sz > 0
                    ? String.format(Locale.ROOT, "（%.1f MB）", sz / 1048576.0) : "";
            new android.app.AlertDialog.Builder(this)
                    .setTitle("「" + track.title + "」已缓存" + sizeText)
                    .setNegativeButton("取消", null)
                    .setNeutralButton("离线列表", (d, w) -> showPage(OFFLINE))
                    .setPositiveButton("清除此曲缓存", (d, w) -> confirmOfflineRemoval(track))
                    .show();
            return;
        }
        if (cacheBusy) return;
        cacheBusy = true;
        renderPlayback();
        OfflineStore store = new OfflineStore(this);
        String protectedId = playback == null ? "" : playback.protectedOfflineId();
        OfflineStore.IdGuard guard = () -> {
            CarPlayback service = playback;
            return service == null ? "" : service.protectedOfflineId();
        };
        disk(() -> {
            try {
                int evicted = store.add(track, protectedId, guard);
                String note = evicted > 0 ? "已缓存（已自动清理 " + evicted + " 首旧缓存）" : "已缓存当前歌曲";
                finishCacheTask(store, note);
            } catch (Exception error) {
                finishCacheTask(store, message(error, "缓存失败，请检查网络或存储空间"));
            }
        });
    }

    private void disk(Runnable task) {
        try { storage.execute(task); }
        catch (java.util.concurrent.RejectedExecutionException busy) {
            cacheBusy = false;
            renderPlayback();
            toast("存储操作繁忙，请稍后再试");
        }
    }

    private void finishCacheTask(OfflineStore store, String feedback) {
        List<Track> result = store.tracks();
        java.util.HashMap<String, Long> sizes = new java.util.HashMap<>();
        for (Track t : result) sizes.put(t.id, store.sizeOf(t));
        main.post(() -> {
            if (isDestroyed()) return;
            cacheBusy = false;
            cachedTracks = result;
            cachedSizes.clear();
            cachedSizes.putAll(sizes);
            if (queueAdapter != null) queueAdapter.notifyDataSetChanged();
            if (page == OFFLINE) showPage(OFFLINE);
            else renderPlayback();
            if (!feedback.isEmpty()) toast(feedback);
        });
    }

    private void showOffline() {
        boolean compact = isCompact();
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = label("离线音乐", compact ? 20 : 23, TEXT, true);
        header.addView(heading, new LinearLayout.LayoutParams(0, dp(48), 1));
        TextView playAll = button("播放全部", true, () -> playOffline(0));
        header.addView(playAll, new LinearLayout.LayoutParams(dp(115), dp(48)));
        root.addView(header, fullHeight(54));
        LinearLayout grid = compact ? vertical() : horizontal();
        LinearLayout library = vertical();
        library.setPadding(dp(10), dp(6), dp(10), dp(6));
        library.setBackground(bordered(PANEL, BORDER, 16));
        TextView count = label("已缓存歌曲", 17, TEXT, true);
        library.addView(count, fullHeight(42));
        ListView list = new ListView(this);
        list.setDivider(null);
        library.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        OfflineAdapter adapter = new OfflineAdapter();
        list.setAdapter(adapter);
        LinearLayout.LayoutParams libraryParams = compact
                ? new LinearLayout.LayoutParams(-1, 0, 1.3f)
                : new LinearLayout.LayoutParams(0, -1, 1.3f);
        if (compact) libraryParams.bottomMargin = dp(8);
        else libraryParams.rightMargin = dp(10);
        grid.addView(library, libraryParams);

        LinearLayout manager = vertical();
        manager.setPadding(dp(14), dp(10), dp(14), dp(10));
        manager.setBackground(bordered(PANEL, BORDER, 16));
        manager.addView(label("缓存管理", 17, TEXT, true), fullHeight(36));
        TextView total = label("正在读取存储…", 13, MUTED, false);
        manager.addView(total, fullHeight(28));

        // Segmented cache usage bar.
        LinearLayout barTrack = horizontal();
        barTrack.setBackground(surface(RAISED, 4));
        View barUsed = new View(this);
        barUsed.setBackground(surface(ACCENT, 4));
        View barFree = new View(this);
        barTrack.addView(barUsed, new LinearLayout.LayoutParams(0, -1, 0f));
        barTrack.addView(barFree, new LinearLayout.LayoutParams(0, -1, 1f));
        LinearLayout.LayoutParams barLp = fullHeight(8);
        barLp.topMargin = dp(4);
        barLp.bottomMargin = dp(12);
        manager.addView(barTrack, barLp);

        OfflineStore store = new OfflineStore(this);
        TextView temp = button("清理临时缓存", false, () -> {
            if (cacheBusy) return;
            cacheBusy = true;
            disk(() -> { store.clearTemporary(); finishCacheTask(store, "临时缓存已清理"); });
        });
        temp.setTextSize(15);
        LinearLayout.LayoutParams tempLp = fullHeight(44);
        tempLp.bottomMargin = dp(8);
        manager.addView(temp, tempLp);
        TextView clear = dangerButton("清空全部缓存", () -> confirmOfflineRemoval(null));
        clear.setTextSize(15);
        LinearLayout.LayoutParams clearLp = fullHeight(44);
        clearLp.bottomMargin = dp(8);
        manager.addView(clear, clearLp);
        TextView limitBtn = button("调整上限", false, () -> showPage(SETTINGS));
        limitBtn.setTextSize(15);
        manager.addView(limitBtn, fullHeight(44));
        ScrollView managerScroll = new ScrollView(this);
        managerScroll.setFillViewport(true);
        managerScroll.addView(manager);
        grid.addView(managerScroll, compact
                ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
        int serial = screenSerial;
        disk(() -> {
            List<Track> rows = store.tracks();
            java.util.HashMap<String, Long> sizes = new java.util.HashMap<>();
            for (Track t : rows) sizes.put(t.id, store.sizeOf(t));
            long bytes = store.bytes();
            long temporary = store.temporaryBytes();
            int limitMb = OfflineStore.getLimitMb(this);
            main.post(() -> {
                if (isDestroyed() || serial != screenSerial) return;
                cachedTracks = rows;
                cachedSizes.clear();
                cachedSizes.putAll(sizes);
                adapter.notifyDataSetChanged();
                count.setText(rows.isEmpty() ? "暂无缓存歌曲" : "已缓存歌曲 · " + rows.size() + " 首");
                double usedMb = bytes / 1048576.0;
                double tempMb = temporary / 1048576.0;
                total.setText(String.format(Locale.ROOT, "已用 %.1f / %d MB（临时 %.1f MB）",
                        usedMb, limitMb, tempMb));
                float ratio = Math.max(0f, Math.min(1f, (float) (usedMb / Math.max(1, limitMb))));
                ((LinearLayout.LayoutParams) barUsed.getLayoutParams()).weight = ratio;
                ((LinearLayout.LayoutParams) barFree.getLayoutParams()).weight = 1f - ratio;
                barTrack.requestLayout();
                limitBtn.setText("缓存上限：" + (limitMb >= 1000 ? (limitMb / 1000) + " GB" : limitMb + " MB") + " ›");
                playAll.setEnabled(!cacheBusy && !rows.isEmpty());
                clear.setEnabled(!cacheBusy && !rows.isEmpty());
                temp.setEnabled(!cacheBusy && temporary > 0);
            });
        });
    }

    private void playOffline(int index) {
        if (cacheBusy || index >= cachedTracks.size()) return;
        List<Track> songs = new ArrayList<>(cachedTracks);
        showPage(PLAY);
        withPlayback(service -> service.replace(songs, index));
    }

    private void confirmOfflineRemoval(Track target) {
        if (cacheBusy) return;
        if (target != null && playback != null && target.id.equals(playback.protectedOfflineId())) {
            toast("正在播放此离线文件，请先切歌后再清除");
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(target == null ? "清空已缓存歌曲？" : "移除「" + target.title + "」？")
                .setMessage("播放器正在使用的离线歌曲会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认", (dialog, choice) -> {
                    cacheBusy = true;
                    String protectedId = playback == null ? "" : playback.protectedOfflineId();
                    if (playback != null) {
                        ArrayList<Track> keep = new ArrayList<>();
                        for (Track track : cachedTracks) {
                            if (track.id.equals(protectedId) || (target != null && !track.id.equals(target.id))) {
                                keep.add(track);
                            }
                        }
                        playback.pruneOfflineQueue(keep);
                    }
                    OfflineStore store = new OfflineStore(this);
                    OfflineStore.IdGuard guard = () -> {
                        CarPlayback service = playback;
                        return service == null ? "" : service.protectedOfflineId();
                    };
                    disk(() -> {
                        int count = store.remove(target == null ? null : target.id, protectedId, guard);
                        AppLog.i("offline", "removed count=" + count + " all=" + (target == null));
                        List<Track> remaining = store.tracks();
                        main.post(() -> {
                            if (!isDestroyed() && playback != null) playback.pruneOfflineQueue(remaining);
                        });
                        finishCacheTask(store, "已移除 " + count + " 首歌曲");
                    });
                }).show();
    }

    private final class OfflineAdapter extends BaseAdapter {
        @Override public int getCount() { return cachedTracks.size(); }
        @Override public Track getItem(int index) { return cachedTracks.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public View getView(int index, View view, ViewGroup parent) {
            LinearLayout row;
            if (view == null) {
                row = horizontal();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(2), dp(4), dp(2));
                row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, dp(58)));
                LinearLayout info = vertical();
                info.setGravity(Gravity.CENTER_VERTICAL);
                info.setPadding(dp(8), 0, dp(8), 0);
                info.setBackground(ripple(RAISED));
                TextView name = label("", 15, TEXT, true);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                TextView meta = label("", 12, MUTED, false);
                meta.setSingleLine(true);
                meta.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(name);
                info.addView(meta);
                row.addView(info, new LinearLayout.LayoutParams(0, dp(48), 1));
                TextView rm = dangerButton("清除", () -> {});
                rm.setTextSize(13);
                LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(dp(58), dp(42));
                rmLp.leftMargin = dp(6);
                row.addView(rm, rmLp);
            } else row = (LinearLayout) view;
            Track track = getItem(index);
            LinearLayout info = (LinearLayout) row.getChildAt(0);
            ((TextView) info.getChildAt(0)).setText(String.format(Locale.ROOT, "%02d  %s", index + 1, track.title));
            Long sz = cachedSizes.get(track.id);
            String szText = sz != null && sz > 0 ? String.format(Locale.ROOT, "%.1f MB", sz / 1048576.0) : "";
            String sub = track.artist;
            if (!szText.isEmpty()) sub += (sub.isEmpty() ? "" : " · ") + szText;
            ((TextView) info.getChildAt(1)).setText(sub);
            info.setOnClickListener(v -> playOffline(index));
            row.getChildAt(1).setOnClickListener(v -> confirmOfflineRemoval(track));
            return row;
        }
    }

    private void showSettings() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = vertical();
        form.setPadding(dp(16), dp(12), dp(16), dp(16));
        form.setBackground(bordered(PANEL, BORDER, 16));

        // 0. Audio quality & Theme
        form.addView(label("音质设置", 20, TEXT, true), fullHeight(36));
        String curQuality = Catalog.qualityPreference(this);
        form.addView(label("自动：Wi-Fi 用极高（~256k），移动网络用标准（~128k）；无损需私有服务，直连时自动回落极高。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));
        LinearLayout qRow = segmentGroup();
        String[][] qualities = {
                {Catalog.QUALITY_AUTO, "自动"},
                {Catalog.QUALITY_MEDIUM, "流畅"},
                {Catalog.QUALITY_HIGHER, "标准"},
                {Catalog.QUALITY_HIGHEST, "极高"},
                {Catalog.QUALITY_LOSSLESS, "无损"}
        };
        for (int i = 0; i < qualities.length; i++) {
            final String qKey = qualities[i][0];
            final String qName = qualities[i][1];
            TextView qBtn = segmentButton(qName, qKey.equals(curQuality), () -> {
                if (qKey.equals(Catalog.qualityPreference(this))) return;
                Catalog.setQualityPreference(this, qKey);
                AppLog.i("audio", "quality -> " + qKey);
                toast("音质已设为「" + qName + "」，切歌或重播后生效");
                showPage(SETTINGS);
            });
            qBtn.setTextSize(isCompact() ? 13 : 14);
            qRow.addView(qBtn, new LinearLayout.LayoutParams(0, -1, 1));
        }
        LinearLayout.LayoutParams qLp = fullHeight(46);
        qLp.topMargin = dp(8);
        form.addView(qRow, qLp);

        TextView themeHeader = label("背景主题（8 套）", 20, TEXT, true);
        LinearLayout.LayoutParams thLp = fullHeight(36);
        thLp.topMargin = dp(18);
        form.addView(themeHeader, thLp);
        form.addView(label("包含 7 套深色护眼主题与 1 套日间浅灰主题，点击即时生效。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));
        int tCols = isCompact() ? 2 : 4;
        LinearLayout tRow = null;
        for (int i = 0; i < Theme.ALL.length; i++) {
            final Theme candidate = Theme.ALL[i];
            if (i % tCols == 0) {
                tRow = horizontal();
                LinearLayout.LayoutParams trLp = fullHeight(50);
                trLp.topMargin = dp(8);
                form.addView(tRow, trLp);
            }
            boolean selected = candidate.id.equals(theme.id);
            LinearLayout swatch = horizontal();
            swatch.setGravity(Gravity.CENTER_VERTICAL);
            swatch.setPadding(dp(10), dp(6), dp(10), dp(6));
            GradientDrawable bg = surface(candidate.bg, 12);
            bg.setStroke(dp(selected ? 2 : 1), selected ? candidate.accent : candidate.raisedBorder);
            swatch.setBackground(new RippleDrawable(ColorStateList.valueOf(candidate.rippleLight), bg,
                    surface(Color.WHITE, 12)));
            View dot = new View(this);
            dot.setBackground(surface(candidate.accent, 8));
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(16), dp(16));
            dotLp.rightMargin = dp(8);
            swatch.addView(dot, dotLp);
            TextView tName = label(candidate.name, 13, candidate.text, selected);
            tName.setSingleLine(true);
            tName.setEllipsize(TextUtils.TruncateAt.END);
            swatch.addView(tName, new LinearLayout.LayoutParams(0, -2, 1));
            swatch.setFocusable(true);
            swatch.setOnClickListener(v -> {
                if (candidate.id.equals(theme.id)) return;
                Theme.save(this, candidate.id);
                AppLog.i("ui", "theme -> " + candidate.id);
                applyTheme();
                applyWindowBars();
                showPage(SETTINGS);
            });
            LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(0, -1, 1);
            if (i % tCols < tCols - 1) swLp.rightMargin = dp(8);
            tRow.addView(swatch, swLp);
        }

        // 1. Performance & power-saving settings (Scheme B)
        TextView perfHeader = label("性能与省电设置", 20, TEXT, true);
        LinearLayout.LayoutParams phLp = fullHeight(36);
        phLp.topMargin = dp(18);
        form.addView(perfHeader, phLp);
        form.addView(label("切后台时封面与歌词已自动暂停；此处可进一步关闭前台加载、后台释放界面或调整断点存档间隔。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));

        boolean coverOn = Catalog.showCover(this);
        LinearLayout coverRow = segmentGroup();
        coverRow.addView(segmentButton("专辑封面：开", coverOn, () -> {
            if (Catalog.showCover(this)) return;
            Catalog.setShowCover(this, true);
            AppLog.i("ui", "showCover -> true");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        coverRow.addView(segmentButton("专辑封面：关（省流/省CPU）", !coverOn, () -> {
            if (!Catalog.showCover(this)) return;
            Catalog.setShowCover(this, false);
            AppLog.i("ui", "showCover -> false");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams coverLp = fullHeight(46);
        coverLp.topMargin = dp(8);
        form.addView(coverRow, coverLp);

        boolean lyricsOn = Catalog.showLyrics(this);
        LinearLayout lyricsRow = segmentGroup();
        lyricsRow.addView(segmentButton("播放页歌词：开", lyricsOn, () -> {
            if (Catalog.showLyrics(this)) return;
            Catalog.setShowLyrics(this, true);
            AppLog.i("ui", "showLyrics -> true");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        lyricsRow.addView(segmentButton("播放页歌词：关（省CPU）", !lyricsOn, () -> {
            if (!Catalog.showLyrics(this)) return;
            Catalog.setShowLyrics(this, false);
            AppLog.i("ui", "showLyrics -> false");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams lyricsLp = fullHeight(46);
        lyricsLp.topMargin = dp(8);
        form.addView(lyricsRow, lyricsLp);

        boolean bgRel = Catalog.bgReleaseUi(this);
        LinearLayout bgRelRow = segmentGroup();
        bgRelRow.addView(segmentButton("后台释放界面：关", !bgRel, () -> {
            if (!Catalog.bgReleaseUi(this)) return;
            Catalog.setBgReleaseUi(this, false);
            AppLog.i("mem", "bgReleaseUi -> false");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        bgRelRow.addView(segmentButton("后台释放界面：开（极限省内存）", bgRel, () -> {
            if (Catalog.bgReleaseUi(this)) return;
            Catalog.setBgReleaseUi(this, true);
            AppLog.i("mem", "bgReleaseUi -> true");
            toast("切到后台 10 秒后自动释放界面，仅保留音频服务");
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams bgRelLp = fullHeight(46);
        bgRelLp.topMargin = dp(8);
        form.addView(bgRelRow, bgRelLp);

        int curCp = Catalog.checkpointSec(this);
        TextView cpLabel = label("进度存档间隔（当前：" + (curCp == 0 ? "仅停播时" : curCp + " 秒") + "，减少后台唤醒与写盘）",
                14, TEXT, false);
        LinearLayout.LayoutParams cpLblLp = fullHeight(28);
        cpLblLp.topMargin = dp(10);
        form.addView(cpLabel, cpLblLp);
        LinearLayout cpRow = segmentGroup();
        int[] cpValues = {15, 30, 60, 0};
        String[] cpNames = {"15 秒", "30 秒", "60 秒", "仅停播时"};
        for (int i = 0; i < cpValues.length; i++) {
            final int sec = cpValues[i];
            cpRow.addView(segmentButton(cpNames[i], sec == curCp, () -> {
                if (sec == Catalog.checkpointSec(this)) return;
                Catalog.setCheckpointSec(this, sec);
                AppLog.i("player", "checkpointSec -> " + sec);
                withPlayback(CarPlayback::refreshCheckpointSchedule);
                showPage(SETTINGS);
            }), new LinearLayout.LayoutParams(0, -1, 1));
        }
        LinearLayout.LayoutParams cpLp = fullHeight(46);
        cpLp.topMargin = dp(4);
        form.addView(cpRow, cpLp);

        // 2. Cache settings
        TextView cacheHeader = label("缓存设置", 20, TEXT, true);
        LinearLayout.LayoutParams chLp = fullHeight(36);
        chLp.topMargin = dp(18);
        form.addView(cacheHeader, chLp);
        boolean autoCache = OfflineStore.autoCacheEnabled(this);
        form.addView(label("播放过的免费整曲自动缓存到本地；超过上限时自动清除最早播放的缓存。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));
        LinearLayout autoRow = segmentGroup();
        autoRow.addView(segmentButton("自动缓存：开", autoCache, () -> {
            OfflineStore.setAutoCacheEnabled(this, true);
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        autoRow.addView(segmentButton("自动缓存：关", !autoCache, () -> {
            OfflineStore.setAutoCacheEnabled(this, false);
            showPage(SETTINGS);
        }), new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams autoLp = fullHeight(46);
        autoLp.topMargin = dp(8);
        form.addView(autoRow, autoLp);

        int currentLimit = OfflineStore.getLimitMb(this);
        TextView limitLabel = label("缓存上限（当前 " + (currentLimit >= 1000 ? (currentLimit / 1000) + " GB" : currentLimit + " MB") + "）",
                14, TEXT, false);
        LinearLayout.LayoutParams llp = fullHeight(28);
        llp.topMargin = dp(10);
        form.addView(limitLabel, llp);
        LinearLayout limitRow = segmentGroup();
        int[] limits = {200, 500, 1000, 2000};
        String[] limitNames = {"200M", "500M", "1G", "2G"};
        for (int i = 0; i < limits.length; i++) {
            final int mb = limits[i];
            limitRow.addView(segmentButton(limitNames[i], mb == currentLimit, () -> {
                OfflineStore.setLimitMb(this, mb);
                AppLog.i("offline", "limit -> " + mb + "MB");
                OfflineStore store = new OfflineStore(this);
                String prot = playback == null ? "" : playback.protectedOfflineId();
                OfflineStore.IdGuard guard = () -> playback == null ? "" : playback.protectedOfflineId();
                disk(() -> {
                    int evicted = store.trimToLimit(prot, guard);
                    if (evicted > 0) finishCacheTask(store, "已自动清理 " + evicted + " 首超出上限的旧缓存");
                });
                showPage(SETTINGS);
            }), new LinearLayout.LayoutParams(0, -1, 1));
        }
        LinearLayout.LayoutParams lrLp = fullHeight(46);
        lrLp.topMargin = dp(4);
        form.addView(limitRow, lrLp);

        // 2. Screen orientation
        LinearLayout orientTitle = horizontal();
        orientTitle.addView(label("屏幕方向", 20, TEXT, true), fullHeight(36));
        LinearLayout.LayoutParams orientHeader = new LinearLayout.LayoutParams(-1, -2);
        orientHeader.topMargin = dp(18);
        form.addView(orientTitle, orientHeader);
        form.addView(label("默认横屏。车机、平板或手机测试可在此切换。\n音量请直接使用车机旋钮、方向盘键或系统音量键调节。", 13, MUTED, false),
                new LinearLayout.LayoutParams(-1, -2));
        LinearLayout orientRow = segmentGroup();
        String currentOrient = orientationMode();
        String[][] modes = {
                {ORIENT_LANDSCAPE, "横屏"},
                {ORIENT_PORTRAIT, "竖屏"},
                {ORIENT_AUTO, "跟随系统"}
        };
        for (int i = 0; i < modes.length; i++) {
            final String mode = modes[i][0];
            orientRow.addView(segmentButton(modes[i][1], mode.equals(currentOrient), () -> {
                if (mode.equals(orientationMode())) return;
                Catalog.config(this).edit().putString("orientation", mode).apply();
                AppLog.i("ui", "orientation -> " + mode);
                applyOrientation();
                showPage(SETTINGS);
            }), new LinearLayout.LayoutParams(0, -1, 1));
        }
        LinearLayout.LayoutParams orientParams = fullHeight(46);
        orientParams.topMargin = dp(8);
        form.addView(orientRow, orientParams);

        // 3. Logs
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.addView(label("运行日志（已脱敏）", 20, TEXT, true), fullHeight(36));
        LinearLayout.LayoutParams logHeaderParams = new LinearLayout.LayoutParams(-1, -2);
        logHeaderParams.topMargin = dp(18);
        form.addView(logHeader, logHeaderParams);
        logStatus = label("正在读取日志…", 13, MUTED, false);
        form.addView(logStatus, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout logActions = horizontal();
        TextView viewLog = button("查看", false, this::viewLogs);
        TextView exportLog = button("导出", false, this::exportLogs);
        TextView clearLog = dangerButton("清空", () -> disk(() -> {
            AppLog.clear(this);
            refreshLogStatus();
            main.post(() -> { if (!isDestroyed()) toast("日志已清空"); });
        }));
        viewLog.setTextSize(14);
        exportLog.setTextSize(14);
        clearLog.setTextSize(14);
        logActions.addView(viewLog, new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams mid = new LinearLayout.LayoutParams(0, dp(44), 1);
        mid.leftMargin = dp(8);
        logActions.addView(exportLog, mid);
        LinearLayout.LayoutParams end = new LinearLayout.LayoutParams(0, dp(44), 1);
        end.leftMargin = dp(8);
        logActions.addView(clearLog, end);
        LinearLayout.LayoutParams logBtnParams = fullHeight(48);
        logBtnParams.topMargin = dp(8);
        form.addView(logActions, logBtnParams);
        refreshLogStatus();

        // 4. Optional private bridge (advanced, at bottom)
        TextView advTitle = label("高级：私有服务（可选）", 18, MUTED, true);
        LinearLayout.LayoutParams advLp = fullHeight(34);
        advLp.topMargin = dp(22);
        form.addView(advTitle, advLp);
        TextView note = label("默认无需填写。仅在你需要听 VIP 完整曲目或单曲直搜时，才填写自建服务地址。", 13, MUTED, false);
        form.addView(note, new LinearLayout.LayoutParams(-1, -2));
        EditText address = field("HTTPS 服务地址（留空即直连）", Catalog.config(this).getString("bridge", ""));
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText secret = field("连接令牌（可选）", Catalog.config(this).getString("token", ""));
        secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout.LayoutParams input = fullHeight(48);
        input.topMargin = dp(8);
        form.addView(address, input);
        LinearLayout.LayoutParams second = fullHeight(48);
        second.topMargin = dp(8);
        form.addView(secret, second);
        LinearLayout actions = horizontal();
        TextView save = button("保存", false, () -> {
            String url = address.getText().toString().trim().replaceAll("/+$", "");
            String token = secret.getText().toString().trim();
            if (!Catalog.isValidBridge(url) || (!url.isEmpty() && !token.matches("[!-~]{16,256}"))) {
                toast("请输入 HTTPS 服务地址和 16 位以上连接令牌，或留空");
                return;
            }
            Catalog.config(this).edit().putString("bridge", url)
                    .putString("token", url.isEmpty() ? "" : token).apply();
            if (searchJob != null) searchJob.cancel(true);
            searchSequence++;
            results = Collections.emptyList();
            collectionResults = Collections.emptyList();
            openCollectionTitle = "";
            searchMessage = "";
            hideKeyboard();
            toast(url.isEmpty() ? "已恢复默认直连模式" : "私有服务已保存");
        });
        actions.addView(save, new LinearLayout.LayoutParams(dp(116), dp(44)));
        LinearLayout.LayoutParams actionsParams = fullHeight(48);
        actionsParams.topMargin = dp(10);
        form.addView(actions, actionsParams);

        scroll.addView(form);
        settingsScroll = scroll;
        if (settingsScrollY > 0) {
            final int restoreY = settingsScrollY;
            scroll.post(() -> scroll.scrollTo(0, restoreY));
        }
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private void applyTheme() {
        theme = Theme.current(this);
        BACKGROUND = theme.bg;
        PANEL = theme.panel;
        BORDER = theme.border;
        RAISED = theme.raised;
        RAISED_BORDER = theme.raisedBorder;
        TROUGH = theme.trough;
        INPUT_BG = theme.input;
        TEXT = theme.text;
        MUTED = theme.muted;
        ACCENT = theme.accent;
        ACCENT_TEXT = theme.accentText;
        ACCENT_SOFT = theme.accentSoft;
        ACCENT_BORDER = theme.accentBorder;
        LYRIC = theme.lyric;
        DANGER_BG = theme.dangerBg;
        DANGER_BORDER = theme.dangerBorder;
        DANGER_TEXT = theme.dangerText;
        DIVIDER = theme.divider;
        RIPPLE_LIGHT = theme.rippleLight;
    }

    @SuppressWarnings("deprecation")
    private void applyWindowBars() {
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(theme.light ? mask : 0, mask);
                if (Build.VERSION.SDK_INT >= 35) {
                    controller.hide(WindowInsets.Type.statusBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        } else if (Build.VERSION.SDK_INT >= 23 && decor != null) {
            int flags = decor.getSystemUiVisibility();
            if (theme.light) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            else flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            decor.setSystemUiVisibility(flags);
        }
    }

    private String orientationMode() {
        String mode = Catalog.config(this).getString("orientation", ORIENT_LANDSCAPE);
        if (ORIENT_PORTRAIT.equals(mode) || ORIENT_AUTO.equals(mode)) return mode;
        return ORIENT_LANDSCAPE;
    }

    private void applyOrientation() {
        String mode = orientationMode();
        int target = ORIENT_PORTRAIT.equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ORIENT_AUTO.equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        if (getRequestedOrientation() != target) setRequestedOrientation(target);
    }

    private boolean isCompact() {
        Configuration cfg = getResources().getConfiguration();
        return cfg.orientation == Configuration.ORIENTATION_PORTRAIT || cfg.screenWidthDp < 560;
    }

    private void bindArt(ImageView view, int targetPx) {
        if (artBitmap != null && !artBitmap.isRecycled()) {
            view.setImageBitmap(artBitmap);
            return;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeResource(getResources(), R.drawable.player_art, bounds);
        int sample = 1;
        int minSide = Math.min(bounds.outWidth, bounds.outHeight);
        while (minSide > 0 && minSide / (sample * 2) >= targetPx) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        artBitmap = BitmapFactory.decodeResource(getResources(), R.drawable.player_art, opts);
        view.setImageBitmap(artBitmap);
    }

    private void setQrBitmap(Bitmap next) {
        if (qrImage != null) qrImage.setImageBitmap(next);
        if (qrBitmapRef != null && qrBitmapRef != next && !qrBitmapRef.isRecycled()) {
            qrBitmapRef.recycle();
        }
        qrBitmapRef = next;
    }

    private void setCoverBitmap(Bitmap next) {
        if (artImage != null) {
            if (next != null) artImage.setImageBitmap(next);
            else if (artBitmap != null && !artBitmap.isRecycled()) artImage.setImageBitmap(artBitmap);
        }
        if (coverBitmap != null && coverBitmap != next && !coverBitmap.isRecycled()) {
            coverBitmap.recycle();
        }
        coverBitmap = next;
    }

    private void clearBitmaps() {
        if (qrImage != null) qrImage.setImageDrawable(null);
        if (qrBitmapRef != null && !qrBitmapRef.isRecycled()) qrBitmapRef.recycle();
        qrBitmapRef = null;
        if (artImage != null) artImage.setImageDrawable(null);
        if (coverBitmap != null && !coverBitmap.isRecycled()) coverBitmap.recycle();
        coverBitmap = null;
        if (artBitmap != null && !artBitmap.isRecycled()) artBitmap.recycle();
        artBitmap = null;
    }

    private void refreshLogStatus() {
        int serial = screenSerial;
        disk(() -> {
            long bytes = AppLog.totalBytes(this);
            String text = String.format(Locale.ROOT,
                    "当前 %.1f KB（上限 256 KB，不含 Cookie/令牌/手机号/验证码）", bytes / 1024.0);
            main.post(() -> {
                if (!isDestroyed() && serial == screenSerial && logStatus != null) {
                    logStatus.setText(text);
                }
            });
        });
    }

    private void viewLogs() {
        int serial = screenSerial;
        disk(() -> {
            String tail = AppLog.readTail(this, 12 * 1024);
            main.post(() -> {
                if (isDestroyed() || serial != screenSerial) return;
                TextView body = label(tail, 12, TEXT, false);
                body.setTypeface(Typeface.MONOSPACE);
                body.setTextIsSelectable(true);
                body.setPadding(dp(14), dp(10), dp(14), dp(10));
                ScrollView scroller = new ScrollView(this);
                scroller.addView(body);
                new android.app.AlertDialog.Builder(this)
                        .setTitle("最近日志（已脱敏）")
                        .setView(scroller)
                        .setNegativeButton("关闭", null)
                        .setPositiveButton("复制", (d, w) -> {
                            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("qishui-log", tail));
                            toast("已复制日志");
                        }).show();
            });
        });
    }

    private void exportLogs() {
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "qishui-car-log.txt");
        try {
            awaitingSystemPicker = true;
            startActivityForResult(create, EXPORT_LOG);
        } catch (android.content.ActivityNotFoundException noPicker) {
            awaitingSystemPicker = false;
            toast("设备未提供文件保存器，请点「查看」后复制");
        }
    }

    private void hideKeyboard() {
        View focused = getCurrentFocus();
        if (focused == null) return;
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(focused.getWindowToken(), 0);
        focused.clearFocus();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            int code = event.getKeyCode();
            String action = MediaButtonReceiver.mapKey(code);
            if (action != null) {
                AppLog.i("key", "media key=" + code + " action=" + action);
                withPlayback(service -> service.handleCommand(action));
                return true;
            }
            if (code >= KeyEvent.KEYCODE_HEADSETHOOK && code <= KeyEvent.KEYCODE_MEDIA_EJECT) {
                AppLog.i("key", "unhandled key=" + code);
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (page == SEARCH && !openCollectionTitle.isEmpty()) {
            openCollectionTitle = "";
            showPage(collectionReturnPage);
        } else if (page == PHONE || page == SETTINGS) showPage(ACCOUNT);
        else if (page != PLAY) showPage(PLAY);
        else moveTaskToBack(true);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private static String clock(long millis) {
        long seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private LinearLayout.LayoutParams fullHeight(int height) {
        return new LinearLayout.LayoutParams(-1, dp(height));
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout horizontal() {
        return new LinearLayout(this);
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color);
        return shape;
    }

    private GradientDrawable bordered(int fill, int stroke, int radius) {
        GradientDrawable shape = surface(fill, radius);
        shape.setStroke(Math.max(1, dp(1)), stroke);
        return shape;
    }

    private RippleDrawable ripple(int color) {
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE_LIGHT), surface(color, 12),
                surface(Color.WHITE, 12));
    }

    private RippleDrawable rippleBordered(int fill, int stroke, int radius, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                bordered(fill, stroke, radius), surface(Color.WHITE, radius));
    }

    private final class PillButton extends TextView {
        PillButton(Context context) { super(context); }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            setAlpha(isEnabled() ? 1f : 0.42f);
        }
    }

    private TextView styledButton(String text, int size, int textColor, boolean bold,
                                  int fill, int stroke, int radius, int rippleColor, Runnable action) {
        PillButton btn = new PillButton(this);
        btn.setText(text);
        btn.setTextSize(size);
        btn.setTextColor(textColor);
        if (bold) btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setBackground(rippleBordered(fill, stroke, radius, rippleColor));
        btn.setOnClickListener(v -> action.run());
        btn.setFocusable(true);
        return btn;
    }

    private TextView button(String text, boolean primary, Runnable action) {
        return primary
                ? styledButton(text, 15, ACCENT_TEXT, true, ACCENT, ACCENT, 12, 0x30000000, action)
                : styledButton(text, 15, TEXT, true, RAISED, RAISED_BORDER, 12, RIPPLE_LIGHT, action);
    }

    private TextView dangerButton(String text, Runnable action) {
        return styledButton(text, 15, DANGER_TEXT, true, DANGER_BG, DANGER_BORDER, 12, RIPPLE_LIGHT, action);
    }

    private LinearLayout segmentGroup() {
        LinearLayout group = horizontal();
        group.setPadding(dp(3), dp(3), dp(3), dp(3));
        group.setBackground(bordered(TROUGH, BORDER, 12));
        return group;
    }

    private TextView segmentButton(String text, boolean selected, Runnable action) {
        return styledButton(text, 14, selected ? ACCENT : MUTED, selected,
                selected ? ACCENT_SOFT : 0x00000000,
                selected ? ACCENT_BORDER : 0x00000000,
                9, RIPPLE_LIGHT, action);
    }

    private void addToolbarButton(LinearLayout row, String title, boolean primary, Runnable action) {
        TextView button = button(title, primary, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(48));
        params.leftMargin = dp(8);
        button.setPadding(dp(16), 0, dp(16), 0);
        row.addView(button, params);
    }

    private EditText field(String hint, String value) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextSize(15);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setText(value);
        field.setBackground(bordered(INPUT_BG, RAISED_BORDER, 12));
        field.setPadding(dp(14), 0, dp(14), 0);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        return field;
    }

    private Glyph glyph(int kind, String description, Runnable action) {
        Glyph glyph = new Glyph(this, kind);
        glyph.setContentDescription(description);
        glyph.setBackground(kind == 1
                ? rippleBordered(ACCENT, ACCENT, 16, 0x30000000)
                : rippleBordered(RAISED, RAISED_BORDER, 14, RIPPLE_LIGHT));
        glyph.setOnClickListener(v -> action.run());
        glyph.setFocusable(true);
        glyph.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
        return glyph;
    }

    private final class Glyph extends View {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path triangle = new Path();
        private boolean playing;

        Glyph(Context context, int kind) {
            super(context);
            this.kind = kind;
        }

        void setPlaying(boolean value) {
            if (playing == value) return;
            playing = value;
            setContentDescription(value ? "暂停" : "播放");
            invalidate();
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            setAlpha(isEnabled() ? 1f : .45f);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            float scale = (getHeight() < dp(46) ? dp(18) : dp(24)) / 24f;
            canvas.scale(scale, scale);
            paint.setColor(kind == 1 ? ACCENT_TEXT : TEXT);
            if (kind == 1 && playing) {
                canvas.drawRoundRect(-8, -10, -2, 10, 1, 1, paint);
                canvas.drawRoundRect(2, -10, 8, 10, 1, 1, paint);
            } else {
                if (kind == 0) canvas.scale(-1, 1);
                triangle.reset();
                triangle.moveTo(-8, -10);
                triangle.lineTo(kind == 1 ? 10 : 6, 0);
                triangle.lineTo(-8, 10);
                triangle.close();
                canvas.drawPath(triangle, paint);
                if (kind != 1) canvas.drawRoundRect(7, -10, 10, 10, 1, 1, paint);
            }
            canvas.restore();
        }
    }

    private TextView navTab(String text, boolean active, int size, Runnable action) {
        return styledButton(text, size, active ? ACCENT : MUTED, active,
                active ? ACCENT_SOFT : 0x00000000,
                active ? ACCENT_BORDER : 0x00000000,
                22, RIPPLE_LIGHT, action);
    }

    private RippleDrawable sceneCardBg(int paletteIndex, boolean selected) {
        int[] colors = SCENE_GRADIENTS[paletteIndex % SCENE_GRADIENTS.length];
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        shape.setCornerRadius(dp(14));
        if (selected) shape.setStroke(dp(2), ACCENT);
        else shape.setStroke(dp(1), 0x22ffffff);
        return new RippleDrawable(ColorStateList.valueOf(0x38ffffff), shape, surface(Color.WHITE, 14));
    }

    private static void clipRounded(View view, int radiusPx) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    private final class CollectionAdapter extends BaseAdapter {
        private final List<Catalog.SearchItem> items;

        CollectionAdapter(List<Catalog.SearchItem> items) {
            this.items = items;
        }

        @Override public int getCount() { return items.size(); }
        @Override public Catalog.SearchItem getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int index, View reusable, ViewGroup parent) {
            LinearLayout row;
            if (reusable == null) {
                row = horizontal();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(6), dp(10), dp(6));
                row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, dp(58)));
                TextView num = label("", 12, MUTED, true);
                num.setGravity(Gravity.CENTER);
                row.addView(num, new LinearLayout.LayoutParams(dp(28), -1));
                LinearLayout info = vertical();
                info.setGravity(Gravity.CENTER_VERTICAL);
                info.setPadding(dp(6), 0, dp(6), 0);
                TextView name = label("", 15, TEXT, true);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                TextView sub = label("", 12, MUTED, false);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(name);
                info.addView(sub);
                row.addView(info, new LinearLayout.LayoutParams(0, -1, 1));
                TextView arrow = label("›", 20, MUTED, false);
                arrow.setGravity(Gravity.CENTER);
                row.addView(arrow, new LinearLayout.LayoutParams(dp(24), -1));
            } else row = (LinearLayout) reusable;
            Catalog.SearchItem item = getItem(index);
            ((TextView) row.getChildAt(0)).setText(String.format(Locale.ROOT, "%02d", index + 1));
            LinearLayout info = (LinearLayout) row.getChildAt(1);
            ((TextView) info.getChildAt(0)).setText(item.title);
            ((TextView) info.getChildAt(1)).setText(item.subtitle);
            return row;
        }
    }

    private final class TracksAdapter extends BaseAdapter {
        private List<Track> rows;
        private final boolean queue;
        private final GradientDrawable selectedBg;

        TracksAdapter(List<Track> rows, boolean queue) {
            this.rows = rows;
            this.queue = queue;
            this.selectedBg = surface(ACCENT_SOFT, 10);
        }

        void setTracks(List<Track> tracks) {
            rows = tracks;
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public Track getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int index, View reusable, ViewGroup parent) {
            LinearLayout row;
            if (reusable == null) {
                row = horizontal();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), 0, dp(10), 0);
                row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, dp(56)));
                TextView num = label("", 13, MUTED, true);
                num.setGravity(Gravity.CENTER);
                row.addView(num, new LinearLayout.LayoutParams(dp(28), -1));
                LinearLayout info = vertical();
                info.setGravity(Gravity.CENTER_VERTICAL);
                info.setPadding(dp(6), 0, dp(6), 0);
                TextView name = label("", 15, TEXT, true);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                TextView artist = label("", 12, MUTED, false);
                artist.setSingleLine(true);
                artist.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(name);
                info.addView(artist);
                row.addView(info, new LinearLayout.LayoutParams(0, -1, 1));
                TextView dur = label("", 12, MUTED, false);
                dur.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                row.addView(dur, new LinearLayout.LayoutParams(-2, -1));
            } else row = (LinearLayout) reusable;
            Track track = getItem(index);
            boolean selected = queue && playback != null && playback.index() == index;
            boolean cached = track.offline || hasCachedTrack(track.id);
            TextView num = (TextView) row.getChildAt(0);
            num.setText(selected ? "▶" : String.format(Locale.ROOT, "%02d", index + 1));
            num.setTextColor(selected ? ACCENT : MUTED);
            LinearLayout info = (LinearLayout) row.getChildAt(1);
            TextView name = (TextView) info.getChildAt(0);
            name.setText(track.title);
            name.setTextColor(selected ? ACCENT : TEXT);
            String sub = track.artist;
            if (cached) sub += (sub.isEmpty() ? "" : " · ") + "已缓存";
            ((TextView) info.getChildAt(1)).setText(sub);
            ((TextView) row.getChildAt(2)).setText(Track.formatDuration(track.durationMs));
            row.setBackground(selected ? selectedBg : null);
            return row;
        }
    }
}
