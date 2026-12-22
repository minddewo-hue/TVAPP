package com.familytv.player;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.util.SparseLongArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public final class PlayerActivity extends Activity {
    private static final String TAG = "FamilyTvPlayer";
    private static final String PREFS = KioskState.PREFS;
    private static final String SERVER_ADDRESS = "server_address";
    private static final String DEFAULT_SERVER = BuildConfig.DEFAULT_SERVER_URL;
    private static final String PLAYBACK_SPEED = "playback_speed";
    private static final String DEVICE_NAME = "device_name";
    private static final String SUBTITLES_ENABLED = "subtitles_enabled";
    private static final String MUTE_PLAYBACK = "mute_playback";
    private static final String IDLE_CACHE_ENABLED = "idle_cache_enabled";
    static final String AUTO_PLAY_NEXT = "auto_play_next";
    static final String POST_WATCH_QUIZ = "post_watch_quiz";
    private static final String KIOSK_DISABLED = "kiosk_disabled";
    private static final String SEARCH_PIN_REQUIRED = "search_pin_required";
    private static final String HOME_ON_LAUNCH = "home_on_launch";

    private static final String STATE_CURRENT_ID = "state_current_id";
    private static final String STATE_WANTS_PLAYBACK = "state_wants_playback";
    private static final String STATE_CONTINUOUS_WATCH_MS = "state_continuous_watch_ms";
    private static final String STATE_SLEEP_DEADLINE = "state_sleep_deadline";
    private static final String STATE_FOCUSED_ID = "state_focused_id";

    private static final String COOCAA_HOME_ACTION = "coocaa.intent.action.HOME_MAIN";
    private static final String COOCAA_HOME_CATEGORY = "android.intent.category.HOME.CC_MAIN";
    private static final String COOCAA_HOME_ACTION_ALT = "coocaa.intent.action.HOME";
    private static final String COOCAA_HOME_CATEGORY_ALT = "android.intent.category.HOME.CC";

    private static final long POLL_INTERVAL_MS = 45000;
    private static final long POLL_INTERVAL_SSE_MS = 300000;
    private static final long PROGRESS_INTERVAL_MS = 15000;
    private static final long STATE_TICK_PLAYING_MS = 30000;
    private static final long STATE_TICK_IDLE_MS = 45000;
    private static final long RECOMMEND_COOLDOWN_MS = 60000;
    private static final long CACHE_CLEANUP_INTERVAL_MS = 10L * 60 * 1000;
    private static final int MAX_PREPARE_FAILURES = 3;
    private static final long PREPARE_RETRY_DELAY_MS = 800;
    private static final int RESUME_MIN_POSITION_MS = 5000;
    static final int SEEK_STEP_MS = 10000;

    private final Handler handler = new Handler(Looper.getMainLooper());

    // Dedicated executors to prevent head-of-line blocking across interactive UI, telemetry,
    // cache maintenance, and background video prefetching.
    private final ExecutorService uiApiExecutor = Executors.newFixedThreadPool(2);
    private final ExecutorService telemetryExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService cacheControlExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService idleDownloadExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService prepareWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService eventWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService recommendWorker = Executors.newSingleThreadExecutor();

    private final List<ServerApi.PlaylistItem> playlist = new ArrayList<>();
    private final SparseLongArray keyDownAt = new SparseLongArray();
    private final HomeRows.Position homePosition = new HomeRows.Position();
    private final Map<String, String> listSelection = new HashMap<>();
    private final List<SubtitleParser.Cue> subtitleCues = new ArrayList<>();
    private final List<AlertDialog> activeDialogs = new ArrayList<>();
    private final Set<String> prepareFailedIds = new HashSet<>();

    private SharedPreferences prefs;
    private DeviceIdentityStore identityStore;
    private ParentPinManager parentPinManager;
    private WatchPolicyController watchPolicy;
    private PlayerOverlayController hud;
    private ServerApi api;
    private volatile VideoCache cache;
    private CoverLoader coverLoader;
    private LocalLibraryStore localLibraryStore;
    private IdleCacheManager idleCacheManager;
    private AppUpdater updater;

    private VideoPlayerView video;
    private FrameLayout homeLayer;
    private KidsHome home;
    private AudioManager audioManager;
    private MediaSession mediaSession;

    private AlertDialog menuDialog;
    private AlertDialog queueDialog;
    private AlertDialog historyDialog;
    private AlertDialog coverDialog;
    private AlertDialog searchDialog;
    private AlertDialog settingsDialog;
    private TextView settingsStatus;
    private AlertDialog reportDialog;

    private volatile String playlistEtag = "";
    private volatile boolean eventsConnected;
    private volatile boolean livePlaylistLoaded;
    private volatile boolean foreground;

    private String focusedId;
    private boolean prepared;
    private boolean buffering;
    private boolean failed;
    private boolean wantsPlayback = true;
    private boolean refreshing;
    private boolean refreshAgain;
    private boolean downloading;
    private boolean recommendInFlight;
    private boolean serverError;
    private boolean eventsRunning;
    private boolean localPlayback;
    private boolean directPlayback;
    private int pendingSeek = -1;
    private long pendingSeekAt;
    private volatile int playGeneration;
    private int refreshGeneration;
    private int serverGeneration;
    private int eventGeneration;
    private ServerApi.PrepareCall prepareCall;
    private int prepareFailures;
    private long lastProgressAt;
    private long lastStateAt;
    private String currentId;
    private String lastPlayedId;
    private long lastPlayedAddedAt;
    private int progressInFlight;
    private boolean stateInFlight;
    private boolean statePending;
    private String lastStateId = "";
    private long lastStatePosition = -1;
    private boolean lastStatePlaying;
    private float playbackSpeed = 1f;
    private int loopA = -1;
    private int loopB = -1;
    private long lastLoopSeekAt;
    private long sleepDeadline;
    private boolean sleepWarned;
    private long pendingWatchMs;
    private long lastRecommendAt;
    private long todayWatchMs;
    private long todayDayStart;
    private String homeSnapshot = "";
    private String currentBatchId = "";
    private String lastReportedImpressionKey = "";
    private boolean emptyLibrary;
    private boolean scheduleAdvisoryShown;
    private boolean homePending;
    private Runnable pendingAutoNext;
    private String subtitleId = "";
    private boolean subtitlesEnabled;
    private boolean mutePlayback;
    private long suppressPlaybackKeysUntil;
    private DevicePolicyManager devicePolicy;
    private ComponentName adminComponent;
    private boolean kioskPromptShown;
    private static volatile long systemFlowUntil;

    private final Runnable scheduleRecheck = this::refreshPlaylist;
    private final Runnable recommendRetry = this::retryRecommendation;

    private final Runnable sleepTick = new Runnable() {
        @Override
        public void run() {
            if (!foreground || sleepDeadline <= 0) {
                return;
            }
            long remaining = sleepDeadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                sleepDeadline = 0;
                sleepWarned = false;
                if (wantsPlayback) {
                    wantsPlayback = false;
                    applyPlaybackState();
                }
                hud.showBadge(getString(R.string.sleep_done));
                hud.status.setText(statusText());
                reportTvState(true);
                return;
            }
            if (remaining <= 60000 && !sleepWarned) {
                sleepWarned = true;
                hud.showBadge(getString(R.string.sleep_warning));
            }
            hud.status.setText(statusText());
            handler.postDelayed(this, 1000);
        }
    };

    private final Runnable updateProgress = new Runnable() {
        @Override
        public void run() {
            if (!foreground || !prepared || !wantsPlayback) {
                return;
            }
            if (serverError && enforceOfflineScheduleIfNeeded()) {
                return;
            }
            refreshProgress();
            checkLoop();
            renderOverlay();
            updateSubtitle();
            reportProgress(false);
            handler.postDelayed(this, 250);
        }
    };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!foreground) {
                return;
            }
            refreshPlaylist();
            handler.postDelayed(this, eventsConnected ? POLL_INTERVAL_SSE_MS : POLL_INTERVAL_MS);
        }
    };

    private final Runnable stateTick = new Runnable() {
        @Override
        public void run() {
            if (!foreground) {
                return;
            }
            reportTvState(false);
            long interval = (prepared && wantsPlayback) ? STATE_TICK_PLAYING_MS : STATE_TICK_IDLE_MS;
            handler.postDelayed(this, interval);
        }
    };

    private final Runnable cacheCleanup = new Runnable() {
        @Override
        public void run() {
            if (!foreground) {
                return;
            }
            final VideoCache currentCache = cache;
            if (currentCache != null) {
                cacheControlExecutor.execute(currentCache::removeIncomplete);
                fillCache();
            }
            handler.postDelayed(this, CACHE_CLEANUP_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        CrashLogger.install(this);
        devicePolicy = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        adminComponent = new ComponentName(this, FamilyDeviceAdmin.class);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        identityStore = new DeviceIdentityStore(this, prefs);
        parentPinManager = new ParentPinManager(prefs);
        watchPolicy = new WatchPolicyController(prefs);

        applyLaunchOptions(getIntent());
        if (KioskState.isExited(this)) {
            if (isUserLaunch(getIntent())) {
                prefs.edit().remove(KioskState.EXIT_TO_TV).apply();
            } else {
                exitToTvHomeSilently();
                finishAndRemoveTask();
                return;
            }
        }

        homePending = prefs.getBoolean(HOME_ON_LAUNCH, true);
        playbackSpeed = prefs.getFloat(PLAYBACK_SPEED, 1f);
        if (Float.isNaN(playbackSpeed) || Float.isInfinite(playbackSpeed)
                || playbackSpeed < 0.25f || playbackSpeed > 3f) {
            playbackSpeed = 1f;
        }
        subtitlesEnabled = prefs.getBoolean(SUBTITLES_ENABLED, true);
        mutePlayback = prefs.getBoolean(MUTE_PLAYBACK, false);
        todayDayStart = dayStartMillis();

        if (savedState != null) {
            currentId = savedState.getString(STATE_CURRENT_ID, null);
            wantsPlayback = savedState.getBoolean(STATE_WANTS_PLAYBACK, true);
            watchPolicy.restoreContinuousWatchMs(savedState.getLong(STATE_CONTINUOUS_WATCH_MS, 0L));
            sleepDeadline = savedState.getLong(STATE_SLEEP_DEADLINE, 0L);
            focusedId = savedState.getString(STATE_FOCUSED_ID, null);
            if (currentId != null) {
                homePending = false;
            }
        }

        String address;
        if (getPackageName().endsWith(".preview")) {
            address = prefs.getString(SERVER_ADDRESS, "http://127.0.0.1:18788");
        } else if (BuildConfig.FORCE_DEFAULT_SERVER) {
            address = DEFAULT_SERVER;
            prefs.edit().putString(SERVER_ADDRESS, DEFAULT_SERVER).apply();
        } else {
            address = prefs.getString(SERVER_ADDRESS, DEFAULT_SERVER);
        }
        if (BuildConfig.DEBUG_BUILD && getIntent() != null
                && getIntent().getBooleanExtra("smoke", false)) {
            address = "http://127.0.0.1:18787";
            mutePlayback = true;
            homePending = true;
        }
        try {
            address = ServerApi.normalize(address);
        } catch (IllegalArgumentException error) {
            address = DEFAULT_SERVER;
        }

        String devId = identityStore.deviceId();
        String devKey = identityStore.deviceKey(address);
        api = new ServerApi(address, devId, devKey);
        cache = createCache();
        localLibraryStore = new LocalLibraryStore(getNoBackupFilesDir());

        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        int memoryClassMb = am != null ? am.getMemoryClass() : 64;
        coverLoader = new CoverLoader(new File(getCacheDir(), "covers"), handler, memoryClassMb,
            new CoverLoader.Provider() {
                @Override public ServerApi api() { return api; }
                @Override public VideoCache cache() { return cache; }
                @Override public String deviceId() { return identityStore.deviceId(); }
            });

        idleCacheManager = new IdleCacheManager(idleDownloadExecutor, handler, new IdleCacheManager.Host() {
            @Override public boolean isIdleForCaching() { return PlayerActivity.this.isIdleForCaching(); }
            @Override public boolean isUnmetered() { return unmetered(); }
            @Override public boolean isForeground() { return foreground; }
            @Override public boolean isScheduleBlocked() { return watchPolicy.isScheduleBlocked(); }
            @Override public VideoCache cache() { return cache; }
            @Override public ServerApi api() { return api; }
            @Override public List<ServerApi.PlaylistItem> playlistSnapshot() { return new ArrayList<>(playlist); }
            @Override public String currentPlayingId() { return currentId; }
            @Override public void onStatusChanged() { updateHomeCacheStatus(); }
            @Override public void onItemCached(String id) {
                if (home != null && !isDialogShowing()) {
                    home.remember();
                    openKidsHome();
                }
            }
        });

        updater = new AppUpdater(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        setupMediaSession();
        buildPlayerUi();
        setupVideoListeners();
        hideSystemBars();
        applyKioskPolicy();

        // Hydrate cached playlist snapshot asynchronously off the UI thread!
        final VideoCache startupCache = cache;
        final int expectedServerGen = serverGeneration;
        cacheControlExecutor.execute(() -> {
            startupCache.removeIncomplete();
            LocalLibraryStore.Snapshot snapshot = localLibraryStore.load();
            if (snapshot == null || snapshot.data == null || snapshot.data.items.isEmpty()) {
                return;
            }
            handler.post(() -> {
                if (isFinishing() || expectedServerGen != serverGeneration || livePlaylistLoaded) {
                    return;
                }
                WatchPolicyController.ScheduleDecision offlineDecision =
                    watchPolicy.evaluateOfflineSchedule(System.currentTimeMillis());
                playlistEtag = snapshot.etag;
                playlist.clear();
                playlist.addAll(snapshot.data.items);
                emptyLibrary = snapshot.data.emptyLibrary;
                syncPlaybackSwitchesFromServer(snapshot.data, false);
                todayWatchMs = Math.max(todayWatchMs, snapshot.data.todayWatchMs);
                startupCache.sync(playlist);
                if (offlineDecision.blocked) {
                    applyScheduleBlockUi();
                    return;
                }
                if (currentId != null && indexOf(currentId) >= 0) {
                    play(indexOf(currentId));
                } else {
                    openKidsHome();
                }
            });
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentId != null) {
            outState.putString(STATE_CURRENT_ID, currentId);
        }
        outState.putBoolean(STATE_WANTS_PLAYBACK, wantsPlayback);
        if (watchPolicy != null) {
            outState.putLong(STATE_CONTINUOUS_WATCH_MS, watchPolicy.continuousWatchMs());
        }
        outState.putLong(STATE_SLEEP_DEADLINE, sleepDeadline);
        if (focusedId != null) {
            outState.putString(STATE_FOCUSED_ID, focusedId);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        hideSystemBars();
        if (updater != null) {
            updater.resume();
            updater.check(false);
        }
        if (cache != null) {
            cacheControlExecutor.execute(cache::removeIncomplete);
        }
        if (mediaSession != null && prepared) {
            mediaSession.setActive(true);
        }
        if (prepared && wantsPlayback && !watchPolicy.isPlaybackBlocked()) {
            watchPolicy.onPlaybackResumed(SystemClock.elapsedRealtime());
            video.start();
            handler.removeCallbacks(updateProgress);
            handler.post(updateProgress);
        } else if (!prepared && currentId != null && !downloading && !failed
                && !watchPolicy.isPlaybackBlocked()) {
            retryCurrent();
        }
        startEvents();
        refreshPlaylist();
        handler.removeCallbacks(stateTick);
        handler.postDelayed(stateTick, 10000);
        handler.removeCallbacks(poll);
        handler.postDelayed(poll, POLL_INTERVAL_MS);
        handler.removeCallbacks(sleepTick);
        if (sleepDeadline > 0) {
            handler.post(sleepTick);
        }
        handler.removeCallbacks(cacheCleanup);
        handler.postDelayed(cacheCleanup, CACHE_CLEANUP_INTERVAL_MS);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (KioskState.isExited(this) && !isUserLaunch(getIntent())) {
            exitToTvHomeSilently();
            finishAndRemoveTask();
            return;
        }
        applyKioskPolicy();
        startKiosk();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String previousServer = api == null ? null : api.base();
        applyLaunchOptions(intent);
        if (!KioskState.isExited(this)) {
            resetServerIfChanged(previousServer);
            return;
        }
        if (isUserLaunch(intent)) {
            prefs.edit().remove(KioskState.EXIT_TO_TV).apply();
            resetServerIfChanged(previousServer);
            return;
        }
        exitToTvHomeSilently();
        finishAndRemoveTask();
    }

    /**
     * Launch extra overrides ({@code server_address}, {@code disable_kiosk}, {@code mute_playback})
     * are strictly restricted to {@link BuildConfig#DEBUG_BUILD} so production exported
     * {@link PlayerActivity} can never be hijacked via Intent injection.
     */
    private void applyLaunchOptions(Intent intent) {
        if (!BuildConfig.DEBUG_BUILD || intent == null || prefs == null) {
            return;
        }
        if (intent.hasExtra("server_address")) {
            try {
                String address = ServerApi.normalize(intent.getStringExtra("server_address"));
                prefs.edit().putString(SERVER_ADDRESS, address).apply();
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (intent.hasExtra("mute_playback")) {
            mutePlayback = intent.getBooleanExtra("mute_playback", false);
            prefs.edit().putBoolean(MUTE_PLAYBACK, mutePlayback).apply();
            if (video != null) {
                video.setVolume(mutePlayback ? 0f : 1f);
            }
        }
        if (intent.hasExtra("disable_kiosk")) {
            prefs.edit().putBoolean(KIOSK_DISABLED,
                intent.getBooleanExtra("disable_kiosk", false)).apply();
        }
    }

    private void resetServerIfChanged(String previousServer) {
        if (api == null || previousServer == null) {
            return;
        }
        String target = previousServer;
        try {
            target = ServerApi.normalize(prefs.getString(SERVER_ADDRESS, previousServer));
        } catch (IllegalArgumentException ignored) {
        }
        if (!previousServer.equals(target)) {
            resetServer(target);
        }
    }

    @Override
    protected void onStop() {
        foreground = false;
        parentPinManager.clearSession();
        watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
        handler.removeCallbacks(poll);
        handler.removeCallbacks(stateTick);
        handler.removeCallbacks(updateProgress);
        handler.removeCallbacks(sleepTick);
        handler.removeCallbacks(cacheCleanup);
        handler.removeCallbacks(scheduleRecheck);
        if (hud != null) {
            hud.cancelTimers();
        }
        cancelAutoNext();
        if (prepared) {
            reportProgress(true);
            video.pause();
        }
        reportTvState(true);
        if (mediaSession != null) {
            mediaSession.setActive(false);
        }
        eventsRunning = false;
        eventsConnected = false;
        eventGeneration++;
        if (api != null) {
            api.closeEvents();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (updater != null) {
            updater.close();
        }
        cancelCurrentWork();
        handler.removeCallbacksAndMessages(null);
        if (video != null) {
            video.release();
        }
        if (mediaSession != null) {
            mediaSession.release();
        }
        if (api != null) {
            api.closeEvents();
        }
        for (AlertDialog dialog : new ArrayList<>(activeDialogs)) {
            dialog.dismiss();
        }
        activeDialogs.clear();
        uiApiExecutor.shutdownNow();
        telemetryExecutor.shutdownNow();
        cacheControlExecutor.shutdownNow();
        idleDownloadExecutor.shutdownNow();
        prepareWorker.shutdownNow();
        eventWorker.shutdownNow();
        recommendWorker.shutdownNow();
        if (coverLoader != null) {
            coverLoader.shutdown();
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
            if (updater != null) {
                updater.windowFocused();
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH
                || keyCode == KeyEvent.KEYCODE_ESCAPE
                || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            return true;
        }
        if (parentPinManager != null && parentPinManager.isShowing()) {
            if (parentPinManager.handleKeyEvent(event)) {
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        if (isDialogShowing()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                    || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return super.dispatchKeyEvent(event);
            }
            AlertDialog dialog = activeDialogs.get(activeDialogs.size() - 1);
            if (dialog != null && dialog.isShowing()) {
                dialog.dispatchKeyEvent(event);
            }
            return true;
        }
        if (home != null) {
            if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    openMenu();
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_SEARCH) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    openSearch();
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            keyDownAt.put(keyCode, SystemClock.uptimeMillis());
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            long downAt = keyDownAt.get(keyCode, 0L);
            keyDownAt.delete(keyCode);
            if (downAt == 0L) {
                return true;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && SystemClock.uptimeMillis() < suppressPlaybackKeysUntil
                && isPlaybackControlKey(keyCode)) {
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event);
        }

        // Back always returns to KidsHome without sending negative "skip" feedback!
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) {
                if (hud != null && hud.isInteractiveFocused()) {
                    hud.hideOverlay();
                }
                openKidsHome();
            }
            return true;
        }

        // If the interactive playback quickBar has D-pad focus, route D-pad navigation to it!
        if (hud != null && hud.isInteractiveFocused()) {
            if (hud.handleInteractiveKeyDown(keyCode)) {
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return super.dispatchKeyEvent(event);
            }
        }

        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (event.getRepeatCount() == 0) {
                    togglePlayback();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                mediaPlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                mediaPause();
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                wantsPlayback = false;
                applyPlaybackState();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seekBy(-SEEK_STEP_MS);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seekBy(SEEK_STEP_MS);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (event.getRepeatCount() == 0) {
                    if (watchPolicy.isScheduleBlocked()) {
                        return true;
                    }
                    refreshProgress();
                    renderOverlay();
                    hud.summonInteractive();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (event.getRepeatCount() == 0) {
                    openEpisodeOrQueueSwitcher();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (event.getRepeatCount() == 0) {
                    playNextWithoutSkipFeedback();
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (event.getRepeatCount() == 0) {
                    openMenu();
                }
                return true;
            case KeyEvent.KEYCODE_SEARCH:
                if (event.getRepeatCount() == 0) {
                    openSearch();
                }
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    private boolean isPlaybackControlKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                return true;
            default:
                return false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (parentPinManager != null && parentPinManager.isShowing()) {
            parentPinManager.hide();
            return;
        }
        if (isDialogShowing()) {
            AlertDialog dialog = activeDialogs.get(activeDialogs.size() - 1);
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
                return;
            }
        }
        if (home == null) {
            openKidsHome();
        } else {
            openMenu();
        }
    }

    String serverBaseUrl() {
        return api != null ? api.base() : DEFAULT_SERVER;
    }

    boolean updatesLocked() {
        return false;
    }

    private boolean isDeviceOwner() {
        return devicePolicy != null && devicePolicy.isDeviceOwnerApp(getPackageName());
    }

    private void applyKioskPolicy() {
        if (!BuildConfig.KIOSK_MODE) {
            return;
        }
        if (prefs != null && prefs.getBoolean(KIOSK_DISABLED, false)) {
            return;
        }
        if (!isDeviceOwner()) {
            return;
        }
        try {
            devicePolicy.setLockTaskPackages(adminComponent, new String[]{getPackageName()});
            if (Build.VERSION.SDK_INT >= 28) {
                devicePolicy.setLockTaskFeatures(adminComponent,
                    DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
            }
        } catch (SecurityException error) {
            Log.w(TAG, "Kiosk policy rejected: " + error.getMessage());
        }
    }

    private void startKiosk() {
        if (!BuildConfig.KIOSK_MODE) {
            return;
        }
        if (getPackageName().endsWith(".test") || getPackageName().endsWith(".preview")) {
            return;
        }
        if (prefs != null && prefs.getBoolean(KIOSK_DISABLED, false)) {
            return;
        }
        systemFlowUntil = 0;
        if (isInLockTaskMode() || kioskPromptShown) {
            return;
        }
        kioskPromptShown = true;
        try {
            startLockTask();
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Lock task start failed: " + error.getMessage());
        }
    }

    private boolean isInLockTaskMode() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        return manager != null && manager.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
    }

    static void allowSystemFlowStatic() {
        systemFlowUntil = SystemClock.elapsedRealtime() + 300000;
    }

    void unlockForSystemFlow() {
        kioskPromptShown = false;
        allowSystemFlowStatic();
        try {
            stopLockTask();
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Lock task stop failed: " + error.getMessage());
        }
    }

    static boolean isSystemFlowAllowed() {
        return SystemClock.elapsedRealtime() < systemFlowUntil;
    }

    private String deviceName() {
        String name = prefs.getString(DEVICE_NAME, "").trim();
        return name.isEmpty() ? Build.MODEL : name;
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException error) {
            return "";
        }
    }

    private long dayStartMillis() {
        Calendar calendar = Calendar.getInstance();
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTimeInMillis();
    }

    private void refreshTodayCounterRollover() {
        long day = dayStartMillis();
        if (day != todayDayStart) {
            todayDayStart = day;
            todayWatchMs = 0L;
        }
    }

    private void loadSubtitles(String id, int generation) {
        if (api == null || id == null) {
            return;
        }
        subtitleCues.clear();
        subtitleId = id;
        if (hud != null) {
            hud.subtitleView.setText("");
            hud.subtitleView.setVisibility(View.GONE);
        }
        final ServerApi currentApi = api;
        final String subtitleFor = id;
        uiApiExecutor.execute(() -> {
            try {
                String text = currentApi.subtitle(subtitleFor);
                List<SubtitleParser.Cue> parsed = SubtitleParser.parse(text);
                handler.post(() -> {
                    if (!foreground || generation != playGeneration
                            || !subtitleFor.equals(currentId)) {
                        return;
                    }
                    subtitleCues.clear();
                    subtitleCues.addAll(parsed);
                    updateSubtitle();
                });
            } catch (IOException error) {
                Log.w(TAG, "Subtitle load failed: " + error.getMessage());
            }
        });
    }

    private void updateSubtitle() {
        if (hud == null) {
            return;
        }
        if (!subtitlesEnabled || !prepared || subtitleCues.isEmpty()
                || currentId == null || !currentId.equals(subtitleId)) {
            hud.subtitleView.setVisibility(View.GONE);
            return;
        }
        int position = video.getCurrentPosition();
        String text = "";
        for (SubtitleParser.Cue cue : subtitleCues) {
            if (position >= cue.start && position <= cue.end) {
                text = cue.text;
                break;
            }
        }
        if (text.isEmpty()) {
            hud.subtitleView.setVisibility(View.GONE);
        } else {
            hud.subtitleView.setText(text);
            hud.subtitleView.setVisibility(View.VISIBLE);
        }
    }

    private void toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled;
        prefs.edit().putBoolean(SUBTITLES_ENABLED, subtitlesEnabled).apply();
        updateSubtitle();
        hud.showBadge(getString(subtitlesEnabled
            ? R.string.subtitles_on : R.string.subtitles_off));
    }

    private void toggleMute() {
        mutePlayback = !mutePlayback;
        prefs.edit().putBoolean(MUTE_PLAYBACK, mutePlayback).apply();
        if (video != null) {
            video.setVolume(mutePlayback ? 0f : 1f);
        }
        hud.showBadge(getString(mutePlayback ? R.string.mute_on : R.string.mute_off));
    }

    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "FamilyTvPlayer");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                handler.post(PlayerActivity.this::mediaPlay);
            }

            @Override
            public void onPause() {
                handler.post(PlayerActivity.this::mediaPause);
            }

            @Override
            public void onSkipToNext() {
                handler.post(PlayerActivity.this::playNextWithoutSkipFeedback);
            }

            @Override
            public void onSkipToPrevious() {
                handler.post(PlayerActivity.this::openEpisodeOrQueueSwitcher);
            }

            @Override
            public void onSeekTo(long position) {
                handler.post(() -> seekToPosition((int) position));
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
                KeyEvent event = mediaButtonEvent == null ? null
                    : mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0
                        && (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                            || event.getKeyCode() == KeyEvent.KEYCODE_HEADSETHOOK)) {
                    handler.post(PlayerActivity.this::togglePlayback);
                    return true;
                }
                return super.onMediaButtonEvent(mediaButtonEvent);
            }
        });
    }

    private void mediaPlay() {
        if (watchPolicy.isPlaybackBlocked() || home != null) {
            return;
        }
        wantsPlayback = true;
        if (prepared) {
            applyPlaybackState();
        } else if (!downloading) {
            retryCurrent();
        }
    }

    private void mediaPause() {
        wantsPlayback = false;
        watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
        applyPlaybackState();
        fillCache();
    }

    private void seekToPosition(int position) {
        if (!prepared) {
            return;
        }
        int duration = video.getDuration();
        int target = duration > 0 ? Math.max(0, Math.min(duration - 1, position))
            : Math.max(0, position);
        pendingSeek = target;
        pendingSeekAt = SystemClock.elapsedRealtime();
        video.seekTo(target);
        hud.showBadge(formatTime(target));
        showOverlay();
    }

    private void updateMediaSession() {
        if (mediaSession == null) {
            return;
        }
        ServerApi.PlaylistItem item = currentItem();
        long duration = prepared ? video.getDuration()
            : item != null ? item.duration * 1000L : 0;
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE,
                item != null ? item.title : getString(R.string.app_name))
            .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0, duration));
        mediaSession.setMetadata(metadata.build());

        int state;
        if (failed) {
            state = PlaybackState.STATE_ERROR;
        } else if (!prepared) {
            state = PlaybackState.STATE_BUFFERING;
        } else if (wantsPlayback) {
            state = PlaybackState.STATE_PLAYING;
        } else {
            state = PlaybackState.STATE_PAUSED;
        }
        long actions = PlaybackState.ACTION_PLAY
            | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_SEEK_TO
            | PlaybackState.ACTION_SKIP_TO_NEXT
            | PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
            .setActions(actions)
            .setState(state, prepared ? video.getCurrentPosition() : 0,
                prepared && wantsPlayback ? playbackSpeed : 0f)
            .build());
    }

    private void startEvents() {
        eventsRunning = true;
        final int generation = ++eventGeneration;
        final ServerApi currentApi = api;
        eventWorker.execute(() -> {
            while (eventsRunning && generation == eventGeneration && currentApi == api) {
                try {
                    eventsConnected = true;
                    currentApi.listenEvents(new ServerApi.EventListener() {
                        @Override
                        public void onPlaylist() {
                            handler.post(() -> {
                                if (foreground && generation == eventGeneration) {
                                    refreshPlaylist();
                                }
                            });
                        }

                        @Override
                        public void onStatus() {
                        }

                        @Override
                        public void onCommand(String action, String id, long value,
                                String targetDeviceId) {
                            handler.post(() -> {
                                if (foreground && generation == eventGeneration) {
                                    handleCommand(action, id, value, targetDeviceId);
                                }
                            });
                        }
                    }, () -> eventsRunning && generation == eventGeneration && currentApi == api);
                } catch (IOException error) {
                    eventsConnected = false;
                    if (eventsRunning && generation == eventGeneration) {
                        Log.w(TAG, "Event stream disconnected: " + error.getMessage());
                    }
                }
                eventsConnected = false;
                if (!eventsRunning || generation != eventGeneration) {
                    return;
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    private void buildPlayerUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(7, 15, 18));

        video = new VideoPlayerView(this);
        video.setFocusable(false);
        video.configureNetwork(api.base(), api.deviceId(), api.deviceKey);
        video.setPlaybackSpeed(playbackSpeed);
        video.setVolume(mutePlayback ? 0f : 1f);
        root.addView(video, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER));

        hud = new PlayerOverlayController(this, root, handler, SEEK_STEP_MS,
            new PlayerOverlayController.Callbacks() {
                @Override public void onBackToHome() { openKidsHome(); }
                @Override public void onSeekRelative(int deltaMs) { seekBy(deltaMs); }
                @Override public void onSeekTo(int positionMs) { seekToPosition(positionMs); }
                @Override public void onTogglePlayPause() { togglePlayback(); }
                @Override public void onOpenSwitcher() { openEpisodeOrQueueSwitcher(); }
                @Override public void onPlayNextEpisode() { playNextWithoutSkipFeedback(); }
                @Override public void onMarkNotInterested() { markCurrentNotInterested(); }
                @Override public void onOpenMenu() { openMenu(); }
                @Override public int getVideoDuration() { return video.getDuration(); }
                @Override public boolean isVideoPrepared() { return prepared; }
                @Override public boolean isActivelyPlaying() { return prepared && wantsPlayback; }
                @Override public String formatTime(int ms) { return PlayerActivity.this.formatTime(ms); }
            });

        homeLayer = new FrameLayout(this);
        root.addView(homeLayer, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        parentPinManager.attachOverlay(this, root, homeLayer, handler);
        root.setOnClickListener(view -> togglePlayback());
        setContentView(root);
    }

    private void setupVideoListeners() {
        video.setOnPreparedListener(() -> {
            if (currentId == null) {
                return;
            }
            prepared = true;
            buffering = false;
            failed = false;
            pendingSeek = -1;
            hud.hideLoadingBackdrop();
            hud.hideCenter();
            if (mediaSession != null) {
                mediaSession.setActive(true);
            }
            ServerApi.PlaylistItem item = currentItem();
            if (item != null && item.position > RESUME_MIN_POSITION_MS) {
                int duration = video.getDuration();
                if (duration <= 0 || item.position < duration - RESUME_MIN_POSITION_MS) {
                    hud.showBadge(getString(R.string.resume_badge, formatTime((int) item.position)));
                }
            }
            applyPlaybackState();
            reportTvState(true);
            if (localPlayback) {
                fillCache();
            }
        });

        video.setOnBufferingListener(new VideoPlayerView.OnBufferingListener() {
            @Override
            public void onBufferingStateChanged(boolean isBuffering, int bufferedPercent) {
                if (currentId == null) return;
                buffering = isBuffering;
                if (!localPlayback && hud.progress.getMax() > 0 && bufferedPercent >= 0) {
                    hud.progress.setSecondaryProgress(
                        (int) ((long) hud.progress.getMax() * bufferedPercent / 100L));
                }
                if (isBuffering) {
                    String label = (prepared ? "正在缓冲" : "正在流式缓冲首帧")
                        + (bufferedPercent > 0 && bufferedPercent < 100 ? " · " + bufferedPercent + "%" : "…");
                    hud.showCenter(label, true);
                } else if (prepared) {
                    hud.hideLoadingBackdrop();
                    hud.hideCenter();
                }
                renderOverlay();
            }

            @Override
            public void onRenderedFirstFrame() {
                if (currentId == null) return;
                buffering = false;
                hud.hideLoadingBackdrop();
                hud.hideCenter();
            }
        });

        video.setOnPlaybackStateSyncListener(() -> {
            if (!wantsPlayback) return;
            wantsPlayback = false;
            watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
            handler.removeCallbacks(updateProgress);
            if (prepared) {
                reportProgress(true);
            }
            hud.showBadge(getString(R.string.badge_paused));
            renderOverlay();
            showOverlay();
        });

        video.setOnCompletionListener(() -> {
            if (failed || currentId == null) {
                return;
            }
            String completed = currentId;
            int finalDuration = video.getDuration();
            prepared = false;
            pendingSeek = -1;
            handler.removeCallbacks(updateProgress);
            watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
            updateMediaSession();

            ServerApi.PlaylistItem item = findItem(completed);
            if (item != null) {
                item.position = 0;
                item.played = true;
                item.completedAt = System.currentTimeMillis();
                cache.sync(playlist);
            }
            reportCompletion(completed, finalDuration);
            reportPosition(completed, 0);
            refreshPlaylist();

            currentId = null;
            wantsPlayback = false;
            cache.pin(null);
            hud.hideOverlay();
            final int completionGen = ++playGeneration;
            handlePostWatchFlow(completed, item, completionGen);
        });

        video.setOnErrorListener((errorCode, errorName) -> {
            if (currentId == null) {
                return true;
            }
            prepared = false;
            failed = true;
            handler.removeCallbacks(updateProgress);
            watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
            updateMediaSession();
            Log.e(TAG, "Playback error " + errorCode + " (" + errorName + ") for " + currentId);
            if (directPlayback) {
                fallbackToServer();
                return true;
            }
            if (localPlayback) {
                cache.remove(currentId);
                fallbackToServer();
                return true;
            }
            hud.showCenter(getString(R.string.play_error, errorCode, 0), false);
            hud.hideLoadingBackdrop();
            showOverlay();
            return true;
        });
    }

    private void togglePlayback() {
        if (downloading || isDialogShowing() || parentPinManager.isShowing()
                || watchPolicy.isEyeBreakActive()
                || SystemClock.uptimeMillis() < suppressPlaybackKeysUntil) {
            return;
        }
        if (watchPolicy.isScheduleBlocked()) {
            if ("pairing".equals(watchPolicy.scheduleBlockReason())) {
                refreshPlaylist();
            } else {
                extendSchedule();
            }
            return;
        }
        if (failed) {
            retryCurrent();
            return;
        }
        if (!prepared) {
            showOverlay();
            return;
        }
        wantsPlayback = !wantsPlayback;
        if (!wantsPlayback) {
            watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
            reportProgress(true);
        } else {
            watchPolicy.onPlaybackResumed(SystemClock.elapsedRealtime());
        }
        applyPlaybackState();
        hud.showBadge(getString(wantsPlayback ? R.string.badge_resumed : R.string.badge_paused));
    }

    private void retryCurrent() {
        prepareFailures = 0;
        if (currentId == null) {
            openKidsHome();
            return;
        }
        prepareFailedIds.remove(currentId);
        int index = indexOf(currentId);
        if (index >= 0) {
            play(index);
        } else {
            openKidsHome();
        }
    }

    private void applyPlaybackState() {
        if (watchPolicy.isPlaybackBlocked() || home != null) {
            wantsPlayback = false;
        }
        handler.removeCallbacks(updateProgress);
        if (prepared && foreground) {
            if (wantsPlayback) {
                parentPinManager.clearSession();
                watchPolicy.onPlaybackResumed(SystemClock.elapsedRealtime());
                video.start();
                handler.post(updateProgress);
            } else {
                watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
                video.pause();
            }
        }
        updateMediaSession();
        showOverlay();
    }

    private void seekBy(int step) {
        if (!prepared) {
            showOverlay();
            return;
        }
        int duration = video.getDuration();
        if (duration <= 0) {
            return;
        }
        int end = Math.max(0, duration - 1);
        long now = SystemClock.elapsedRealtime();
        int base = pendingSeek >= 0 && now - pendingSeekAt < 800
            ? pendingSeek : video.getCurrentPosition();
        int destination = Math.min(end, Math.max(0, base + step));
        pendingSeek = destination;
        pendingSeekAt = now;
        video.seekTo(destination);
        if (destination == 0 && base == 0 && step < 0) {
            hud.showBadge(getString(R.string.seek_start));
        } else if (destination == end && base >= end && step > 0) {
            hud.showBadge(getString(R.string.seek_end));
        } else {
            String direction = step < 0
                ? getString(R.string.seek_back, Math.abs(step) / 1000)
                : getString(R.string.seek_forward, step / 1000);
            hud.showBadge(direction + "  " + formatTime(destination) + " / " + formatTime(duration));
        }
        showOverlay();
    }

    private void openEpisodeOrQueueSwitcher() {
        ServerApi.PlaylistItem item = currentItem();
        if (item != null && !item.seriesKey.isEmpty()) {
            browseItems(item.seriesKey, "series");
        } else {
            openQueue();
        }
    }

    private void playNextWithoutSkipFeedback() {
        ServerApi.PlaylistItem cur = currentItem();
        String nextId = pickAutoNextId(cur);
        if (nextId != null) {
            int idx = indexOf(nextId);
            if (idx >= 0) {
                play(idx);
                return;
            }
        }
        openKidsHome();
    }

    private void markCurrentNotInterested() {
        final String id = currentId;
        if (id == null) {
            openKidsHome();
            return;
        }
        ServerApi.PlaylistItem item = findItem(id);
        if (item != null) {
            item.feedback = "skip";
            cache.sync(playlist);
        }
        reportSkip(id);
        final ServerApi service = api;
        if (service != null) {
            uiApiExecutor.execute(() -> {
                try {
                    service.feedback(id, "skip");
                    handler.post(this::refreshPlaylist);
                } catch (IOException ignored) {
                }
            });
        }
        Toast.makeText(this, "已标记为不感兴趣", Toast.LENGTH_SHORT).show();
        playNextWithoutSkipFeedback();
    }

    private int nextPlayableIndex(int start) {
        for (int index = start; index < playlist.size(); index++) {
            ServerApi.PlaylistItem item = playlist.get(index);
            if (!item.played && !item.skipped && !prepareFailedIds.contains(item.id)) {
                return index;
            }
        }
        return -1;
    }

    private void reportSkip(String id) {
        if (id == null || api == null) {
            return;
        }
        final ServerApi currentApi = api;
        telemetryExecutor.execute(() -> {
            try {
                currentApi.playbackEvent(id, "skip");
            } catch (IOException error) {
                Log.w(TAG, "Skip event failed: " + error.getMessage());
            }
        });
    }

    private void reportCompletion(String id, int duration) {
        if (id == null || api == null) {
            return;
        }
        final ServerApi currentApi = api;
        telemetryExecutor.execute(() -> {
            try {
                currentApi.playbackEvent(id, "complete");
            } catch (IOException error) {
                Log.w(TAG, "Completion event failed: " + error.getMessage());
                if (duration > 1000) {
                    try {
                        currentApi.reportProgress(id, duration - 1000, duration, 0);
                    } catch (IOException ignored) {
                    }
                }
            }
        });
    }

    private void handleCommand(String action, String id, long value, String targetDeviceId) {
        if (action == null) {
            return;
        }
        if (targetDeviceId != null && !targetDeviceId.isEmpty()
                && !targetDeviceId.equals(identityStore.deviceId())) {
            return;
        }
        switch (action) {
            case "toggle":
                if (!watchPolicy.isPlaybackBlocked()) {
                    togglePlayback();
                }
                break;
            case "play":
                if (!watchPolicy.isPlaybackBlocked()) {
                    mediaPlay();
                }
                break;
            case "pause":
                mediaPause();
                break;
            case "next":
                if (!watchPolicy.isPlaybackBlocked()) {
                    playNextWithoutSkipFeedback();
                }
                break;
            case "previous":
                if (!watchPolicy.isPlaybackBlocked()) {
                    openKidsHome();
                }
                break;
            case "seek":
                seekBy((int) Math.max(-600000, Math.min(600000, value)));
                break;
            case "seekTo":
                seekToPosition((int) Math.max(0, value));
                break;
            case "volumeUp":
                changeVolume(1);
                break;
            case "volumeDown":
                changeVolume(-1);
                break;
            case "playItem":
                if (!watchPolicy.isPlaybackBlocked()) {
                    playItem(id);
                }
                break;
            case "setSleepTimer":
                setSleepTimer((int) Math.max(0, Math.min(180, value)));
                break;
            default:
                break;
        }
    }

    private void playItem(String id) {
        if (watchPolicy.isPlaybackBlocked()) return;
        prepareFailures = 0;
        prepareFailedIds.remove(id);
        int index = indexOf(id);
        if (index >= 0) {
            play(index);
        }
    }

    private void changeVolume(int direction) {
        if (audioManager == null) {
            return;
        }
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
            direction > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
        int current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        hud.showBadge(getString(R.string.volume_badge, current, max));
        showOverlay();
    }

    private void openSpeedDialog() {
        final float[] speeds = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
        String[] labels = new String[speeds.length];
        int checked = 2;
        for (int i = 0; i < speeds.length; i++) {
            labels[i] = String.format(Locale.US, "%.2fx", speeds[i]);
            if (Math.abs(speeds[i] - playbackSpeed) < 0.01f) {
                checked = i;
            }
        }
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.playback_speed)
            .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                setPlaybackSpeed(speeds[which]);
                dialog.dismiss();
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void setPlaybackSpeed(float speed) {
        playbackSpeed = speed;
        prefs.edit().putFloat(PLAYBACK_SPEED, speed).apply();
        if (!video.setPlaybackSpeed(speed)) {
            toast(R.string.speed_unsupported);
            return;
        }
        hud.showBadge(getString(R.string.speed_badge, speed));
        showOverlay();
    }

    private void openLoopDialog() {
        String now = prepared ? formatTime(video.getCurrentPosition()) : "00:00";
        String[] labels = {
            getString(R.string.ab_set_a, now),
            getString(R.string.ab_set_b, now),
            getString(R.string.ab_clear)
        };
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.ab_loop)
            .setItems(labels, (dialog, which) -> {
                if (which == 0) {
                    setLoopA();
                } else if (which == 1) {
                    setLoopB();
                } else {
                    clearLoop(true);
                }
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void setLoopA() {
        if (!prepared) {
            return;
        }
        loopA = video.getCurrentPosition();
        if (loopB >= 0 && loopB <= loopA) {
            loopB = -1;
        }
        hud.showBadge(getString(R.string.ab_a_set, formatTime(loopA)));
        showOverlay();
    }

    private void setLoopB() {
        if (!prepared) {
            return;
        }
        int position = video.getCurrentPosition();
        if (loopA < 0) {
            toast(R.string.ab_need_a);
            return;
        }
        if (position <= loopA) {
            toast(R.string.ab_invalid);
            return;
        }
        loopB = position;
        hud.showBadge(getString(R.string.ab_b_set, formatTime(loopB)));
        showOverlay();
    }

    private void clearLoop(boolean announce) {
        loopA = -1;
        loopB = -1;
        if (announce) {
            hud.showBadge(getString(R.string.ab_cleared));
            showOverlay();
        }
    }

    private void checkLoop() {
        if (loopA < 0 || loopB <= loopA || !prepared) {
            return;
        }
        int position = video.getCurrentPosition();
        if (position < loopB) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastLoopSeekAt < 500) {
            return;
        }
        lastLoopSeekAt = now;
        video.seekTo(loopA);
        pendingSeek = loopA;
        pendingSeekAt = now;
        hud.showBadge(getString(R.string.ab_looping, formatTime(loopA), formatTime(loopB)));
    }

    private void fallbackToServer() {
        directPlayback = false;
        final int generation = playGeneration;
        handler.post(() -> {
            if (foreground && generation == playGeneration && currentId != null && home == null) {
                play(indexOf(currentId), false);
            }
        });
    }

    private void play(int index) {
        play(index, true);
    }

    private void play(int index, boolean allowDirect) {
        if (serverError && enforceOfflineScheduleIfNeeded()) {
            return;
        }
        if (watchPolicy.isPlaybackBlocked()) {
            return;
        }
        if (index < 0 || index >= playlist.size()) {
            return;
        }
        parentPinManager.clearSession();
        ServerApi.PlaylistItem item = playlist.get(index);
        closeHome();
        focusedId = item.id;
        if (item.id.equals(currentId) && prepared) {
            wantsPlayback = true;
            applyPlaybackState();
            return;
        }

        reportProgress(true);
        currentId = item.id;
        lastPlayedId = item.id;
        lastPlayedAddedAt = item.addedAt;
        clearLoop(false);
        pendingSeek = -1;
        cache.pin(item.id);
        cancelCurrentWork();
        final ServerApi.PrepareCall call = new ServerApi.PrepareCall();
        prepareCall = call;
        prepared = false;
        failed = false;
        serverError = false;
        wantsPlayback = true;
        downloading = true;
        localPlayback = false;
        final int generation = ++playGeneration;
        loadSubtitles(item.id, generation);
        final ServerApi currentApi = api;
        directPlayback = false;
        final VideoCache currentCache = cache;

        long initialResumePos = computeInitialResumePosition(item);
        File localHit = allowDirect && currentCache != null ? currentCache.find(item.id) : null;
        if (localHit != null && localHit.isFile()) {
            downloading = false;
            prepareFailures = 0;
            directPlayback = false;
            Log.i(TAG, "Instant local playback for cached video " + item.id);
            hud.showBadge("本地秒播");
            startVideo(Uri.fromFile(localHit), initialResumePos);
            return;
        }

        // Immediately preempt any in-flight background idle prepare()/download so foreground gets full priority!
        if (idleCacheManager != null) {
            idleCacheManager.preempt();
        }

        hud.loadingBackdrop.setVisibility(View.VISIBLE);
        loadCover(hud.loadingBackdrop, item);
        hud.showCenter("正在连接视频流…", true);
        renderOverlay();
        showOverlay();

        prepareWorker.execute(() -> {
            if (generation != playGeneration || call.isCancelled()) {
                return;
            }
            String address = null;
            String failure = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (call.isCancelled() || generation != playGeneration) {
                    return;
                }
                try {
                    address = currentApi.prepare(item.id, call, allowDirect);
                    break;
                } catch (ServerApi.ApiException error) {
                    failure = error.getMessage();
                    Log.w(TAG, "Prepare failed for " + item.id
                        + " (HTTP " + error.status + "): " + failure);
                    if (error.status >= 400 && error.status < 500) {
                        break;
                    }
                } catch (IOException error) {
                    failure = error.getMessage();
                    Log.w(TAG, "Prepare failed for " + item.id + ": " + failure);
                }
                if (call.isCancelled() || generation != playGeneration) {
                    return;
                }
                SystemClock.sleep(PREPARE_RETRY_DELAY_MS);
            }
            final String mediaAddress = address;
            final String failureMessage = failure;
            handler.post(() -> {
                if (generation != playGeneration) {
                    return;
                }
                if (prepareCall == call) {
                    prepareCall = null;
                }
                downloading = false;
                if (!foreground) {
                    return;
                }
                if (mediaAddress != null) {
                    prepareFailures = 0;
                    directPlayback = mediaAddress.startsWith("https://")
                        && !mediaAddress.equals(currentApi.videoUrl(item.id));
                    if (mediaAddress.startsWith("file://")) {
                        hud.showBadge("本地秒播");
                    }
                    startVideo(Uri.parse(mediaAddress), computeInitialResumePosition(item));
                } else {
                    handlePrepareFailure(item, failureMessage);
                }
            });
        });
    }

    private static long computeInitialResumePosition(ServerApi.PlaylistItem item) {
        if (item == null || item.position <= RESUME_MIN_POSITION_MS) {
            return 0L;
        }
        long durationMs = item.duration > 0 ? item.duration * 1000L : 0L;
        if (durationMs > 0 && item.position >= durationMs - RESUME_MIN_POSITION_MS) {
            return 0L;
        }
        return item.position;
    }

    private void handlePrepareFailure(ServerApi.PlaylistItem item, String message) {
        prepareFailures++;
        if (prepareFailures < MAX_PREPARE_FAILURES) {
            failed = false;
            hud.showBadge(getString(R.string.prepare_retry_next));
            prepareFailedIds.add(item.id);
            final String failedId = item.id;
            handler.postDelayed(() -> {
                if (foreground && failedId.equals(currentId)) {
                    openKidsHome();
                }
            }, 600);
            return;
        }
        failed = true;
        hud.showCenter(getString(R.string.download_failed_limit, MAX_PREPARE_FAILURES), false);
        renderOverlay();
    }

    private void startVideo(Uri uri, long startPositionMs) {
        prepared = false;
        buffering = false;
        localPlayback = "file".equals(uri.getScheme());
        if (localPlayback) {
            hud.hideLoadingBackdrop();
            hud.hideCenter();
        } else {
            hud.showCenter("正在流式缓冲首帧…", true);
            showOverlay();
        }
        hud.progress.setSecondaryProgress(localPlayback ? hud.progress.getMax() : 0);
        try {
            video.configureNetwork(api.base(), api.deviceId(), api.deviceKey);
            video.setPlaybackSpeed(playbackSpeed);
            video.setVolume(mutePlayback ? 0f : 1f);
            boolean autoStart = wantsPlayback && !watchPolicy.isPlaybackBlocked() && home == null;
            video.setVideoURI(uri, startPositionMs, autoStart);
            renderOverlay();
        } catch (RuntimeException error) {
            failed = true;
            if (directPlayback) {
                fallbackToServer();
                return;
            }
            Log.e(TAG, "Could not open media for " + currentId, error);
            hud.hideLoadingBackdrop();
            hud.showCenter(getString(R.string.failed), false);
            renderOverlay();
        }
    }

    private void cancelAutoNext() {
        if (pendingAutoNext != null) {
            handler.removeCallbacks(pendingAutoNext);
            pendingAutoNext = null;
        }
    }

    private void cancelCurrentWork() {
        cancelAutoNext();
        downloading = false;
        if (prepareCall != null) {
            prepareCall.cancel();
            prepareCall = null;
        }
    }

    private boolean enforceOfflineScheduleIfNeeded() {
        WatchPolicyController.ScheduleDecision decision =
            watchPolicy.evaluateOfflineSchedule(System.currentTimeMillis());
        if (decision.blocked) {
            applyScheduleBlockUi();
            return true;
        }
        return false;
    }

    private void applyScheduleBlockUi() {
        closeHome();
        homePending = true;
        wantsPlayback = false;
        if (prepared) {
            reportProgress(true, true);
        }
        hud.hideOverlay();
        cancelCurrentWork();
        prepared = false;
        video.stopPlayback();
        currentId = null;
        handler.removeCallbacks(updateProgress);
        handler.removeCallbacks(scheduleRecheck);
        handler.postDelayed(scheduleRecheck, 10000);
        hud.showCenter(scheduleMessage(), false);
        renderOverlay();
        reportTvState(true);
    }

    private void syncPlaybackSwitchesFromServer(ServerApi.PlaylistData data, boolean forceSync) {
        if (data == null || prefs == null) return;
        SharedPreferences.Editor editor = null;
        if (data.serverAutoPlayNext != null && (forceSync || !prefs.contains(AUTO_PLAY_NEXT))) {
            editor = prefs.edit();
            editor.putBoolean(AUTO_PLAY_NEXT, data.serverAutoPlayNext);
        }
        if (data.serverPostWatchQuiz != null && (forceSync || !prefs.contains(POST_WATCH_QUIZ))) {
            if (editor == null) editor = prefs.edit();
            editor.putBoolean(POST_WATCH_QUIZ, data.serverPostWatchQuiz);
        }
        if (editor != null) {
            editor.apply();
        }
    }

    private void refreshPlaylist() {
        if (refreshing) {
            refreshAgain = true;
            return;
        }
        refreshing = true;
        final int request = ++refreshGeneration;
        if (currentId == null && !downloading && home == null && !watchPolicy.isScheduleBlocked()) {
            hud.showCenter(getString(R.string.connecting), true);
        }
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        final String currentEtag = playlistEtag;
        uiApiExecutor.execute(() -> {
            ServerApi.PlaylistSyncResult sync;
            try {
                sync = currentApi.syncPlaylist(currentEtag);
            } catch (IOException error) {
                handler.post(() -> {
                    if (request != refreshGeneration) {
                        return;
                    }
                    refreshing = false;
                    if (refreshAgain) {
                        refreshAgain = false;
                        handler.postDelayed(this::refreshPlaylist, 1000);
                    }
                    if (!foreground || generation != serverGeneration) {
                        return;
                    }
                    serverError = true;
                    if (enforceOfflineScheduleIfNeeded()) {
                        return;
                    }
                    renderOverlay();
                    if (currentId == null && playlist.isEmpty()) {
                        hud.showCenter(getString(R.string.server_unreachable), false);
                    } else if (currentId == null && home == null) {
                        hud.hideCenter();
                        openKidsHome();
                    }
                });
                return;
            }
            // NEVER overwrite LocalLibraryStore snapshot with empty items when blocked == true!
            if (!sync.notModified && sync.rawJson != null && sync.data != null
                    && !sync.data.blocked && localLibraryStore != null) {
                cacheControlExecutor.execute(() -> localLibraryStore.save(sync.rawJson, sync.etag));
            }
            final ServerApi.PlaylistSyncResult result = sync;
            handler.post(() -> {
                if (request != refreshGeneration) {
                    return;
                }
                refreshing = false;
                boolean stale = generation != serverGeneration;
                if (refreshAgain) {
                    refreshAgain = false;
                    handler.postDelayed(this::refreshPlaylist, 1000);
                }
                if (!foreground || stale) {
                    return;
                }
                serverError = false;
                livePlaylistLoaded = true;
                if (result.notModified) {
                    fillCache();
                    return;
                }
                ServerApi.PlaylistData data = result.data;
                currentBatchId = data.batchId == null ? "" : data.batchId;
                syncPlaybackSwitchesFromServer(data, true);
                watchPolicy.applyServerPlaylistPolicy(data);

                if (watchPolicy.isScheduleBlocked()) {
                    // Reset ETag so the next unblocked sync fetches the full playlist instead of 304!
                    playlistEtag = "";
                    applyScheduleBlockUi();
                    return;
                }

                playlistEtag = result.etag;
                handler.removeCallbacks(scheduleRecheck);
                playlist.clear();
                playlist.addAll(data.items);
                emptyLibrary = data.emptyLibrary;
                cache.sync(playlist);
                cacheControlExecutor.execute(cache::removeIncomplete);
                fillCache();

                refreshTodayCounterRollover();
                todayWatchMs = Math.max(todayWatchMs, data.todayWatchMs + pendingWatchMs);

                if (data.scheduleAdvisory && !scheduleAdvisoryShown) {
                    scheduleAdvisoryShown = true;
                    hud.showBadge(getString(R.string.schedule_advisory));
                }
                boolean currentGone = currentId != null && indexOf(currentId) < 0;
                if (currentGone) {
                    cancelCurrentWork();
                    prepared = false;
                    video.stopPlayback();
                    currentId = null;
                    openKidsHome();
                } else if (home != null) {
                    if (!homeSnapshot.equals(homeSignature())) {
                        openKidsHome();
                    }
                } else if (currentId == null && !downloading) {
                    homePending = false;
                    hud.hideCenter();
                    openKidsHome();
                } else {
                    renderOverlay();
                }
            });
        });
    }

    private void showWaiting() {
        if (watchPolicy.isScheduleBlocked()) {
            hud.showCenter(scheduleMessage(), false);
            return;
        }
        prepared = false;
        failed = false;
        currentId = null;
        video.stopPlayback();
        renderOverlay();
        reportTvState(true);
        requestRecommendation("empty", false);
        if (!recommendInFlight) {
            hud.showCenter(getString(R.string.waiting), false);
        }
    }

    private CharSequence scheduleMessage() {
        String reason = watchPolicy.scheduleBlockReason();
        if ("pairing".equals(reason)) {
            return "等待家长配对   " + DeviceIdentityStore.pairingCode(api.deviceKey);
        }
        String base;
        if ("bedtime".equals(reason)) {
            base = getString(R.string.schedule_bedtime);
        } else {
            long nextAt = watchPolicy.scheduleNextAllowedAt();
            String next = nextAt > 0
                ? DateFormat.format("HH:mm", nextAt).toString()
                : "";
            base = getString(R.string.schedule_blocked, next);
        }
        String hint = "按确认键向家长申请延时";
        SpannableString text = new SpannableString(base + "\n" + hint);
        text.setSpan(new RelativeSizeSpan(0.72f), base.length(), text.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(0xFFAFC2BA), base.length(), text.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private void extendSchedule() {
        if (api == null) {
            return;
        }
        hud.showCenter(getString(R.string.schedule_unlocking), true);
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        uiApiExecutor.execute(() -> {
            boolean unlocked = false;
            try {
                unlocked = currentApi.requestTime();
            } catch (IOException error) {
                unlocked = false;
            }
            final boolean result = unlocked;
            handler.post(() -> {
                if (!foreground || generation != serverGeneration) {
                    return;
                }
                if (!result) {
                    hud.showCenter(scheduleMessage(), false);
                    toast(R.string.schedule_unlock_failed);
                    return;
                }
                homePending = true;
                toast("已发送给家长");
                refreshPlaylist();
            });
        });
    }

    private void requestRecommendation(String reason, boolean force) {
        if (watchPolicy.isScheduleBlocked()) {
            hud.showCenter(scheduleMessage(), false);
            return;
        }
        if (recommendInFlight) {
            if (force) {
                toast(R.string.recommend_busy);
            }
            return;
        }
        if (api == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && lastRecommendAt > 0
                && now - lastRecommendAt < RECOMMEND_COOLDOWN_MS) {
            hud.showCenter(getString(R.string.waiting), false);
            return;
        }
        lastRecommendAt = now;
        recommendInFlight = true;
        hud.showCenter(getString(R.string.recommend_loading), true);
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        recommendWorker.execute(() -> {
            ServerApi.RecommendResult outcome = null;
            try {
                outcome = currentApi.recommend(reason, force);
            } catch (IOException error) {
                Log.w(TAG, "Recommendation failed: " + error.getMessage());
            }
            final ServerApi.RecommendResult result = outcome;
            handler.post(() -> {
                recommendInFlight = false;
                hud.hideCenter();
                if (!foreground || generation != serverGeneration) {
                    return;
                }
                if (result != null && result.added > 0) {
                    hud.showBadge(getString(R.string.recommend_added, result.added));
                    refreshPlaylist();
                    return;
                }
                if (result != null && "disabled".equals(result.reason)) {
                    hud.showCenter(getString(R.string.recommend_disabled), false);
                    return;
                }
                if (playlist.isEmpty()) {
                    hud.showCenter(getString(R.string.waiting), false);
                    scheduleRecommendRetry();
                } else {
                    hud.showBadge(getString(R.string.recommend_none));
                }
            });
        });
    }

    private void scheduleRecommendRetry() {
        handler.removeCallbacks(recommendRetry);
        handler.postDelayed(recommendRetry, RECOMMEND_COOLDOWN_MS);
    }

    private void retryRecommendation() {
        if (!foreground || !playlist.isEmpty() || currentId != null) {
            return;
        }
        requestRecommendation("retry", false);
    }

    private void showOverlay() {
        refreshProgress();
        renderOverlay();
        hud.showPassive();
    }

    private void refreshProgress() {
        ServerApi.PlaylistItem item = currentItem();
        int duration = prepared ? video.getDuration()
            : item != null ? item.duration * 1000 : 0;
        if (!hud.isUserSeeking()) {
            hud.progress.setMax(Math.max(1, duration));
            hud.progress.setProgress(prepared ? Math.max(0, video.getCurrentPosition()) : 0);
            if (!localPlayback && prepared) {
                int bufferedPct = video.getBufferedPercentage();
                hud.progress.setSecondaryProgress(
                    (int) ((long) hud.progress.getMax() * bufferedPct / 100L));
            }
        }
    }

    private void reportProgress(boolean force) {
        reportProgress(force, false);
    }

    private void reportProgress(boolean force, boolean limitStop) {
        if (!prepared || currentId == null || video == null) {
            return;
        }
        int position = video.getCurrentPosition();
        if (position < 0) {
            return;
        }
        ServerApi.PlaylistItem item = currentItem();
        if (item != null) {
            item.position = position;
        }
        long now = SystemClock.elapsedRealtime();
        boolean activelyPlaying = wantsPlayback && foreground && video.isPlaying() && !buffering;
        WatchPolicyController.TickResult tick = watchPolicy.onPlaybackTick(now, position, activelyPlaying);
        if (tick.addedWatchMs > 0) {
            refreshTodayCounterRollover();
            pendingWatchMs = Math.min(60000L, pendingWatchMs + tick.addedWatchMs);
            todayWatchMs += tick.addedWatchMs;
        }
        if (tick.triggerEyeBreak) {
            triggerEyeBreak();
        }
        if (!force && !prepared) {
            return;
        }
        if (!force && now - lastProgressAt < PROGRESS_INTERVAL_MS) {
            return;
        }
        if (progressInFlight > 0 && !force) {
            return;
        }
        lastProgressAt = now;
        final String id = currentId;
        final int reported = position;
        final long duration = Math.max(0, video.getDuration());
        final long watchMs = Math.min(60000L, pendingWatchMs);
        pendingWatchMs = 0;
        final ServerApi currentApi = api;
        progressInFlight++;
        telemetryExecutor.execute(() -> {
            boolean counted = false;
            String eventId = UUID.randomUUID().toString();
            try {
                try {
                    currentApi.reportProgress(id, reported, duration, watchMs, limitStop, eventId);
                } catch (IOException retry) {
                    currentApi.reportProgress(id, reported, duration, watchMs, limitStop, eventId);
                }
                counted = true;
            } catch (IOException error) {
                Log.w(TAG, "Progress report failed: " + error.getMessage());
            }
            final boolean success = counted;
            handler.post(() -> {
                progressInFlight--;
                if (!success) {
                    pendingWatchMs = Math.min(60000L, pendingWatchMs + watchMs);
                }
            });
        });
    }

    private void reportPosition(String id, long position) {
        if (id == null || api == null) {
            return;
        }
        final long watchMs = Math.min(60000L, pendingWatchMs);
        pendingWatchMs = 0;
        final ServerApi currentApi = api;
        telemetryExecutor.execute(() -> {
            try {
                currentApi.reportProgress(id, position, 0, watchMs);
            } catch (IOException error) {
                Log.w(TAG, "Progress reset failed: " + error.getMessage());
            }
        });
    }

    private void reportTvState(boolean force) {
        if (api == null) {
            return;
        }
        ServerApi.PlaylistItem item = currentItem();
        String id = currentId == null ? "" : currentId;
        long position = prepared && video != null
            ? Math.max(0, video.getCurrentPosition()) : 0;
        long duration = prepared && video != null && video.getDuration() > 0
            ? video.getDuration() : item != null ? item.duration * 1000L : 0;
        boolean playing = foreground && prepared && wantsPlayback;
        long now = SystemClock.elapsedRealtime();
        if (!force
                && id.equals(lastStateId)
                && Math.abs(position - lastStatePosition) < 1000
                && playing == lastStatePlaying
                && now - lastStateAt < 5000) {
            return;
        }
        if (stateInFlight) {
            statePending = true;
            return;
        }
        lastStateAt = now;
        lastStateId = id;
        lastStatePosition = position;
        lastStatePlaying = playing;
        final String reportedId = id;
        final long reportedPosition = position;
        final long reportedDuration = duration;
        final boolean reportedPlaying = playing;
        final String reportedTitle = item != null ? item.title : "";
        final ServerApi currentApi = api;
        final String reportedDeviceName = deviceName();
        final String reportedDeviceModel = Build.MODEL;
        final String reportedAppVersion = appVersion();
        stateInFlight = true;
        telemetryExecutor.execute(() -> {
            try {
                currentApi.reportTvState(reportedId, reportedPosition,
                    reportedDuration, reportedPlaying, reportedTitle,
                    sleepRemainingSeconds(), reportedDeviceName,
                    reportedDeviceModel, reportedAppVersion);
            } catch (IOException ignored) {
            }
            handler.post(() -> {
                stateInFlight = false;
                if (statePending) {
                    statePending = false;
                    handler.postDelayed(() -> reportTvState(true), 200);
                }
            });
        });
    }

    private void renderOverlay() {
        ServerApi.PlaylistItem item = currentItem();
        if (item != null) {
            hud.title.setText(KidsHome.shortTitle(item.title));
        } else {
            hud.title.setText(R.string.app_name);
            hud.detail.setText("");
        }
        hud.status.setText(statusText());
        if (hud.playPauseBtn != null) {
            hud.playPauseBtn.setText(wantsPlayback ? "暂停" : "播放");
        }
        hud.hint.setText(failed ? R.string.retry
            : serverError ? R.string.server_unreachable : R.string.controls);
        updateMediaSession();
        reportTvState(false);
    }

    private String statusText() {
        String label;
        if (watchPolicy.isScheduleBlocked()) {
            label = getString(R.string.schedule_status);
        } else if (failed) {
            label = getString(R.string.failed);
        } else if (downloading) {
            label = getString(R.string.preparing);
        } else if (!prepared) {
            label = getString(R.string.loading);
        } else {
            label = wantsPlayback
                ? (localPlayback ? "本地秒播" : getString(R.string.playing))
                : getString(R.string.paused);
        }
        if (prepared && video.getDuration() > 0) {
            label += " · " + formatTime(video.getCurrentPosition())
                + " / " + formatTime(video.getDuration());
        }
        if (loopA >= 0 && loopB > loopA) {
            label += " · " + getString(R.string.ab_active,
                formatTime(loopA), formatTime(loopB));
        }
        if (Math.abs(playbackSpeed - 1f) > 0.01f) {
            label += " · " + String.format(Locale.US, "%.2fx", playbackSpeed);
        }
        long sleepRemaining = sleepRemainingSeconds();
        if (sleepRemaining > 0) {
            label += " · " + getString(R.string.sleep_remaining,
                (int) ((sleepRemaining + 59) / 60));
        }
        return label;
    }

    private ServerApi.PlaylistItem currentItem() {
        int index = indexOf(currentId);
        return index >= 0 ? playlist.get(index) : null;
    }

    private ServerApi.PlaylistItem findItem(String id) {
        int index = indexOf(id);
        return index >= 0 ? playlist.get(index) : null;
    }

    private int indexOf(String id) {
        if (id == null) {
            return -1;
        }
        for (int i = 0; i < playlist.size(); i++) {
            if (id.equals(playlist.get(i).id)) {
                return i;
            }
        }
        return -1;
    }

    private void closeHome() {
        if (home == null) return;
        home.remember();
        homeLayer.removeView(home);
        home = null;
    }

    private String homeSignature() {
        StringBuilder key = new StringBuilder()
            .append(todayWatchMs / 60000)
            .append(emptyLibrary);
        for (ServerApi.PlaylistItem item : playlist) {
            key.append('|').append(item.id).append(item.feedback).append(item.position).append(item.title)
                .append(item.topic).append(item.played).append(item.featured).append(item.cover)
                .append(item.channelKey).append(item.seriesKey);
        }
        return key.toString();
    }

    private void openKidsHome() {
        if (serverError && enforceOfflineScheduleIfNeeded()) {
            return;
        }
        if (watchPolicy.isScheduleBlocked()) {
            return;
        }
        parentPinManager.clearSession();
        watchPolicy.onPausedOrIdle(SystemClock.elapsedRealtime());
        cancelAutoNext();
        if (!prepared && currentId != null) {
            ++playGeneration;
            cancelCurrentWork();
            video.stopPlayback();
            currentId = null;
            wantsPlayback = false;
        }
        if (prepared) {
            reportProgress(true);
            if (wantsPlayback) {
                mediaPause();
            }
        }
        View focus = home == null ? null : home.findFocus();
        if (focus != null && focus.getTag() instanceof String) {
            focusedId = (String) focus.getTag();
        }
        closeHome();
        hud.hideLoadingBackdrop();
        hud.hideCenter();
        hud.hideOverlay();

        refreshTodayCounterRollover();
        String time = "今天已看 " + todayWatchMs / 60000 + " 分钟";
        List<ServerApi.PlaylistItem> list = new ArrayList<>(playlist);
        homeSnapshot = homeSignature();
        Collections.sort(list, (a, b) -> Boolean.compare(b.position > 0, a.position > 0));
        boolean modern = prefs.getBoolean("homeV2", true);
        home = new KidsHome(this, list, time, cacheStatusText(), focusedId, homePosition, modern, emptyLibrary,
            new KidsHome.Actions() {
                @Override public void cover(ImageView view, ServerApi.PlaylistItem item) { loadCover(view, item); }
                @Override public boolean cached(String id) { return cache != null && cache.contains(id); }
                @Override public void select(String id) {
                    ServerApi.PlaylistItem item = findItem(id);
                    if (item == null) return;
                    if (item.seriesKey.isEmpty() || (modern && item.position > 0)) {
                        confirmAndPlay(item);
                    } else {
                        browseItems(item.seriesKey, "series");
                    }
                }
                @Override public void channels() { browseChannels(); }
                @Override public void passport() { openPassport(); }
                @Override public void cacheSettings() {
                    parentPinManager.requirePin(PlayerActivity.this::openCacheSettings);
                }
                @Override public void browse(boolean favorites) {
                    if (favorites) browseItems("我的收藏", "like");
                    else browseTopics();
                }
                @Override public void feedback(String id) { rateItem(id, null); }
                @Override public void topic(String name) { browseItems(name, "topic"); }
                @Override public void menu() { openMenu(); }
            });
        home.setClickable(true);
        homeLayer.addView(home, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        reportHomeImpressions(list);
        fillCache();
    }

    private void reportHomeImpressions(List<ServerApi.PlaylistItem> list) {
        final ServerApi currentApi = api;
        if (currentApi == null || list == null || list.isEmpty()) return;
        List<String> visibleIds = new ArrayList<>();
        for (ServerApi.PlaylistItem item : list) {
            if (item.featured && !item.played && item.position == 0) {
                visibleIds.add(item.id);
                if (visibleIds.size() >= 16) break;
            }
        }
        if (visibleIds.isEmpty()) return;
        final String batch = currentBatchId == null ? "" : currentBatchId;
        String key = batch + ":" + visibleIds.size() + ":" + visibleIds.get(0);
        if (key.equals(lastReportedImpressionKey)) return;
        lastReportedImpressionKey = key;
        uiApiExecutor.execute(() -> {
            try {
                currentApi.reportImpressions(visibleIds, batch);
            } catch (IOException ignored) {
            }
        });
    }

    private void confirmAndPlay(ServerApi.PlaylistItem item) {
        if (item == null) return;
        play(indexOf(item.id));
    }

    private void openPassport() {
        final ServerApi currentApi = api;
        if (currentApi == null) return;
        uiApiExecutor.execute(() -> {
            JSONObject data = null;
            try {
                data = currentApi.fetchPassport();
            } catch (IOException ignored) {
            }
            final JSONObject passport = data;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                showTrackedDialog(PassportDialog.build(PlayerActivity.this, passport, null), null);
            });
        });
    }

    private void triggerEyeBreak() {
        runOnUiThread(() -> {
            if (isFinishing() || !prepared || watchPolicy.isEyeBreakActive()) return;
            watchPolicy.setEyeBreakActive(true);
            final boolean wasPlaying = wantsPlayback;
            if (wasPlaying) {
                mediaPause();
            }
            showTrackedDialog(EyeBreakDialog.build(PlayerActivity.this, 90, () -> {
                watchPolicy.setEyeBreakActive(false);
                if (wasPlaying && prepared && !watchPolicy.isScheduleBlocked() && home == null) {
                    mediaPlay();
                }
            }), () -> watchPolicy.setEyeBreakActive(false));
        });
    }

    /**
     * Handles post-watch completion strictly according to the independent switches:
     * {@code POST_WATCH_QUIZ} and {@code AUTO_PLAY_NEXT}.
     */
    private void handlePostWatchFlow(String completedId, ServerApi.PlaylistItem item, int completionGen) {
        final boolean autoNext = prefs == null || prefs.getBoolean(AUTO_PLAY_NEXT, true);
        final boolean postWatchQuiz = prefs == null || prefs.getBoolean(POST_WATCH_QUIZ, true);

        final Runnable proceedAfterQuiz = () -> {
            if (isFinishing() || !foreground || watchPolicy.isScheduleBlocked()
                    || completionGen != playGeneration) {
                return;
            }
            if (autoNext) {
                String nextId = pickAutoNextId(item);
                if (nextId != null) {
                    scheduleAutoNext(nextId, 1000, completionGen);
                    return;
                }
            }
            if (home == null) {
                openKidsHome();
            }
        };

        if (!postWatchQuiz) {
            // Quiz disabled: skip fetching/showing ChallengeDialog completely!
            proceedAfterQuiz.run();
            return;
        }

        final ServerApi currentApi = api;
        if (currentApi == null || completedId == null) {
            proceedAfterQuiz.run();
            return;
        }

        hud.showCenter("正在准备观后小挑战…", true);
        uiApiExecutor.execute(() -> {
            JSONObject challenge = null;
            try {
                challenge = currentApi.fetchChallenge(completedId);
            } catch (IOException ignored) {
            }
            final JSONObject loaded = challenge;
            runOnUiThread(() -> {
                if (isFinishing() || !foreground || watchPolicy.isScheduleBlocked()
                        || completionGen != playGeneration) {
                    return;
                }
                hud.hideCenter();
                if (loaded == null) {
                    proceedAfterQuiz.run();
                    return;
                }
                showTrackedDialog(ChallengeDialog.build(PlayerActivity.this, loaded, autoNext,
                    new ChallengeDialog.Listener() {
                        @Override
                        public void onSubmit(int selectedIndex, ChallengeDialog.ResultCallback cb) {
                            uiApiExecutor.execute(() -> {
                                boolean correct = selectedIndex == loaded.optInt("answerIndex", 0);
                                int stars = 0;
                                String exp = loaded.optString("explanation", "");
                                String tip = loaded.optString("actionTip", "");
                                try {
                                    JSONObject res = currentApi.answerChallenge(completedId, selectedIndex);
                                    correct = res.optBoolean("correct", correct);
                                    stars = res.optInt("starsAwarded", 0);
                                    JSONObject ch = res.optJSONObject("challenge");
                                    if (ch != null) {
                                        exp = ch.optString("explanation", exp);
                                        tip = ch.optString("actionTip", tip);
                                    }
                                } catch (IOException ignored) {
                                }
                                final boolean fCorrect = correct;
                                final int fStars = stars;
                                final String fExp = exp;
                                final String fTip = tip;
                                runOnUiThread(() -> cb.onResult(fCorrect, fStars, fExp, fTip));
                            });
                        }

                        @Override
                        public void onDone() {
                            proceedAfterQuiz.run();
                        }
                    }), null);
            });
        });
    }

    private void scheduleAutoNext(String nextId, long delayMs, int completionGen) {
        cancelAutoNext();
        ServerApi.PlaylistItem nextItem = findItem(nextId);
        if (nextItem == null) {
            openKidsHome();
            return;
        }
        String label = "即将播放下一集 · " + KidsHome.shortTitle(nextItem.title);
        hud.showBadge(label);
        hud.showCenter(label, true);
        pendingAutoNext = () -> {
            pendingAutoNext = null;
            if (!foreground || watchPolicy.isPlaybackBlocked()
                    || completionGen != playGeneration || home != null) {
                return;
            }
            int idx = indexOf(nextId);
            if (idx >= 0) {
                play(idx);
            } else {
                openKidsHome();
            }
        };
        handler.postDelayed(pendingAutoNext, delayMs);
    }

    private String pickAutoNextId(ServerApi.PlaylistItem completed) {
        String episode = nextEpisode(completed);
        if (episode != null && !prepareFailedIds.contains(episode)) return episode;
        String completedId = completed == null ? "" : completed.id;
        String topic = completed == null || completed.topic == null ? "" : completed.topic;
        String cachedOtherTopic = null;
        String sameTopicUnwatched = null;
        String anyUnwatched = null;
        for (ServerApi.PlaylistItem entry : playlist) {
            if (entry.id.equals(completedId) || entry.played || entry.skipped
                    || "skip".equals(entry.feedback) || "hard".equals(entry.feedback)
                    || prepareFailedIds.contains(entry.id)) {
                continue;
            }
            boolean isCached = cache != null && cache.contains(entry.id);
            boolean sameTopic = !topic.isEmpty() && topic.equals(entry.topic);
            if (isCached && sameTopic) return entry.id;
            if (isCached && cachedOtherTopic == null) cachedOtherTopic = entry.id;
            if (sameTopic && sameTopicUnwatched == null) sameTopicUnwatched = entry.id;
            if (anyUnwatched == null) anyUnwatched = entry.id;
        }
        if (cachedOtherTopic != null) return cachedOtherTopic;
        if (sameTopicUnwatched != null) return sameTopicUnwatched;
        return anyUnwatched;
    }

    private String nextEpisode(ServerApi.PlaylistItem item) {
        if (item == null || item.episode <= 0 || item.seriesKey.isEmpty()) return null;
        String next = null;
        for (ServerApi.PlaylistItem entry : playlist) {
            if (item.seriesKey.equals(entry.seriesKey) && entry.episode == item.episode + 1) {
                if (next != null) return null;
                next = entry.id;
            }
        }
        return next;
    }

    private void browseTopics() {
        Map<String, List<ServerApi.PlaylistItem>> grouped = new LinkedHashMap<>();
        for (ServerApi.PlaylistItem item : playlist) {
            String topic = item.topic == null || item.topic.isEmpty() ? "更多发现" : item.topic;
            List<ServerApi.PlaylistItem> bucket = grouped.get(topic);
            if (bucket == null) {
                bucket = new ArrayList<>();
                grouped.put(topic, bucket);
            }
            bucket.add(item);
        }
        if (grouped.isEmpty()) {
            toast(R.string.empty);
            return;
        }
        List<CategoryBrowserDialog.GroupEntry> entries = new ArrayList<>();
        for (Map.Entry<String, List<ServerApi.PlaylistItem>> entry : grouped.entrySet()) {
            List<ServerApi.PlaylistItem> bucket = entry.getValue();
            int cachedCount = 0;
            ServerApi.PlaylistItem sample = bucket.get(0);
            for (ServerApi.PlaylistItem item : bucket) {
                if (cache != null && cache.contains(item.id)) {
                    if (cachedCount == 0) sample = item;
                    cachedCount++;
                }
            }
            entries.add(new CategoryBrowserDialog.GroupEntry(
                entry.getKey(), entry.getKey(), "", bucket.size(), cachedCount, sample));
        }
        showTrackedDialog(CategoryBrowserDialog.buildGroups(this, "探索专题",
            "选择一个专题，浏览带首帧封面的精选视频", entries,
            new CategoryBrowserDialog.GroupCallbacks() {
                @Override public void loadCover(ImageView view, ServerApi.PlaylistItem sample) {
                    PlayerActivity.this.loadCover(view, sample);
                }
                @Override public void onSelect(CategoryBrowserDialog.GroupEntry group) {
                    browseItems(group.key, "topic");
                }
            }), null);
    }

    private void browseChannels() {
        Map<String, List<ServerApi.PlaylistItem>> grouped = new LinkedHashMap<>();
        for (ServerApi.PlaylistItem item : playlist) {
            if (item.channelKey.isEmpty()) continue;
            List<ServerApi.PlaylistItem> bucket = grouped.get(item.channelKey);
            if (bucket == null) {
                bucket = new ArrayList<>();
                grouped.put(item.channelKey, bucket);
            }
            bucket.add(item);
        }
        if (grouped.isEmpty()) {
            Toast.makeText(this, "暂时没有频道", Toast.LENGTH_SHORT).show();
            return;
        }
        List<CategoryBrowserDialog.GroupEntry> entries = new ArrayList<>();
        for (Map.Entry<String, List<ServerApi.PlaylistItem>> entry : grouped.entrySet()) {
            List<ServerApi.PlaylistItem> bucket = entry.getValue();
            ServerApi.PlaylistItem first = bucket.get(0);
            int cachedCount = 0;
            for (ServerApi.PlaylistItem item : bucket) {
                if (cache != null && cache.contains(item.id)) cachedCount++;
            }
            String displayName = first.author.isEmpty() ? first.topic : first.author;
            String providerName = first.withProvider("").replace(" · ", "");
            entries.add(new CategoryBrowserDialog.GroupEntry(
                entry.getKey(), displayName, providerName, bucket.size(), cachedCount, first));
        }
        Collections.sort(entries, (a, b) -> {
            if (a.cachedCount != b.cachedCount) return Integer.compare(b.cachedCount, a.cachedCount);
            return Integer.compare(b.count, a.count);
        });
        showTrackedDialog(CategoryBrowserDialog.buildGroups(this, "频道",
            "按创作者频道浏览视频与系列选集", entries,
            new CategoryBrowserDialog.GroupCallbacks() {
                @Override public void loadCover(ImageView view, ServerApi.PlaylistItem sample) {
                    PlayerActivity.this.loadCover(view, sample);
                }
                @Override public void onSelect(CategoryBrowserDialog.GroupEntry group) {
                    browseItems(group.key, "channel");
                }
            }), null);
    }

    private void browseItems(String text, String mode) {
        List<ServerApi.PlaylistItem> matches = new ArrayList<>();
        Set<String> series = new HashSet<>();
        boolean channel = "channel".equals(mode);
        for (ServerApi.PlaylistItem item : playlist) {
            boolean show = "like".equals(mode) ? "like".equals(item.feedback)
                : "series".equals(mode) ? text.equals(item.seriesKey)
                : channel ? text.equals(item.channelKey) && (item.seriesKey.isEmpty() || series.add(item.seriesKey))
                : "topic".equals(mode) ? text.equals(item.topic)
                : item.title.toLowerCase(Locale.ROOT).contains(text.toLowerCase(Locale.ROOT));
            if (show) matches.add(item);
        }
        if (matches.isEmpty()) {
            Toast.makeText(this, "like".equals(mode) ? "还没有收藏" : "暂时没有相关节目", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean episodes = "series".equals(mode);
        if (episodes && matches.size() == 1) {
            confirmAndPlay(matches.get(0));
            return;
        }
        if (episodes) {
            Collections.sort(matches, (a, b) -> Integer.compare(
                a.episode > 0 ? a.episode : Integer.MAX_VALUE,
                b.episode > 0 ? b.episode : Integer.MAX_VALUE));
        } else {
            // VideoCache.contains() is O(1) lock-free memory lookup!
            Collections.sort(matches, (a, b) -> {
                boolean ac = cache != null && cache.contains(a.id);
                boolean bc = cache != null && cache.contains(b.id);
                if (ac != bc) return Boolean.compare(bc, ac);
                return Boolean.compare(a.played, b.played);
            });
        }
        String page = mode + ":" + text;
        String selectedId = listSelection.get(page);
        String dialogTitle = channel ? (matches.get(0).author.isEmpty() ? text : matches.get(0).author)
            : episodes ? (matches.get(0).series.isEmpty() ? text : matches.get(0).series)
            : text;
        AlertDialog dialog = CategoryBrowserDialog.buildItems(this, dialogTitle, matches, channel, episodes,
            selectedId, new CategoryBrowserDialog.ItemCallbacks() {
                @Override public void loadCover(ImageView view, ServerApi.PlaylistItem item) {
                    PlayerActivity.this.loadCover(view, item);
                }
                @Override public boolean isCached(String id) {
                    return cache != null && cache.contains(id);
                }
                @Override public void onSelect(ServerApi.PlaylistItem item) {
                    listSelection.put(page, item.id);
                    if (channel && !item.seriesKey.isEmpty()) browseItems(item.seriesKey, "series");
                    else confirmAndPlay(item);
                }
                @Override public void onLongPress(ServerApi.PlaylistItem item, Runnable notifyChanged) {
                    rateItem(item.id, () -> {
                        if ("like".equals(mode) && !"like".equals(item.feedback)) {
                            matches.remove(item);
                        }
                        if (notifyChanged != null) notifyChanged.run();
                    });
                }
            });
        showTrackedDialog(dialog, null);
    }

    private void rateItem(String id, Runnable onUpdated) {
        ServerApi.PlaylistItem item = findItem(id);
        if (item == null) return;
        String[] values = {"like", "hard", "skip", "clear"};
        String[] labels = {"喜欢并收藏", "太难了", "不感兴趣", "清除反馈和收藏"};
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(KidsHome.shortTitle(item.title))
            .setItems(labels, (d, i) -> {
                final String chosen = values[i];
                final String mappedFeedback = "clear".equals(chosen) ? "" : chosen;
                ServerApi service = api;
                uiApiExecutor.execute(() -> {
                    try {
                        service.feedback(id, chosen);
                        handler.post(() -> {
                            item.feedback = mappedFeedback;
                            if (cache != null) {
                                cache.sync(playlist);
                            }
                            if (onUpdated != null) {
                                onUpdated.run();
                            }
                            if (home != null && !isDialogShowing()) {
                                home.remember();
                                openKidsHome();
                            }
                            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                            refreshPlaylist();
                        });
                    } catch (IOException error) {
                        handler.post(() -> toast(R.string.server_unreachable));
                    }
                });
            }).create(), null);
    }

    private void openMenu() {
        String[] discoveryLabels = {
            getString(R.string.home),
            getString(R.string.search),
            getString(R.string.cover_wall),
            getString(R.string.queue),
            getString(R.string.continue_watching),
            "收藏与反馈",
            getString(R.string.recommend_now),
            getString(R.string.reload_queue),
            getString(R.string.watch_report)
        };
        Runnable[] discoveryActions = {
            this::openKidsHome,
            this::openSearch,
            this::openCoverWall,
            this::openQueue,
            this::openHistory,
            () -> rateItem(currentId != null ? currentId
                : playlist.isEmpty() ? null : playlist.get(0).id, null),
            () -> requestRecommendation("manual", true),
            this::refreshPlaylist,
            this::openReport
        };

        boolean searchPin = prefs.getBoolean(SEARCH_PIN_REQUIRED, false);
        String[] settingsLabels = {
            getString(R.string.playback_settings),
            getString(R.string.settings) + " 🔒",
            "本机缓存管理 🔒",
            getString(R.string.device_lock) + " 🔒",
            getString(R.string.remove_current) + " 🔒",
            getString(R.string.parent_change_pin) + " 🔒",
            "搜索需密码：" + (searchPin ? "开" : "关") + " 🔒",
            getString(R.string.crash_log) + " 🔒",
            getString(R.string.update_check)
        };
        Runnable[] settingsActions = {
            this::openPlaybackSettings,
            () -> parentPinManager.requirePin(this::openSettings),
            () -> parentPinManager.requirePin(this::openCacheSettings),
            () -> parentPinManager.requirePin(this::openDeviceLock),
            () -> parentPinManager.requirePin(this::confirmRemoveCurrent),
            this::openChangeParentPin,
            () -> parentPinManager.requirePin(() ->
                togglePreference(R.string.parent_search_pin, SEARCH_PIN_REQUIRED, false)),
            () -> parentPinManager.requirePin(this::openCrashLog),
            () -> { if (updater != null) updater.check(true); }
        };

        menuDialog = PlaybackMenuBuilder.build(
            this,
            handler,
            appVersion(),
            discoveryLabels,
            discoveryActions,
            settingsLabels,
            settingsActions,
            getString(R.string.parent_exit_player) + "（需家长密码）",
            () -> parentPinManager.requirePin(this::confirmExitToTvHome));
        showTrackedDialog(menuDialog, () -> menuDialog = null);
    }

    private void togglePreference(int label, String key, boolean fallback) {
        boolean next = !prefs.getBoolean(key, fallback);
        prefs.edit().putBoolean(key, next).apply();
        toast(getString(R.string.parent_toggle, getString(label),
            getString(next ? R.string.setting_on : R.string.setting_off)));
    }

    private void confirmExitToTvHome() {
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.parent_exit_player)
            .setMessage(R.string.parent_exit_confirm)
            .setPositiveButton(R.string.parent_exit, (dialog, which) -> exitToTvHomeSilently())
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void exitToTvHomeSilently() {
        prefs.edit().putBoolean(KioskState.EXIT_TO_TV, true).apply();
        systemFlowUntil = SystemClock.elapsedRealtime() + 24L * 60 * 60 * 1000;
        try {
            stopLockTask();
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Lock task stop failed: " + error.getMessage());
        }
        launchTvHome();
        removePlayerTask();
    }

    private void removePlayerTask() {
        try {
            finishAndRemoveTask();
        } catch (RuntimeException error) {
            Log.w(TAG, "Task removal failed: " + error.getMessage());
            finish();
        }
    }

    private void launchTvHome() {
        Intent homeIntent = findTvHomeIntent();
        if (homeIntent == null) {
            return;
        }
        homeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(homeIntent);
        } catch (RuntimeException error) {
            Log.w(TAG, "TV home launch failed: " + error.getMessage());
        }
    }

    private Intent findTvHomeIntent() {
        PackageManager pm = getPackageManager();
        Intent coocaa = new Intent(COOCAA_HOME_ACTION);
        coocaa.addCategory(COOCAA_HOME_CATEGORY);
        Intent match = pickTvHome(pm.queryIntentActivities(coocaa, 0), coocaa);
        if (match != null) return match;

        Intent coocaaAlt = new Intent(COOCAA_HOME_ACTION_ALT);
        coocaaAlt.addCategory(COOCAA_HOME_CATEGORY_ALT);
        match = pickTvHome(pm.queryIntentActivities(coocaaAlt, 0), coocaaAlt);
        if (match != null) return match;

        Intent homeIntent = new Intent(Intent.ACTION_MAIN);
        homeIntent.addCategory(Intent.CATEGORY_HOME);
        match = pickTvHome(pm.queryIntentActivities(homeIntent, 0), homeIntent);
        if (match != null) return match;

        String[] packages = {
            "com.tianci.movieplatform",
            "com.coocaa.tv",
            "com.skyworth.tv",
            "com.google.android.tvlauncher",
            "com.android.tvlauncher",
            "com.android.tv.settings"
        };
        for (String pkg : packages) {
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch != null) return launch;
        }
        return null;
    }

    private Intent pickTvHome(List<ResolveInfo> matches, Intent template) {
        ResolveInfo best = null;
        for (ResolveInfo info : matches) {
            if (info.activityInfo == null
                    || getPackageName().contentEquals(info.activityInfo.packageName)) {
                continue;
            }
            if ("com.android.packageinstaller".equals(info.activityInfo.packageName)) {
                continue;
            }
            if (best == null || isBetterHome(best, info)) {
                best = info;
            }
        }
        if (best == null) return null;
        return new Intent(template)
            .setClassName(best.activityInfo.packageName, best.activityInfo.name);
    }

    private boolean isBetterHome(ResolveInfo current, ResolveInfo candidate) {
        int flags = candidate.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM;
        int currentFlags = current.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM;
        return currentFlags == 0 && flags != 0;
    }

    private boolean isUserLaunch(Intent intent) {
        if (intent == null) return false;
        Set<String> categories = intent.getCategories();
        return categories != null
            && (categories.contains(Intent.CATEGORY_LAUNCHER)
                || categories.contains(Intent.CATEGORY_LEANBACK_LAUNCHER));
    }

    private void openChangeParentPin() {
        // Always require verifying the current PIN explicitly before changing it!
        parentPinManager.forcePromptCurrentPin("请先验证当前家长密码", this::showNewParentPinDialog);
    }

    private void showNewParentPinDialog() {
        EditText first = new EditText(this);
        first.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        first.setHint(R.string.parent_new_pin);
        first.setSingleLine(true);
        EditText second = new EditText(this);
        second.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        second.setHint(R.string.parent_confirm_pin);
        second.setSingleLine(true);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(24), dp(8), dp(24), 0);
        wrapper.addView(first, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        wrapper.addView(second, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(R.string.parent_change_pin)
            .setView(wrapper)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
        dialog.setOnShowListener(ignored -> {
            first.requestFocus();
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(view -> {
                String pin = first.getText().toString().trim();
                String confirmation = second.getText().toString().trim();
                if (!ParentPinManager.isValidNewPinFormat(pin)) {
                    first.setError(getString(R.string.parent_pin_short));
                    return;
                }
                if (!pin.equals(confirmation)) {
                    second.setError(getString(R.string.parent_pin_mismatch));
                    return;
                }
                parentPinManager.saveNewPin(pin);
                dialog.dismiss();
                toast(R.string.parent_pin_saved);
            });
        });
        showTrackedDialog(dialog, null);
    }

    private void openDeviceLock() {
        boolean enabled = isKioskServiceEnabled();
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.device_lock)
            .setMessage(enabled ? R.string.device_lock_enabled : R.string.device_lock_disabled)
            .setPositiveButton(R.string.device_lock_open_settings, (dialog, which) -> {
                unlockForSystemFlow();
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (android.content.ActivityNotFoundException unavailable) {
                    try {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    } catch (android.content.ActivityNotFoundException missingSettings) {
                        toast(R.string.update_installer_failed);
                    }
                }
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private boolean isKioskServiceEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String component = getPackageName() + "/" + KioskAccessibilityService.class.getName();
        return enabled != null && enabled.contains(component);
    }

    private VideoCache createCache() {
        int gb = prefs.getInt("cacheGB", 0);
        long limitBytes = gb <= 0 ? VideoCache.AUTO_LIMIT : gb * VideoCache.GB;
        return new VideoCache(new File(getNoBackupFilesDir(), "videos"),
            limitBytes, api.base(), api.deviceId(), api.deviceKey);
    }

    private boolean unmetered() {
        ConnectivityManager network =
            (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        return network != null && network.getActiveNetwork() != null
            && !network.isActiveNetworkMetered();
    }

    private boolean isIdleForCaching() {
        if (!foreground || watchPolicy.isScheduleBlocked() || playlist.isEmpty() || !unmetered()) {
            return false;
        }
        if (prefs != null && !prefs.getBoolean(IDLE_CACHE_ENABLED, true)) {
            return false;
        }
        return home != null || !wantsPlayback || (prepared && localPlayback);
    }

    private String cacheStatusText() {
        return idleCacheManager == null ? "" : idleCacheManager.statusText(playlist);
    }

    private void updateHomeCacheStatus() {
        if (home != null) {
            home.updateCacheStatus(cacheStatusText());
        }
    }

    private void fillCache() {
        if (idleCacheManager != null) {
            idleCacheManager.trigger();
        }
    }

    private void openCacheSettings() {
        final VideoCache currentCache = cache;
        if (currentCache == null) return;
        cacheControlExecutor.execute(() -> {
            final VideoCache.Stats stats = currentCache.stats();
            final int cachedInList = currentCache.countCached(playlist);
            final long effectiveCap = currentCache.effectiveLimit(stats.bytes);
            handler.post(() -> {
                if (isFinishing() || currentCache != cache) return;
                showCacheSettingsDialog(currentCache, stats, cachedInList, effectiveCap);
            });
        });
    }

    private void showCacheSettingsDialog(VideoCache currentCache, VideoCache.Stats stats,
            int cachedInList, long effectiveCap) {
        int[] sizes = {0, 5, 10, 20, 30};
        boolean idleEnabled = prefs.getBoolean(IDLE_CACHE_ENABLED, true);
        String[] options = new String[sizes.length + 3];
        options[0] = "闲时自动缓存到本地：" + (idleEnabled ? "开（推荐）" : "关");
        for (int i = 0; i < sizes.length; i++) {
            boolean current = (sizes[i] == 0 && currentCache.limit <= 0)
                || (sizes[i] > 0 && currentCache.limit == sizes[i] * VideoCache.GB);
            options[i + 1] = sizes[i] == 0
                ? "缓存空间：自动管理（当前约 " + formatBytes(effectiveCap) + "，保留系统空间）" + (current ? "  ✓" : "")
                : "缓存空间上限：" + sizes[i] + " GB" + (current ? "  ✓" : "");
        }
        options[sizes.length + 1] = "立即清理已看完/已下架缓存";
        options[sizes.length + 2] = "清空全部非收藏缓存";
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle("本机秒播缓存 · " + cachedInList + "/" + playlist.size()
                + " 条 · 已用 " + formatBytes(stats.bytes))
            .setItems(options, (d, which) -> {
                if (which == 0) {
                    boolean next = !idleEnabled;
                    prefs.edit().putBoolean(IDLE_CACHE_ENABLED, next).apply();
                    Toast.makeText(this, next ? "已开启闲时自动缓存" : "已关闭闲时自动缓存", Toast.LENGTH_SHORT).show();
                    updateHomeCacheStatus();
                    if (next) fillCache();
                } else if (which >= 1 && which <= sizes.length) {
                    int gb = sizes[which - 1];
                    prefs.edit().putInt("cacheGB", gb).apply();
                    currentCache.limit = gb <= 0 ? VideoCache.AUTO_LIMIT : gb * VideoCache.GB;
                    cacheControlExecutor.execute(currentCache::removeIncomplete);
                    Toast.makeText(this, gb <= 0 ? "已设为自动管理（不占满磁盘）" : "缓存上限已设为 " + gb + " GB", Toast.LENGTH_SHORT).show();
                    fillCache();
                } else if (which == sizes.length + 1) {
                    cacheControlExecutor.execute(() -> {
                        int removed = currentCache.clearWatchedNow();
                        handler.post(() -> {
                            Toast.makeText(this,
                                removed > 0 ? "已清理 " + removed + " 条已看/失效缓存" : "没有需要清理的已看缓存",
                                Toast.LENGTH_SHORT).show();
                            updateHomeCacheStatus();
                            fillCache();
                        });
                    });
                } else {
                    if (idleCacheManager != null) {
                        idleCacheManager.preempt();
                    }
                    cacheControlExecutor.execute(() -> {
                        currentCache.clearNonFavorites();
                        if (idleCacheManager != null) idleCacheManager.clearRetries();
                        handler.post(() -> {
                            Toast.makeText(this, "已清空非收藏缓存", Toast.LENGTH_SHORT).show();
                            updateHomeCacheStatus();
                            if (home != null) {
                                home.remember();
                                openKidsHome();
                            }
                        });
                    });
                }
            }).setNegativeButton(R.string.cancel, null).create(), null);
    }

    private void openPlaybackSettings() {
        String limitLabel = cache.limit <= 0 ? "自动管理" : formatBytes(cache.limit);
        boolean autoNext = prefs.getBoolean(AUTO_PLAY_NEXT, true);
        boolean postWatchQuiz = prefs.getBoolean(POST_WATCH_QUIZ, true);
        boolean modernHome = prefs.getBoolean("homeV2", true);
        String[] labels = {
            getString(R.string.playback_speed),
            getString(R.string.sleep_timer),
            getString(R.string.ab_loop),
            getString(R.string.subtitles) + "：" + (subtitlesEnabled ? "开" : "关"),
            getString(R.string.mute_playback) + "：" + (mutePlayback ? "开" : "关"),
            "自动连播下一集：" + (autoNext ? "开" : "关") + " 🔒",
            "观后答题小挑战：" + (postWatchQuiz ? "开" : "关") + " 🔒",
            "首页样式：" + (modernHome ? "新版分栏" : "经典海报"),
            "本机视频缓存 · " + limitLabel + " 🔒"
        };
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.playback_settings)
            .setItems(labels, (dialog, which) -> {
                dialog.dismiss();
                handler.post(() -> {
                    switch (which) {
                        case 0:
                            openSpeedDialog();
                            break;
                        case 1:
                            openSleepDialog();
                            break;
                        case 2:
                            openLoopDialog();
                            break;
                        case 3:
                            toggleSubtitles();
                            break;
                        case 4:
                            toggleMute();
                            break;
                        case 5:
                            parentPinManager.requirePin(() -> {
                                boolean next = !prefs.getBoolean(AUTO_PLAY_NEXT, true);
                                prefs.edit().putBoolean(AUTO_PLAY_NEXT, next).apply();
                                Toast.makeText(this,
                                    next ? "已开启自动连播下一集" : "已关闭自动连播下一集",
                                    Toast.LENGTH_SHORT).show();
                            });
                            break;
                        case 6:
                            parentPinManager.requirePin(() -> {
                                boolean next = !prefs.getBoolean(POST_WATCH_QUIZ, true);
                                prefs.edit().putBoolean(POST_WATCH_QUIZ, next).apply();
                                Toast.makeText(this,
                                    next ? "已开启观后答题小挑战" : "已关闭观后答题小挑战",
                                    Toast.LENGTH_SHORT).show();
                            });
                            break;
                        case 7:
                            prefs.edit().putBoolean("homeV2", !modernHome).apply();
                            if (home != null) openKidsHome();
                            break;
                        case 8:
                            parentPinManager.requirePin(this::openCacheSettings);
                            break;
                        default:
                            break;
                    }
                });
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void openSleepDialog() {
        final int[] minutes = {0, 15, 30, 45, 60, 90};
        String[] labels = new String[minutes.length];
        int checked = 0;
        long remaining = sleepRemainingSeconds();
        for (int i = 0; i < minutes.length; i++) {
            labels[i] = minutes[i] == 0
                ? getString(R.string.sleep_off)
                : getString(R.string.sleep_minutes, minutes[i]);
            if (remaining > 0 && Math.abs(remaining - minutes[i] * 60L) <= 60) {
                checked = i;
            }
        }
        showTrackedDialog(new AlertDialog.Builder(this)
            .setTitle(R.string.sleep_timer)
            .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                setSleepTimer(minutes[which]);
                dialog.dismiss();
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void setSleepTimer(int minutes) {
        handler.removeCallbacks(sleepTick);
        sleepWarned = false;
        if (minutes <= 0) {
            sleepDeadline = 0;
            hud.showBadge(getString(R.string.sleep_off));
        } else {
            sleepDeadline = SystemClock.elapsedRealtime() + minutes * 60000L;
            handler.post(sleepTick);
            hud.showBadge(getString(R.string.sleep_started, minutes));
        }
        renderOverlay();
        reportTvState(true);
    }

    private long sleepRemainingSeconds() {
        return sleepDeadline <= 0 ? 0
            : Math.max(0, (sleepDeadline - SystemClock.elapsedRealtime()) / 1000);
    }

    private void openQueue() {
        if (playlist.isEmpty()) {
            toast(R.string.empty);
            return;
        }
        ListView list = new ListView(this);
        list.setAdapter(new QueueAdapter());
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (queueDialog != null) {
                queueDialog.dismiss();
            }
            playItem(playlist.get(position).id);
        });
        queueDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.queue_title)
            .setView(list)
            .setNegativeButton(R.string.cancel, null)
            .create();
        showTrackedDialog(queueDialog, () -> queueDialog = null);
        Window window = queueDialog.getWindow();
        if (window != null) {
            window.setLayout(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.82),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.84));
        }
        int current = currentId == null ? -1 : indexOf(currentId);
        if (current >= 0) {
            list.setSelection(Math.max(0, current - 2));
        }
    }

    private void openCoverWall() {
        if (playlist.isEmpty()) {
            toast(R.string.empty);
            return;
        }
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        int columns = 5;
        int spacing = dp(10);
        int padding = dp(12);
        int dialogWidth = (int) (screenWidth * 0.9);
        int itemWidth = (dialogWidth - padding * 2 - spacing * (columns - 1)) / columns;
        int coverHeight = Math.max(dp(80),
            Math.min(itemWidth * 9 / 16, (int) (screenHeight * 0.14)));

        GridView grid = new GridView(this);
        grid.setNumColumns(columns);
        grid.setPadding(padding, dp(8), padding, dp(12));
        grid.setHorizontalSpacing(spacing);
        grid.setVerticalSpacing(spacing);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(new ColorDrawable(0x33F8D583));
        grid.setDrawSelectorOnTop(true);
        grid.setAdapter(new CoverAdapter(coverHeight));
        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (coverDialog != null) {
                coverDialog.dismiss();
            }
            playItem(playlist.get(position).id);
        });
        coverDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.cover_wall_title)
            .setView(grid)
            .setNegativeButton(R.string.cancel, null)
            .create();
        showTrackedDialog(coverDialog, () -> coverDialog = null);
        Window window = coverDialog.getWindow();
        if (window != null) {
            window.setLayout(dialogWidth, (int) (screenHeight * 0.94));
        }
        int current = currentId == null ? -1 : indexOf(currentId);
        if (current >= 0) {
            grid.setSelection(current);
        }
        grid.requestFocus();
    }

    private List<Integer> resumePositions() {
        final List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < playlist.size(); i++) {
            ServerApi.PlaylistItem item = playlist.get(i);
            boolean unfinished = item.duration <= 0
                || item.position < item.duration * 1000L - RESUME_MIN_POSITION_MS;
            if (item.position >= RESUME_MIN_POSITION_MS && unfinished
                    && !item.id.equals(currentId)) {
                positions.add(i);
            }
        }
        Collections.sort(positions, (first, second) -> {
            long firstTime = playlist.get(first).updatedAt;
            long secondTime = playlist.get(second).updatedAt;
            if (secondTime != firstTime) {
                return Long.compare(secondTime, firstTime);
            }
            return Long.compare(playlist.get(second).addedAt, playlist.get(first).addedAt);
        });
        return positions;
    }

    private void openHistory() {
        final List<Integer> positions = resumePositions();
        if (positions.isEmpty()) {
            toast(R.string.history_empty);
            return;
        }
        ListView list = new ListView(this);
        list.setAdapter(new QueueAdapter(positions));
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (historyDialog != null) {
                historyDialog.dismiss();
            }
            play(positions.get(position));
        });
        historyDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.continue_watching)
            .setView(list)
            .setNegativeButton(R.string.cancel, null)
            .create();
        showTrackedDialog(historyDialog, () -> historyDialog = null);
        Window window = historyDialog.getWindow();
        if (window != null) {
            window.setLayout(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.82),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.84));
        }
    }

    private static final class CoverRow {
        ImageView cover;
        TextView title;
        TextView meta;
    }

    private final class CoverAdapter extends BaseAdapter {
        private final int coverHeight;

        CoverAdapter(int coverHeight) {
            this.coverHeight = coverHeight;
        }

        @Override public int getCount() { return playlist.size(); }
        @Override public Object getItem(int position) { return playlist.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            CoverRow holder;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof CoverRow) {
                row = (LinearLayout) convertView;
                holder = (CoverRow) row.getTag();
            } else {
                row = new LinearLayout(PlayerActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(6), dp(6), dp(6), dp(8));
                GradientDrawable background = new GradientDrawable();
                background.setColor(0xFF101A16);
                background.setCornerRadius(dp(12));
                background.setStroke(dp(1), 0x1AF5F2E8);
                row.setBackground(background);
                holder = new CoverRow();

                holder.cover = new ImageView(PlayerActivity.this);
                holder.cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                GradientDrawable coverBackground = new GradientDrawable();
                coverBackground.setColor(0xFF16231E);
                coverBackground.setCornerRadius(dp(8));
                holder.cover.setBackground(coverBackground);
                holder.cover.setClipToOutline(true);
                row.addView(holder.cover, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, coverHeight));

                holder.title = new TextView(PlayerActivity.this);
                holder.title.setTextSize(14);
                holder.title.setTextColor(0xFFF5F2E8);
                holder.title.setMaxLines(2);
                holder.title.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
                titleParams.setMargins(dp(2), dp(7), dp(2), 0);
                row.addView(holder.title, titleParams);

                holder.meta = new TextView(PlayerActivity.this);
                holder.meta.setTextSize(13);
                holder.meta.setTextColor(0xFFAFC2BA);
                LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
                metaParams.setMargins(dp(2), dp(3), dp(2), 0);
                row.addView(holder.meta, metaParams);
                row.setTag(holder);
            }

            ServerApi.PlaylistItem item = playlist.get(position);
            boolean current = item.id.equals(currentId);
            holder.title.setText(item.title);
            holder.title.setTextColor(current ? 0xFFF8D583 : 0xFFF5F2E8);
            String meta = current
                ? getString(R.string.queue_watching, formatTime(item.duration * 1000))
                : formatTime(item.duration * 1000);
            if (cache != null && cache.contains(item.id)) {
                meta = "秒播 · " + meta;
            }
            if (item.recommended()) {
                meta = getString(R.string.queue_smart_prefix) + meta;
            }
            if (item.skipped) {
                meta = getString(R.string.queue_skipped_prefix) + meta;
            }
            holder.meta.setText(item.withProvider(meta));
            holder.meta.setTextColor(item.recommended()
                ? 0xFF8FD3A8 : current ? 0xFFD9BE86 : 0xFFAFC2BA);
            loadCover(holder.cover, item);
            return row;
        }
    }

    private static final class QueueRow {
        TextView index;
        ImageView cover;
        TextView title;
        TextView meta;
    }

    private final class QueueAdapter extends BaseAdapter {
        private final List<Integer> positions;

        QueueAdapter() {
            this(null);
        }

        QueueAdapter(List<Integer> positions) {
            this.positions = positions;
        }

        @Override
        public int getCount() {
            return positions == null ? playlist.size() : positions.size();
        }

        @Override
        public Object getItem(int position) {
            int index = positions == null ? position : positions.get(position);
            return playlist.get(index);
        }

        @Override
        public long getItemId(int position) {
            return positions == null ? position : positions.get(position);
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            QueueRow holder;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof QueueRow) {
                row = (LinearLayout) convertView;
                holder = (QueueRow) row.getTag();
            } else {
                row = new LinearLayout(PlayerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                holder = new QueueRow();

                holder.index = new TextView(PlayerActivity.this);
                holder.index.setTextSize(13);
                holder.index.setTextColor(0xFF718078);
                holder.index.setGravity(Gravity.CENTER);
                row.addView(holder.index, new LinearLayout.LayoutParams(
                    dp(32), LinearLayout.LayoutParams.WRAP_CONTENT));

                holder.cover = new ImageView(PlayerActivity.this);
                holder.cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                GradientDrawable coverBackground = new GradientDrawable();
                coverBackground.setColor(0xFF16231E);
                coverBackground.setCornerRadius(dp(8));
                holder.cover.setBackground(coverBackground);
                holder.cover.setClipToOutline(true);
                LinearLayout.LayoutParams coverParams = new LinearLayout.LayoutParams(
                    dp(104), dp(58));
                coverParams.setMargins(dp(4), 0, dp(12), 0);
                row.addView(holder.cover, coverParams);

                LinearLayout body = new LinearLayout(PlayerActivity.this);
                body.setOrientation(LinearLayout.VERTICAL);
                holder.title = new TextView(PlayerActivity.this);
                holder.title.setTextSize(15);
                holder.title.setTextColor(0xFFF5F2E8);
                holder.title.setMaxLines(2);
                holder.title.setEllipsize(TextUtils.TruncateAt.END);
                body.addView(holder.title, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
                holder.meta = new TextView(PlayerActivity.this);
                holder.meta.setTextSize(13);
                holder.meta.setTextColor(0xFFAFC2BA);
                LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
                metaParams.topMargin = dp(3);
                body.addView(holder.meta, metaParams);
                row.addView(body, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                row.setTag(holder);
            }

            int index = positions == null ? position : positions.get(position);
            ServerApi.PlaylistItem item = playlist.get(index);
            boolean current = item.id.equals(currentId);
            holder.index.setText(String.format(Locale.US, "%02d", index + 1));
            holder.index.setTextColor(current ? 0xFFF2C66D : 0xFF718078);
            holder.title.setText(item.title);
            holder.title.setTextColor(current ? 0xFFF2C66D : 0xFFF5F2E8);

            String meta;
            if (current) {
                meta = getString(R.string.queue_watching, formatTime(item.duration * 1000));
            } else if (item.position > 0 && item.duration > 0) {
                int percent = (int) Math.min(99,
                    item.position * 100L / (item.duration * 1000L));
                meta = getString(R.string.queue_watched, formatTime(item.duration * 1000), percent);
            } else {
                meta = formatTime(item.duration * 1000);
            }
            if (cache != null && cache.contains(item.id)) {
                meta = "秒播 · " + meta;
            }
            if (item.recommended()) {
                meta = getString(R.string.queue_smart_prefix) + meta;
            }
            if (item.skipped) {
                meta = getString(R.string.queue_skipped_prefix) + meta;
            }
            holder.meta.setText(item.withProvider(meta));
            holder.meta.setTextColor(item.recommended()
                ? 0xFF8FD3A8 : current ? 0xFFD9BE86 : 0xFFAFC2BA);
            loadCover(holder.cover, item);
            return row;
        }
    }

    private void loadCover(ImageView view, ServerApi.PlaylistItem item) {
        if (coverLoader != null) {
            coverLoader.load(view, item);
        }
    }

    private void openSearch() {
        if (prefs.getBoolean(SEARCH_PIN_REQUIRED, false)) {
            parentPinManager.requirePin(this::openSearchDialog);
        } else {
            openSearchDialog();
        }
    }

    private void openSearchDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setHint(R.string.search_hint);
        input.setSingleLine(true);
        input.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                InputMethodManager imm = (InputMethodManager)
                    getSystemService(Context.INPUT_METHOD_SERVICE);
                if (input.getText().toString().trim().isEmpty()) {
                    if (imm != null) {
                        imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
                    }
                } else {
                    submitSearch(input);
                }
            }
            return true;
        });
        input.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submitSearch(input);
                return true;
            }
            return false;
        });
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(24), dp(8), dp(24), 0);
        wrapper.addView(input, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        searchDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.search)
            .setView(wrapper)
            .setPositiveButton(R.string.search_submit, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
        searchDialog.setCanceledOnTouchOutside(false);
        searchDialog.setOnShowListener(dialog ->
            searchDialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> submitSearch(input)));
        showTrackedDialog(searchDialog, null);
        input.requestFocus();
        input.post(() -> {
            InputMethodManager imm = (InputMethodManager)
                getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void submitSearch(EditText input) {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            input.setError(getString(R.string.search_keyword_required));
            return;
        }
        searchDialog.dismiss();
        browseItems(text, "search");
    }

    private boolean isDialogShowing() {
        return !activeDialogs.isEmpty();
    }

    void showTrackedDialog(AlertDialog dialog, Runnable onDismiss) {
        if (dialog == null) {
            return;
        }
        activeDialogs.add(dialog);
        dialog.setOnDismissListener(ignored -> {
            activeDialogs.remove(dialog);
            suppressPlaybackKeysUntil = SystemClock.uptimeMillis() + 600;
            if (onDismiss != null) {
                onDismiss.run();
            }
        });
        Window window = dialog.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
        }
        try {
            dialog.show();
        } catch (RuntimeException error) {
            activeDialogs.remove(dialog);
            Log.w(TAG, "Could not show dialog", error);
        }
    }

    private void openSettings() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint(R.string.server_address);
        input.setSingleLine(true);
        input.setText(api.base());
        EditText nameInput = new EditText(this);
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT);
        nameInput.setHint(R.string.device_name_hint);
        nameInput.setSingleLine(true);
        nameInput.setText(prefs.getString(DEVICE_NAME, ""));
        TextView nameLabel = new TextView(this);
        nameLabel.setTextSize(14);
        nameLabel.setTextColor(0xFFAFC2BA);
        nameLabel.setPadding(0, dp(18), 0, dp(6));
        nameLabel.setText(R.string.device_name);
        TextView statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTextColor(0xFFD2E0DB);
        statusView.setPadding(0, dp(12), 0, 0);
        statusView.setText(R.string.status);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(24), dp(8), dp(24), 0);
        wrapper.addView(input, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        wrapper.addView(nameLabel, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        wrapper.addView(nameInput, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        wrapper.addView(statusView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        settingsStatus = statusView;
        settingsDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(wrapper)
            .setPositiveButton(R.string.save, null)
            .setNeutralButton(R.string.refresh_status, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
        settingsDialog.setOnShowListener(dialog -> {
            settingsDialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> saveServer(input, nameInput));
            settingsDialog.getButton(DialogInterface.BUTTON_NEUTRAL)
                .setOnClickListener(view -> checkStatus(input));
        });
        showTrackedDialog(settingsDialog, null);
        checkStatus(input);
    }

    private void saveServer(EditText input, EditText nameInput) {
        String address;
        try {
            address = ServerApi.normalize(input.getText().toString());
        } catch (IllegalArgumentException error) {
            input.setError(error.getMessage() != null
                ? error.getMessage() : getString(R.string.server_invalid));
            return;
        }
        String name = nameInput.getText().toString().trim();
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString(SERVER_ADDRESS, address);
        if (name.isEmpty()) {
            editor.remove(DEVICE_NAME);
        } else {
            editor.putString(DEVICE_NAME, name);
        }
        editor.apply();
        reportTvState(true);
        if (address.equals(api.base())) {
            toast(R.string.server_saved);
            if (settingsDialog != null) {
                settingsDialog.dismiss();
            }
            return;
        }
        resetServer(address);
        toast(R.string.server_saved);
        if (settingsDialog != null) {
            settingsDialog.dismiss();
        }
    }

    private void resetServer(String address) {
        serverGeneration++;
        playGeneration++;
        livePlaylistLoaded = false;
        eventsRunning = false;
        eventsConnected = false;
        eventGeneration++;
        cancelCurrentWork();
        if (idleCacheManager != null) {
            idleCacheManager.preempt();
            idleCacheManager.clearRetries();
        }
        if (api != null) {
            api.closeEvents();
        }
        prepared = false;
        video.stopPlayback();
        currentId = null;
        lastPlayedId = null;
        lastPlayedAddedAt = 0;
        playlist.clear();
        playlistEtag = "";
        if (localLibraryStore != null) {
            cacheControlExecutor.execute(localLibraryStore::clear);
        }
        String devId = identityStore.deviceId();
        String devKey = identityStore.deviceKey(address);
        api = new ServerApi(address, devId, devKey);
        video.configureNetwork(api.base(), api.deviceId(), api.deviceKey);
        cache = createCache();
        final VideoCache newCache = cache;
        cacheControlExecutor.execute(newCache::removeIncomplete);
        serverError = false;
        startEvents();
        refreshPlaylist();
    }

    private void checkStatus(EditText input) {
        String address;
        try {
            address = ServerApi.normalize(input.getText().toString());
        } catch (IllegalArgumentException error) {
            input.setError(error.getMessage() != null
                ? error.getMessage() : getString(R.string.server_invalid));
            return;
        }
        ServerApi currentApi = new ServerApi(
            address, identityStore.deviceId(), identityStore.deviceKey(address));
        final VideoCache currentCache = cache;
        uiApiExecutor.execute(() -> {
            try {
                ServerApi.Status result = currentApi.status();
                String smartText;
                try {
                    ServerApi.SmartStatus smart = currentApi.smartStatus();
                    smartText = !smart.enabled
                        ? getString(R.string.smart_off)
                        : getString(smart.autoRecommend
                            ? R.string.smart_auto : R.string.smart_manual);
                    if (smart.degraded) {
                        smartText += " · " + getString(R.string.smart_degraded);
                    }
                    if (smart.pendingReviews > 0) {
                        smartText += " · " + getString(R.string.smart_pending, smart.pendingReviews);
                    }
                } catch (IOException error) {
                    smartText = getString(R.string.smart_unavailable);
                }
                if (currentCache != null) {
                    VideoCache.Stats cacheStats = currentCache.stats();
                    long displayCap = currentCache.limit > 0
                        ? currentCache.limit
                        : currentCache.effectiveLimit(cacheStats.bytes);
                    smartText += "\n" + getString(R.string.cache_detail,
                        cacheStats.entries, formatBytes(cacheStats.bytes), formatBytes(displayCap));
                }
                final String smartSummary = smartText;
                handler.post(() -> {
                    if (settingsDialog == null || !settingsDialog.isShowing()
                            || settingsStatus == null) {
                        return;
                    }
                    settingsStatus.setText(getString(R.string.status_detail,
                        getString(result.loggedIn
                            ? R.string.status_logged_in : R.string.status_logged_out),
                        getString(result.chrome
                            ? R.string.status_running : R.string.status_stopped),
                        result.playlistCount, smartSummary));
                });
            } catch (IOException error) {
                handler.post(() -> {
                    if (settingsDialog == null || !settingsDialog.isShowing()
                            || settingsStatus == null) {
                        return;
                    }
                    settingsStatus.setText(R.string.server_unreachable);
                });
            }
        });
    }

    private void confirmRemoveCurrent() {
        if (currentId == null) {
            toast(R.string.no_current);
            return;
        }
        showTrackedDialog(new AlertDialog.Builder(this)
            .setMessage(R.string.remove_confirm)
            .setPositiveButton(R.string.remove_current, (dialog, which) -> removeCurrent())
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void removeCurrent() {
        String id = currentId;
        if (id == null) {
            toast(R.string.no_current);
            return;
        }
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        uiApiExecutor.execute(() -> {
            try {
                currentApi.remove(id);
                handler.post(() -> {
                    if (!foreground || generation != serverGeneration) {
                        return;
                    }
                    toast(R.string.remove_done);
                    refreshPlaylist();
                });
            } catch (IOException error) {
                handler.post(() -> {
                    if (foreground && generation == serverGeneration) {
                        toast(R.string.remove_failed);
                    }
                });
            }
        });
    }

    private void openCrashLog() {
        File report = CrashLogger.latest(this);
        if (report == null) {
            toast(R.string.crash_none);
            return;
        }
        String text = CrashLogger.read(this, report);
        AlertDialog crashDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.crash_log)
            .setMessage(text)
            .setPositiveButton(R.string.crash_upload, (dialog, which) -> uploadCrash(text))
            .setNeutralButton(R.string.crash_delete, (dialog, which) -> {
                CrashLogger.clear(this);
                toast(R.string.crash_deleted);
            })
            .setNegativeButton(R.string.cancel, null)
            .create();
        crashDialog.setOnShowListener(ignored ->
            crashDialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus());
        showTrackedDialog(crashDialog, null);
    }

    private void openReport() {
        if (api == null || reportDialog != null) {
            return;
        }
        reportDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.watch_report)
            .setMessage(R.string.report_loading)
            .setNegativeButton(R.string.cancel, null)
            .create();
        showTrackedDialog(reportDialog, () -> reportDialog = null);
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        uiApiExecutor.execute(() -> {
            try {
                ServerApi.WatchReport report = currentApi.report();
                handler.post(() -> {
                    if (!foreground || generation != serverGeneration || reportDialog == null) {
                        return;
                    }
                    reportDialog.setMessage(reportText(report));
                });
            } catch (IOException error) {
                handler.post(() -> {
                    if (!foreground || generation != serverGeneration) {
                        return;
                    }
                    if (reportDialog != null) {
                        reportDialog.dismiss();
                    }
                    toast(R.string.report_failed);
                });
            }
        });
    }

    private String reportText(ServerApi.WatchReport report) {
        StringBuilder text = new StringBuilder();
        text.append(getString(R.string.report_summary,
            formatWatch(report.todayMs), formatWatch(report.totalMs)));
        long weekMs = 0;
        for (int i = 0; i < report.days.length; i++) {
            weekMs += report.days[i];
        }
        text.append("\n").append(getString(R.string.report_week_total, formatWatch(weekMs)));
        text.append("\n\n").append(getString(R.string.report_recent)).append("\n");
        if (report.items.isEmpty()) {
            text.append(getString(R.string.report_none));
        } else {
            int limit = Math.min(8, report.items.size());
            for (int i = 0; i < limit; i++) {
                ServerApi.ReportItem item = report.items.get(i);
                text.append(i + 1).append(". ").append(item.title).append('\n');
                text.append("   ").append(formatWatch(item.ms));
                if (item.completedAt > 0) {
                    text.append(" · ").append(getString(R.string.report_completed));
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    private String formatWatch(long millis) {
        long totalMinutes = Math.max(0, millis) / 60000;
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (hours > 0 && minutes > 0) {
            return getString(R.string.watch_hours_minutes, hours, minutes);
        }
        if (hours > 0) {
            return getString(R.string.watch_hours, hours);
        }
        return getString(R.string.watch_minutes, Math.max(0, minutes));
    }

    private String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
        }
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        if (bytes >= 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    private void uploadCrash(String report) {
        final ServerApi currentApi = api;
        uiApiExecutor.execute(() -> {
            try {
                currentApi.reportCrash(report);
                handler.post(() -> {
                    if (foreground) {
                        toast(R.string.crash_uploaded);
                    }
                });
            } catch (IOException error) {
                handler.post(() -> {
                    if (foreground) {
                        toast(R.string.crash_upload_failed);
                    }
                });
            }
        });
    }

    private void toast(int text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void toast(CharSequence text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private String formatTime(int milliseconds) {
        int total = Math.max(0, milliseconds) / 1000;
        int hours = total / 3600;
        int minutes = (total % 3600) / 60;
        int seconds = total % 60;
        if (hours > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            hideSystemBarsLegacy();
        }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBarsLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
            getResources().getDisplayMetrics()));
    }
}
