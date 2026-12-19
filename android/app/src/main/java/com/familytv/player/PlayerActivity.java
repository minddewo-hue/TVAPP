package com.familytv.player;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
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
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.util.SparseLongArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PlayerActivity extends Activity {
    private static final String TAG = "FamilyTvPlayer";
    private static final String PREFS = KioskState.PREFS;
    private static final String SERVER_ADDRESS = "server_address";
    private static final String DEFAULT_SERVER = "http://192.168.2.53:8787";
    private static final String DEVICE_ID = "device_id";
    private static final String PLAYBACK_SPEED = "playback_speed";
    private static final String DEVICE_NAME = "device_name";
    private static final String SUBTITLES_ENABLED = "subtitles_enabled";
    private static final String MUTE_PLAYBACK = "mute_playback";
    private static final String IDLE_CACHE_ENABLED = "idle_cache_enabled";
    private static final String KIOSK_DISABLED = "kiosk_disabled";
    private static final String PARENT_PIN = "parent_pin";
    private static final String DEFAULT_PARENT_PIN = "1234";
    private static final String SEARCH_PIN_REQUIRED = "search_pin_required";
    private static final String HOME_ON_LAUNCH = "home_on_launch";
    private static final String COOCAA_HOME_ACTION = "coocaa.intent.action.HOME_MAIN";
    private static final String COOCAA_HOME_CATEGORY = "android.intent.category.HOME.CC_MAIN";
    private static final String COOCAA_HOME_ACTION_ALT = "coocaa.intent.action.HOME";
    private static final String COOCAA_HOME_CATEGORY_ALT = "android.intent.category.HOME.CC";
    private static final long POLL_INTERVAL_MS = 30000;
    private static final long PROGRESS_INTERVAL_MS = 5000;
    private static final long RECOMMEND_COOLDOWN_MS = 60000;
    private static final long CACHE_CLEANUP_INTERVAL_MS = 10L * 60 * 1000;
    private static final int MAX_PREPARE_FAILURES = 3;
    private static final long PREPARE_RETRY_DELAY_MS = 800;
    private static final int RESUME_MIN_POSITION_MS = 5000;
    private static final int HOME_GRID_MAX = 12;
    private static final int HOME_RESUME_MAX = 8;
    private static final int SEEK_STEP_MS = 5000;
    private static final int OVERLAY_DURATION_MS = 4000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService apiWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService downloadWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService prepareWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService eventWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService recommendWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService imageWorker = Executors.newFixedThreadPool(4);
    private final List<ServerApi.PlaylistItem> playlist = new ArrayList<>();
    private final android.util.LruCache<String, Bitmap> coverCache =
        new android.util.LruCache<String, Bitmap>(16 * 1024) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };
    private final SparseLongArray keyDownAt = new SparseLongArray();

    private SharedPreferences prefs;
    private ServerApi api;
    private volatile VideoCache cache;
    private volatile boolean filling;
    private volatile String cachingId;
    private final Map<String,Long> retryCacheAt = new HashMap<>();
    private AppUpdater updater;
    private VideoPlayerView video;
    private LinearLayout overlay;
    private TextView status;
    private TextView title;
    private TextView detail;
    private TextView hint;
    private TextView seekBadge;
    private android.widget.SeekBar progress;
    private TextView playPauseBtn;
    private boolean userSeeking;
    private LinearLayout center;
    private ProgressBar centerProgress;
    private TextView centerText;
    private AlertDialog menuDialog;
    private AlertDialog queueDialog;
    private AlertDialog historyDialog;
    private AlertDialog coverDialog;
    private AlertDialog searchDialog;
    private KidsHome home;
    private final HomeRows.Position homePosition = new HomeRows.Position();
    private final Map<String,String> listSelection = new HashMap<>();
    private String focusedId;
    private long lastPositionMs;
    private int warnedAt;
    private AlertDialog settingsDialog;
    private TextView settingsStatus;
    private AudioManager audioManager;
    private Object audioFocusRequest;
    private MediaSession mediaSession;
    private boolean noisyRegistered;
    private boolean resumeOnFocusGain;

    private boolean prepared;
    private boolean failed;
    private volatile boolean foreground;
    private boolean wantsPlayback = true;
    private boolean refreshing;
    private boolean refreshAgain;
    private boolean downloading;
    private boolean recommendInFlight;
    private boolean serverError;
    private boolean eventsRunning;
    private boolean localPlayback;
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
    private int dailyGoalMinutes;
    private boolean dailyGoalPause;
    private long continuousWatchMs = 0L;
    private static final long EYE_BREAK_INTERVAL_MS = 20L * 60L * 1000L;
    private boolean dailyGoalNotified;
    private long dailyGoalDayStart;
    private String homeSnapshot = "";
    private boolean emptyLibrary;

    private String budgetKey() {
        if (getPackageName().endsWith(".test") && getIntent().getBooleanExtra("smoke", false)) {
            return "smoke." + getIntent().getStringExtra("run");
        }
        return "used." + api.base();
    }

    private long usedToday() {
        String key = budgetKey();
        return prefs.getLong(key+".day", 0) == dayStartMillis() ? prefs.getLong(key, 0) : 0;
    }
    private volatile boolean scheduleBlocked;
    private String scheduleBlockReason = "";
    private long scheduleNextAllowedAt;
    private boolean scheduleAdvisoryShown;
    private boolean homePending;
    private boolean directPlayback;
    private final Runnable scheduleRecheck = this::refreshPlaylist;
    private long lastWatchAt;
    private TextView subtitleView;
    private final List<SubtitleCue> subtitleCues = new ArrayList<>();
    private String subtitleId = "";
    private boolean subtitlesEnabled;
    private boolean mutePlayback;
    private AlertDialog reportDialog;
    private final List<AlertDialog> activeDialogs = new ArrayList<>();
    private final Set<String> prepareFailedIds = new HashSet<>();
    private long suppressPlaybackKeysUntil;
    private FrameLayout homeLayer;
    private FrameLayout pinOverlay;
    private TextView pinDots;
    private TextView pinError;
    private Button pinFirstKey;
    private final StringBuilder pinEntry = new StringBuilder();
    private Runnable pinAction;
    private DevicePolicyManager devicePolicy;
    private ComponentName adminComponent;
    private boolean kioskPromptShown;
    private static volatile long systemFlowUntil;

    private final Runnable recommendRetry = this::retryRecommendation;

    private final AudioManager.OnAudioFocusChangeListener focusListener =
        new AudioManager.OnAudioFocusChangeListener() {
            @Override
            public void onAudioFocusChange(int focusChange) {
                switch (focusChange) {
                    case AudioManager.AUDIOFOCUS_GAIN:
                        if (resumeOnFocusGain) {
                            resumeOnFocusGain = false;
                            wantsPlayback = true;
                            if (foreground) {
                                applyPlaybackState();
                            }
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS:
                        if (!prepared) {
                            resumeOnFocusGain = wantsPlayback;
                            break;
                        }
                        pauseForFocusLoss(false);
                        abandonAudioFocus();
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        pauseForFocusLoss(true);
                        break;
                    default:
                        break;
                }
            }
        };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                handler.post(() -> {
                    if (!wantsPlayback) {
                        return;
                    }
                    wantsPlayback = false;
                    applyPlaybackState();
                    showBadge(getString(R.string.badge_paused));
                });
            }
        }
    };

    private final Runnable hideOverlay = () -> {
        if (overlay != null) {
            overlay.setVisibility(View.GONE);
        }
    };

    private final Runnable hideSeekBadge = () -> {
        if (seekBadge != null) {
            seekBadge.setVisibility(View.GONE);
        }
    };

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
                showBadge(getString(R.string.sleep_done));
                if (status != null) {
                    status.setText(statusText());
                }
                reportTvState(true);
                return;
            }
            if (remaining <= 60000 && !sleepWarned) {
                sleepWarned = true;
                showBadge(getString(R.string.sleep_warning));
            }
            if (status != null) {
                status.setText(statusText());
            }
            handler.postDelayed(this, 1000);
        }
    };

    private final Runnable updateProgress = new Runnable() {
        @Override
        public void run() {
            if (!foreground || !prepared || !wantsPlayback) {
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
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final Runnable stateTick = new Runnable() {
        @Override
        public void run() {
            if (!foreground) {
                return;
            }
            reportTvState(false);
            handler.postDelayed(this, 5000);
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
                downloadWorker.execute(currentCache::removeIncomplete);
                fillCache();
            }
            handler.postDelayed(this, CACHE_CLEANUP_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        CrashLogger.install(this);
        devicePolicy = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        adminComponent = new ComponentName(this, FamilyDeviceAdmin.class);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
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
        dailyGoalDayStart = dayStartMillis();
        String address = prefs.getString(SERVER_ADDRESS, getPackageName().endsWith(".preview")
            ? "http://127.0.0.1:18788" : DEFAULT_SERVER);
        if (getPackageName().endsWith(".test") && getIntent().getBooleanExtra("smoke", false)) {
            address = "http://127.0.0.1:18787";
            mutePlayback = true;
            homePending = true;
        }
        try {
            address = ServerApi.normalize(address);
        } catch (IllegalArgumentException error) {
            address = DEFAULT_SERVER;
        }
        api = new ServerApi(address, deviceId(), deviceKey(address));
        cache = createCache();
        downloadWorker.execute(cache::removeIncomplete);
        updater = new AppUpdater(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        setupMediaSession();
        buildPlayer();
        setupVideo();
        hideSystemBars();
        applyKioskPolicy();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        registerNoisyReceiver();
        hideSystemBars();
        if (updater != null) {
            updater.resume();
            updater.check(false);
        }
        if (cache != null) {
            downloadWorker.execute(cache::removeIncomplete);
        }
        if (mediaSession != null && prepared) {
            mediaSession.setActive(true);
        }
        if (prepared && wantsPlayback) {
            video.start();
            handler.post(updateProgress);
        } else if (!prepared && currentId != null && !downloading && !failed) {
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

    private void applyLaunchOptions(Intent intent) {
        if (intent == null || prefs == null) {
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
            target = ServerApi.normalize(
                prefs.getString(SERVER_ADDRESS, previousServer));
        } catch (IllegalArgumentException ignored) {
        }
        if (!previousServer.equals(target)) {
            resetServer(target);
        }
    }

    @Override
    protected void onStop() {
        foreground = false;
        handler.removeCallbacks(poll);
        handler.removeCallbacks(stateTick);
        handler.removeCallbacks(hideOverlay);
        handler.removeCallbacks(updateProgress);
        handler.removeCallbacks(sleepTick);
        handler.removeCallbacks(cacheCleanup);
        handler.removeCallbacks(scheduleRecheck);
        if (prepared) {
            reportProgress(true);
            video.pause();
        }
        reportTvState(true);
        if (audioManager != null) {
            abandonAudioFocus();
        }
        if (noisyRegistered) {
            unregisterReceiver(noisyReceiver);
            noisyRegistered = false;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
        }
        eventsRunning = false;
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
            video.stopPlayback();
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
        apiWorker.shutdownNow();
        downloadWorker.shutdownNow();
        prepareWorker.shutdownNow();
        eventWorker.shutdownNow();
        recommendWorker.shutdownNow();
        imageWorker.shutdownNow();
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
        if (isPinShowing()) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                int digit = pinDigitForKey(keyCode);
                if (digit >= 0) {
                    appendPinDigit(digit);
                    return true;
                }
            }
            return super.dispatchKeyEvent(event);
        }
        if (isDialogShowing()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                    || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return super.dispatchKeyEvent(event);
            }
            // A visible dialog owns every key. Forwarding also covers dialogs
            // that lost input focus, so the player never receives their keys.
            AlertDialog dialog = activeDialogs.get(activeDialogs.size() - 1);
            if (dialog != null && dialog.isShowing()) {
                dialog.dispatchKeyEvent(event);
            }
            return true;
        }
        if (home != null) {
            if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) openMenu();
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
                // The down event went to a dialog or IME window and that window
                // closed before the up event arrived. Swallow the orphan up so it
                // cannot toggle playback or move focus behind the dialog.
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
        switch (event.getKeyCode()) {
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
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (event.getRepeatCount() == 0) {
                    previous(false);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (event.getRepeatCount() == 0) {
                    next(false);
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (event.getRepeatCount() == 0) {
                    openKidsHome();
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SEARCH:
                if (event.getRepeatCount() == 0) {
                    if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                        openMenu();
                    } else {
                        openSearch();
                    }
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
    public void onBackPressed() {
        if (isPinShowing()) {
            hidePinPad();
            return;
        }
        if (isDialogShowing()) {
            AlertDialog dialog = activeDialogs.get(activeDialogs.size() - 1);
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
                return;
            }
        }
        if (home == null) openKidsHome(); else openMenu();
    }

    boolean updatesLocked() {
        return false;
    }

    private boolean isDeviceOwner() {
        return devicePolicy != null && devicePolicy.isDeviceOwnerApp(getPackageName());
    }

    private void applyKioskPolicy() {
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
        if (getPackageName().endsWith(".test") || getPackageName().endsWith(".preview")) return;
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
        return manager != null && manager.isInLockTaskMode();
    }

    void unlockForSystemFlow() {
        kioskPromptShown = false;
        systemFlowUntil = SystemClock.elapsedRealtime() + 300000;
        try {
            stopLockTask();
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Lock task stop failed: " + error.getMessage());
        }
    }

    static boolean isSystemFlowAllowed() {
        return SystemClock.elapsedRealtime() < systemFlowUntil;
    }

    private String deviceId() {
        String id = prefs.getString(DEVICE_ID, "");
        if (id != null && id.matches("[A-Za-z0-9_-]{8,64}")) {
            return id;
        }
        id = UUID.randomUUID().toString().replace("-", "");
        prefs.edit().putString(DEVICE_ID, id).apply();
        return id;
    }

    private String deviceKey(String address) {
        String name = "pairKey." + ServerApi.normalize(address);
        String key = prefs.getString(name, "");
        if (key.isEmpty()) {
            key = UUID.randomUUID().toString();
            prefs.edit().putString(name, key).apply();
        }
        return key;
    }

    private String pairingCode() {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(api.deviceKey.getBytes("UTF-8"));
            return String.format("%02x%02x%02x",hash[0],hash[1],hash[2]);
        } catch (java.security.NoSuchAlgorithmException | java.io.UnsupportedEncodingException e) {
            return "";
        }
    }

    private String deviceName() {
        String name = prefs.getString(DEVICE_NAME, "").trim();
        return name.isEmpty() ? Build.MODEL : name;
    }

    private String appVersion() {
        try {
            return getPackageManager()
                .getPackageInfo(getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException error) {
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

    private void checkDailyGoal() {
        if (dailyGoalPause && dailyGoalMinutes > 0) {
            long left = dailyGoalMinutes * 60000L - todayWatchMs;
            if (left <= 0) {
                if (!scheduleBlocked) {
                    scheduleBlocked = true;
                    scheduleBlockReason = "daily_limit";
                    wantsPlayback = false;
                    closeHome();
                    reportProgress(true, true);
                    cancelCurrentWork();
                    prepared = false;
                    video.stopPlayback();
                    currentId = null;
                    playlist.clear();
                    homePending = true;
                    overlay.setVisibility(View.GONE);
                    showCenter(scheduleMessage(), false);
                    handler.postDelayed(scheduleRecheck, 10000);
                }
                return;
            }
            int mark = left <= 60000 ? 1 : left <= 300000 ? 5 : 0;
            if (mark != warnedAt && mark > 0 && prepared) showBadge("还可看 " + mark + " 分钟");
            warnedAt = mark;
            return;
        }
        long dayStart = dayStartMillis();
        if (dayStart != dailyGoalDayStart) {
            dailyGoalDayStart = dayStart;
            dailyGoalNotified = false;
        }
        if (dailyGoalMinutes <= 0 || todayWatchMs < dailyGoalMinutes * 60000L
                || dailyGoalNotified) {
            return;
        }
        dailyGoalNotified = true;
        if (dailyGoalPause && wantsPlayback && prepared) {
            wantsPlayback = false;
            applyPlaybackState();
            showBadge(getString(R.string.daily_goal_pause, dailyGoalMinutes));
        } else {
            showBadge(getString(R.string.daily_goal_reached, dailyGoalMinutes));
        }
        showOverlay();
        reportTvState(true);
    }

    private void loadSubtitles(String id, int generation) {
        if (api == null || id == null) {
            return;
        }
        subtitleCues.clear();
        subtitleId = id;
        if (subtitleView != null) {
            subtitleView.setText("");
            subtitleView.setVisibility(View.GONE);
        }
        final ServerApi currentApi = api;
        final String subtitleFor = id;
        apiWorker.execute(() -> {
            try {
                String text = currentApi.subtitle(subtitleFor);
                handler.post(() -> {
                    if (!foreground || generation != playGeneration
                            || !subtitleFor.equals(currentId)) {
                        return;
                    }
                    subtitleCues.clear();
                    subtitleCues.addAll(parseSubtitles(text));
                    updateSubtitle();
                });
            } catch (IOException error) {
                Log.w(TAG, "Subtitle load failed: " + error.getMessage());
            }
        });
    }

    private void updateSubtitle() {
        if (subtitleView == null) {
            return;
        }
        if (!subtitlesEnabled || !prepared || subtitleCues.isEmpty()
                || !currentId.equals(subtitleId)) {
            subtitleView.setVisibility(View.GONE);
            return;
        }
        int position = video.getCurrentPosition();
        String text = "";
        for (SubtitleCue cue : subtitleCues) {
            if (position >= cue.start && position <= cue.end) {
                text = cue.text;
                break;
            }
        }
        if (text.isEmpty()) {
            subtitleView.setVisibility(View.GONE);
        } else {
            subtitleView.setText(text);
            subtitleView.setVisibility(View.VISIBLE);
        }
    }

    private static List<SubtitleCue> parseSubtitles(String text) {
        List<SubtitleCue> cues = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) {
            return cues;
        }
        String[] blocks = text.replace("\r\n", "\n").split("\n\n+");
        for (String block : blocks) {
            String[] lines = block.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                int arrow = line.indexOf("-->");
                if (arrow < 0) {
                    continue;
                }
                long start = parseSubtitleTime(line.substring(0, arrow).trim());
                long end = parseSubtitleTime(line.substring(arrow + 3).trim());
                StringBuilder cueText = new StringBuilder();
                for (int j = i + 1; j < lines.length; j++) {
                    String part = lines[j].trim();
                    if (part.isEmpty()) {
                        break;
                    }
                    if (cueText.length() > 0) {
                        cueText.append("\n");
                    }
                    cueText.append(part);
                }
                if (start >= 0 && end > start && cueText.length() > 0) {
                    cues.add(new SubtitleCue(start, end, cueText.toString()));
                }
                break;
            }
        }
        if (cues.isEmpty() && !text.contains("-->")) {
            cues.add(new SubtitleCue(0, Long.MAX_VALUE, text.trim()));
        }
        return cues;
    }

    private static long parseSubtitleTime(String value) {
        try {
            String normalized = value.replace(',', '.');
            String[] parts = normalized.split(":");
            if (parts.length < 3) {
                return -1;
            }
            long hours = Long.parseLong(parts[0].trim());
            long minutes = Long.parseLong(parts[1].trim());
            String secondText = parts[2].trim();
            long seconds;
            long millis;
            int dot = secondText.indexOf('.');
            if (dot >= 0) {
                seconds = Long.parseLong(secondText.substring(0, dot));
                String fraction = secondText.substring(dot + 1);
                while (fraction.length() < 3) {
                    fraction += "0";
                }
                millis = Long.parseLong(fraction.substring(0, 3));
            } else {
                seconds = Long.parseLong(secondText);
                millis = 0;
            }
            return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis;
        } catch (RuntimeException error) {
            return -1;
        }
    }

    private void toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled;
        prefs.edit().putBoolean(SUBTITLES_ENABLED, subtitlesEnabled).apply();
        updateSubtitle();
        showBadge(getString(subtitlesEnabled
            ? R.string.subtitles_on : R.string.subtitles_off));
    }

    private void toggleMute() {
        mutePlayback = !mutePlayback;
        prefs.edit().putBoolean(MUTE_PLAYBACK, mutePlayback).apply();
        if (video != null) {
            video.setVolume(mutePlayback ? 0f : 1f);
        }
        showBadge(getString(mutePlayback ? R.string.mute_on : R.string.mute_off));
    }

    private void registerNoisyReceiver() {
        if (noisyRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
        noisyRegistered = true;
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
                handler.post(() -> next(false));
            }

            @Override
            public void onSkipToPrevious() {
                handler.post(() -> previous(false));
            }

            @Override
            public void onSeekTo(long position) {
                handler.post(() -> seekToPosition((int) position));
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
                KeyEvent event = mediaButtonEvent
                    .getParcelableExtra(Intent.EXTRA_KEY_EVENT);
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
        wantsPlayback = true;
        if (prepared) {
            applyPlaybackState();
        } else if (!downloading) {
            retryCurrent();
        }
    }

    private void mediaPause() {
        wantsPlayback = false;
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
        showBadge(formatTime(target));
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
                prepared && wantsPlayback ? 1f : 0f)
            .build());
    }

    private void startEvents() {
        eventsRunning = true;
        final int generation = ++eventGeneration;
        final ServerApi currentApi = api;
        eventWorker.execute(() -> {
            while (eventsRunning && generation == eventGeneration && currentApi == api) {
                try {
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
                            // Status changes are reflected by the periodic poll.
                        }

                        @Override
                        public void onCommand(String action, String id, long value,
                                String deviceId) {
                            handler.post(() -> {
                                if (foreground) {
                                    handleCommand(action, id, value, deviceId);
                                }
                            });
                        }
                    }, () -> eventsRunning && generation == eventGeneration && currentApi == api);
                } catch (IOException error) {
                    if (eventsRunning && generation == eventGeneration) {
                        Log.w(TAG, "Event stream disconnected: " + error.getMessage());
                    }
                }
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

    private void buildPlayer() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(7, 15, 18));
        video = new VideoPlayerView(this);
        video.setFocusable(false);
        video.setPlaybackSpeed(playbackSpeed);
        video.setVolume(mutePlayback ? 0f : 1f);
        root.addView(video, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER));

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(26), dp(38), dp(26), dp(10));
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {0x00000000, 0x99000000, 0xE9111216}));
        root.addView(overlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM));

        status = addText(14, 0xFFF8D583);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title = addText(19, 0xFFFFFFFF);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detail = addText(14, 0xFFD2E0DB);
        detail.setVisibility(View.GONE);
        progress = new android.widget.SeekBar(this);
        progress.setFocusable(false);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFFF8D583));
        progress.setProgressBackgroundTintList(
            android.content.res.ColorStateList.valueOf(0x55F5F2E8));
        progress.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFFFFD665));
        progress.setPadding(0, dp(4), 0, dp(4));
        progress.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar bar, int value, boolean fromUser) {
                if (fromUser && prepared) {
                    showBadge(formatTime(value) + " / " + formatTime(video.getDuration()));
                }
            }
            @Override
            public void onStartTrackingTouch(android.widget.SeekBar bar) {
                userSeeking = true;
                handler.removeCallbacks(hideOverlay);
            }
            @Override
            public void onStopTrackingTouch(android.widget.SeekBar bar) {
                userSeeking = false;
                if (prepared) {
                    seekToPosition(bar.getProgress());
                }
                showOverlay();
            }
        });
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bar.setMargins(0, dp(8), 0, dp(6));
        overlay.addView(progress, bar);
        hint = addText(13, 0xFFAFC2BA);
        hint.setVisibility(View.GONE);

        LinearLayout quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams quickBarLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        quickBarLp.topMargin = dp(8);
        String[] quickLabels = {"返回选片", "快退10秒", "播放/暂停", "快进10秒", "下一集", "菜单"};
        for (int i = 0; i < quickLabels.length; i++) {
            final int actionIndex = i;
            TextView btn = new TextView(this);
            btn.setText(quickLabels[i]);
            btn.setTextSize(13);
            btn.setTextColor(i == 2 ? 0xFF14161B : 0xFFF5F7FA);
            btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(12), dp(6), dp(12), dp(6));
            GradientDrawable btnBg = new GradientDrawable();
            btnBg.setCornerRadius(dp(14));
            btnBg.setColor(i == 2 ? 0xFFFFD665 : 0x33FFFFFF);
            btn.setBackground(btnBg);
            if (i == 2) playPauseBtn = btn;
            btn.setOnClickListener(v -> {
                switch (actionIndex) {
                    case 0: openKidsHome(); break;
                    case 1: seekBy(-10000); break;
                    case 2: togglePlayback(); break;
                    case 3: seekBy(10000); break;
                    case 4: next(false); break;
                    case 5: openMenu(); break;
                    default: break;
                }
            });
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) btnLp.leftMargin = dp(8);
            quickBar.addView(btn, btnLp);
        }
        overlay.addView(quickBar, quickBarLp);

        center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(40), dp(32), dp(40), dp(32));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xCC0B191C);
        background.setCornerRadius(dp(20));
        background.setStroke(dp(1), 0x33F5F2E8);
        center.setBackground(background);
        centerProgress = new ProgressBar(this);
        centerProgress.setIndeterminateTintList(
            android.content.res.ColorStateList.valueOf(0xFFF8D583));
        LinearLayout.LayoutParams spinner = new LinearLayout.LayoutParams(dp(38), dp(38));
        spinner.gravity = Gravity.CENTER_HORIZONTAL;
        center.addView(centerProgress, spinner);
        centerText = new TextView(this);
        centerText.setTextSize(18);
        centerText.setTextColor(0xFFF5F2E8);
        centerText.setGravity(Gravity.CENTER);
        centerText.setPadding(0, dp(14), 0, 0);
        center.addView(centerText, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(center, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER));
        center.setVisibility(View.GONE);

        seekBadge = new TextView(this);
        seekBadge.setTextSize(18);
        seekBadge.setTextColor(0xFFF5F2E8);
        seekBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        seekBadge.setGravity(Gravity.CENTER);
        seekBadge.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable badgeBackground = new GradientDrawable();
        badgeBackground.setColor(0xCC0B191C);
        badgeBackground.setCornerRadius(dp(14));
        badgeBackground.setStroke(dp(1), 0x33F5F2E8);
        seekBadge.setBackground(badgeBackground);
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        badgeParams.topMargin = dp(40);
        seekBadge.setVisibility(View.GONE);
        root.addView(seekBadge, badgeParams);

        subtitleView = new TextView(this);
        subtitleView.setTextSize(20);
        subtitleView.setTextColor(0xFFF5F2E8);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setMaxLines(3);
        subtitleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subtitleView.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable subtitleBackground = new GradientDrawable();
        subtitleBackground.setColor(0xB30B1210);
        subtitleBackground.setCornerRadius(dp(10));
        subtitleView.setBackground(subtitleBackground);
        FrameLayout.LayoutParams subtitleParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        subtitleParams.bottomMargin = dp(190);
        subtitleParams.leftMargin = dp(48);
        subtitleParams.rightMargin = dp(48);
        subtitleView.setVisibility(View.GONE);
        root.addView(subtitleView, subtitleParams);

        // Keep home below the PIN pad even when a playlist refresh rebuilds it.
        homeLayer = new FrameLayout(this);
        root.addView(homeLayer, new FrameLayout.LayoutParams(-1, -1));
        buildPinPad(root);
        root.setOnClickListener(view -> togglePlayback());
        setContentView(root);
    }

    private void buildPinPad(FrameLayout root) {
        pinOverlay = new FrameLayout(this);
        pinOverlay.setBackgroundColor(0xB30B1210);
        pinOverlay.setClickable(true);
        pinOverlay.setVisibility(View.GONE);
        root.addView(pinOverlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(20), dp(12), dp(20), dp(10));
        GradientDrawable cardBackground = new GradientDrawable();
        cardBackground.setColor(0xF20B191C);
        cardBackground.setCornerRadius(dp(20));
        cardBackground.setStroke(dp(1), 0x33F5F2E8);
        card.setBackground(cardBackground);
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
            dp(440), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        pinOverlay.addView(card, cardParams);

        TextView title = new TextView(this);
        title.setText(R.string.parent_settings);
        title.setTextSize(17);
        title.setTextColor(0xFFF5F2E8);
        title.setGravity(Gravity.CENTER);
        card.addView(title, matchWrap());

        TextView message = new TextView(this);
        message.setText(R.string.parent_pin_message);
        message.setTextSize(12);
        message.setTextColor(0xFFAFC2BA);
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams messageParams = matchWrap();
        messageParams.topMargin = dp(3);
        card.addView(message, messageParams);

        pinDots = new TextView(this);
        pinDots.setTextSize(20);
        pinDots.setTextColor(0xFFF8D583);
        pinDots.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dotsParams = matchWrap();
        dotsParams.topMargin = dp(6);
        card.addView(pinDots, dotsParams);

        pinError = new TextView(this);
        pinError.setTextSize(12);
        pinError.setTextColor(0xFFF2A6A0);
        pinError.setGravity(Gravity.CENTER);
        pinError.setVisibility(View.GONE);
        card.addView(pinError, matchWrap());

        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9",
            "0", "clear", "ok"};
        for (int row = 0; row < 3; row++) {
            LinearLayout keyRow = new LinearLayout(this);
            keyRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowParams = matchWrap();
            rowParams.topMargin = dp(5);
            card.addView(keyRow, rowParams);
            for (int col = 0; col < 4; col++) {
                String key = keys[row * 4 + col];
                Button button = new Button(this);
                button.setAllCaps(false);
                button.setMinWidth(0);
                button.setMinHeight(dp(44));
                button.setPadding(0, 0, 0, 0);
                button.setBackground(pinKeyBackground());
                button.setBackgroundTintList(null);
                button.setTextColor(pinKeyTextColor());
                if ("clear".equals(key)) {
                    button.setText(R.string.pin_clear);
                    button.setTextSize(14);
                    button.setOnClickListener(view -> {
                        pinEntry.setLength(0);
                        renderPinEntry();
                    });
                } else if ("ok".equals(key)) {
                    button.setText(R.string.confirm);
                    button.setTextSize(14);
                    button.setOnClickListener(view -> submitPinEntry());
                } else {
                    button.setText(key);
                    button.setTextSize(18);
                    button.setOnClickListener(view ->
                        appendPinDigit(key.charAt(0) - '0'));
                    if (pinFirstKey == null) {
                        pinFirstKey = button;
                    }
                }
                LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(
                    0, dp(44), 1f);
                keyParams.setMargins(dp(3), 0, dp(3), 0);
                keyRow.addView(button, keyParams);
            }
        }

        Button cancel = new Button(this);
        cancel.setAllCaps(false);
        cancel.setText(R.string.cancel);
        cancel.setTextSize(14);
        cancel.setMinHeight(dp(36));
        cancel.setBackground(pinKeyBackground());
        cancel.setBackgroundTintList(null);
        cancel.setTextColor(pinKeyTextColor());
        cancel.setOnClickListener(view -> hidePinPad());
        LinearLayout.LayoutParams cancelParams = matchWrap();
        cancelParams.topMargin = dp(6);
        card.addView(cancel, cancelParams);
    }

    private StateListDrawable pinKeyBackground() {
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(0xFF16231E);
        normal.setCornerRadius(dp(10));
        normal.setStroke(dp(1), 0x1AF5F2E8);
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0xFFF8D583);
        focused.setCornerRadius(dp(10));
        focused.setStroke(dp(2), 0xFFF8D583);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[] {android.R.attr.state_pressed}, focused);
        background.addState(new int[] {android.R.attr.state_focused}, focused);
        background.addState(new int[0], normal);
        return background;
    }

    private ColorStateList pinKeyTextColor() {
        int[][] states = {
            {android.R.attr.state_pressed},
            {android.R.attr.state_focused},
            {}
        };
        int[] colors = {0xFF0B191C, 0xFF0B191C, 0xFFF5F2E8};
        return new ColorStateList(states, colors);
    }

    private TextView addText(int size, int color) {
        TextView text = new TextView(this);
        text.setTextSize(size);
        text.setTextColor(color);
        overlay.addView(text);
        return text;
    }

    private void setupVideo() {
        video.setOnPreparedListener(player -> {
            if (currentId == null) {
                return;
            }
            prepared = true;
            failed = false;
            pendingSeek = -1;
            hideCenter();
            if (mediaSession != null) {
                mediaSession.setActive(true);
            }
            ServerApi.PlaylistItem item = currentItem();
            if (item != null && item.position > RESUME_MIN_POSITION_MS) {
                int duration = video.getDuration();
                if (duration <= 0 || item.position < duration - RESUME_MIN_POSITION_MS) {
                    video.seekTo((int) item.position);
                    showBadge(getString(R.string.resume_badge,
                        formatTime((int) item.position)));
                }
            }
            applyPlaybackState();
            reportTvState(true);
            if (localPlayback) {
                fillCache();
            }
        });
        video.setOnCompletionListener(player -> {
            if (failed || currentId == null) {
                return;
            }
            String completed = currentId;
            prepared = false;
            pendingSeek = -1;
            overlay.removeCallbacks(updateProgress);
            updateMediaSession();
            ServerApi.PlaylistItem item = findItem(completed);
            if (item != null) {
                item.position = 0;
                item.played = true;
                item.completedAt = System.currentTimeMillis();
                cache.sync(playlist);
            }
            reportCompletion(completed, video.getDuration());
            reportPosition(completed, 0);
            refreshPlaylist();
            currentId = null;
            wantsPlayback = false;
            cache.pin(null);
            openKidsHome();
            openPostWatchChallenge(completed, item);
        });
        video.setOnErrorListener((player, what, extra) -> {
            if (currentId == null) {
                return true;
            }
            prepared = false;
            failed = true;
            overlay.removeCallbacks(updateProgress);
            updateMediaSession();
            Log.e(TAG, "Playback error " + what + "/" + extra + " for " + currentId);
            if (directPlayback) {
                fallbackToServer();
                return true;
            }
            if (localPlayback) {
                cache.remove(currentId);
                fallbackToServer();
                return true;
            }
            showCenter(getString(R.string.play_error, what, extra), false);
            showOverlay();
            return true;
        });
    }

    private void togglePlayback() {
        if (downloading || isDialogShowing() || isPinShowing()
                || SystemClock.uptimeMillis() < suppressPlaybackKeysUntil) {
            return;
        }
        if (scheduleBlocked) {
            if ("pairing".equals(scheduleBlockReason)) refreshPlaylist();
            else extendSchedule();
            return;
        }
        if (failed || !prepared) {
            retryCurrent();
            return;
        }
        wantsPlayback = !wantsPlayback;
        if (!wantsPlayback) {
            reportProgress(true);
        }
        applyPlaybackState();
        showBadge(getString(wantsPlayback ? R.string.badge_resumed : R.string.badge_paused));
    }

    private void retryCurrent() {
        prepareFailures = 0;
        if (currentId == null) {
            next(false);
            return;
        }
        prepareFailedIds.remove(currentId);
        int index = indexOf(currentId);
        if (index >= 0) {
            play(index);
        } else {
            next(false);
        }
    }

    private void applyPlaybackState() {
        if (scheduleBlocked || home != null) wantsPlayback = false;
        overlay.removeCallbacks(updateProgress);
        if (prepared && foreground) {
            if (wantsPlayback) {
                if (requestAudioFocus()) {
                    video.start();
                    handler.post(updateProgress);
                } else {
                    wantsPlayback = false;
                    video.pause();
                }
            } else {
                video.pause();
                abandonAudioFocus();
            }
        }
        updateMediaSession();
        showOverlay();
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) {
            return false;
        }
        int result;
        if (Build.VERSION.SDK_INT >= 26) {
            if (audioFocusRequest == null) {
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                    .setOnAudioFocusChangeListener(focusListener, handler)
                    .setWillPauseWhenDucked(true)
                    .build();
            }
            result = audioManager.requestAudioFocus((AudioFocusRequest) audioFocusRequest);
        } else {
            result = audioManager.requestAudioFocus(focusListener,
                AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Audio focus was not granted: " + result);
            return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private void abandonAudioFocus() {
        if (audioManager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest((AudioFocusRequest) audioFocusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    private void pauseForFocusLoss(boolean transientLoss) {
        resumeOnFocusGain = transientLoss && wantsPlayback;
        if (!wantsPlayback) {
            return;
        }
        wantsPlayback = false;
        if (prepared) {
            video.pause();
            handler.removeCallbacks(updateProgress);
            reportProgress(true);
        }
        showBadge(getString(R.string.badge_paused));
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
            showBadge(getString(R.string.seek_start));
        } else if (destination == end && base >= end && step > 0) {
            showBadge(getString(R.string.seek_end));
        } else {
            String direction = step < 0
                ? getString(R.string.seek_back, Math.abs(step) / 1000)
                : getString(R.string.seek_forward, step / 1000);
            showBadge(direction + "  " + formatTime(destination) + " / " + formatTime(duration));
        }
        showOverlay();
    }

    private void showBadge(CharSequence text) {
        if (seekBadge == null) {
            return;
        }
        seekBadge.setText(text);
        seekBadge.setVisibility(View.VISIBLE);
        seekBadge.removeCallbacks(hideSeekBadge);
        seekBadge.postDelayed(hideSeekBadge, 1400);
    }

    private void next(boolean automatic) {
        if (!automatic && currentId != null && prepared) reportSkip(currentId);
        openKidsHome();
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
        apiWorker.execute(() -> {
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
        apiWorker.execute(() -> {
            try {
                currentApi.playbackEvent(id, "complete");
            } catch (IOException error) {
                Log.w(TAG, "Completion event failed: " + error.getMessage());
                if (duration > 1000) {
                    try {
                        currentApi.reportProgress(id, duration - 1000, duration, 0);
                    } catch (IOException ignored) {
                        // The next progress report will retry the completion.
                    }
                }
            }
        });
    }

    private void previous(boolean automatic) {
        openKidsHome();
    }

    private void handleCommand(String action, String id, long value, String deviceId) {
        if (action == null) {
            return;
        }
        if (deviceId != null && !deviceId.isEmpty() && !deviceId.equals(deviceId())) {
            return;
        }
        switch (action) {
            case "toggle":
                togglePlayback();
                break;
            case "play":
                mediaPlay();
                break;
            case "pause":
                mediaPause();
                break;
            case "next":
                next(false);
                break;
            case "previous":
                previous(false);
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
                playItem(id);
                break;
            case "setSleepTimer":
                setSleepTimer((int) Math.max(0, Math.min(180, value)));
                break;
            default:
                break;
        }
    }

    private void playItem(String id) {
        prepareFailures = 0;
        prepareFailedIds.remove(id);
        int index = indexOf(id);
        if (index >= 0) {
            if (currentId != null && !currentId.equals(id)) {
                reportSkip(currentId);
            }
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
        showBadge(getString(R.string.volume_badge, current, max));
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
        showTracked(new AlertDialog.Builder(this)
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
        showBadge(getString(R.string.speed_badge, speed));
        showOverlay();
    }

    private void openLoopDialog() {
        String now = prepared ? formatTime(video.getCurrentPosition()) : "00:00";
        String[] labels = {
            getString(R.string.ab_set_a, now),
            getString(R.string.ab_set_b, now),
            getString(R.string.ab_clear)
        };
        showTracked(new AlertDialog.Builder(this)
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
        showBadge(getString(R.string.ab_a_set, formatTime(loopA)));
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
        showBadge(getString(R.string.ab_b_set, formatTime(loopB)));
        showOverlay();
    }

    private void clearLoop(boolean announce) {
        loopA = -1;
        loopB = -1;
        if (announce) {
            showBadge(getString(R.string.ab_cleared));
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
        showBadge(getString(R.string.ab_looping, formatTime(loopA), formatTime(loopB)));
    }

    private void fallbackToServer() {
        directPlayback = false;
        final int generation = playGeneration;
        handler.post(() -> {
            if (foreground && generation == playGeneration && currentId != null && home == null)
                play(indexOf(currentId), false);
        });
    }

    private void play(int index) {
        play(index, true);
    }

    private void play(int index, boolean allowDirect) {
        if (scheduleBlocked) return;
        if (index < 0 || index >= playlist.size()) {
            return;
        }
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
        boolean hasLocalHit = allowDirect && currentCache != null && currentCache.contains(item.id);
        showCenter(hasLocalHit ? "本地秒播准备中" : getString(R.string.download_waiting), true);
        renderOverlay();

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
                    File hit = allowDirect ? currentCache.find(item.id) : null;
                    // Even a local file needs a fresh schedule and parental approval check.
                    address = currentApi.prepare(item.id, call, allowDirect && hit == null);
                    if (hit != null && hit.isFile()) {
                        address = Uri.fromFile(hit).toString();
                        Log.i(TAG, "Playing cached video " + item.id);
                    }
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
                        showBadge("本地秒播");
                    }
                    startVideo(Uri.parse(mediaAddress));
                } else {
                    handlePrepareFailure(item, failureMessage);
                }
            });
        });
    }

    private void handlePrepareFailure(ServerApi.PlaylistItem item, String message) {
        prepareFailures++;
        if (prepareFailures < MAX_PREPARE_FAILURES) {
            failed = false;
            showBadge(getString(R.string.prepare_retry_next));
            // A prepare failure is usually a network or server hiccup, not a
            // choice by the child. Keep it out of this session without hiding
            // the video from the family for the skip cooldown.
            prepareFailedIds.add(item.id);
            final String failedId = item.id;
            handler.postDelayed(() -> {
                if (foreground && failedId.equals(currentId)) {
                    next(true);
                }
            }, 600);
            return;
        }
        failed = true;
        showCenter(getString(R.string.download_failed_limit, MAX_PREPARE_FAILURES), false);
        renderOverlay();
    }

    private void startVideo(Uri uri) {
        prepared = false;
        hideCenter();
        localPlayback = "file".equals(uri.getScheme());
        try {
            java.util.Map<String,String> headers = new java.util.HashMap<>();
            headers.put("X-Device-Id", deviceId());
            headers.put("X-Device-Key", api.deviceKey);
            video.setVideoURI(uri, directPlayback || localPlayback ? null : headers);
            renderOverlay();
        } catch (RuntimeException error) {
            failed = true;
            if (directPlayback) {
                fallbackToServer();
                return;
            }
            Log.e(TAG, "Could not open media for " + currentId);
            showCenter(R.string.failed, false);
            renderOverlay();
        }
    }

    private void cancelCurrentWork() {
        downloading = false;
        if (prepareCall != null) {
            prepareCall.cancel();
            prepareCall = null;
        }
    }

    private void refreshPlaylist() {
        if (refreshing) {
            refreshAgain = true;
            return;
        }
        refreshing = true;
        final int request = ++refreshGeneration;
        if (currentId == null && !downloading && home == null && !scheduleBlocked) {
            showCenter(R.string.connecting, true);
        }
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        apiWorker.execute(() -> {
            ServerApi.PlaylistData data;
            try {
                data = currentApi.playlist();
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
                    if (scheduleBlocked) {
                        showCenter(scheduleMessage(), false);
                        return;
                    }
                    if (dailyGoalPause && dailyGoalMinutes > 0) {
                        wantsPlayback = false;
                        applyPlaybackState();
                        closeHome();
                        cancelCurrentWork();
                        video.stopPlayback();
                        prepared = false;
                        currentId = null;
                        playlist.clear();
                        homePending = true;
                    }
                    renderOverlay();
                    if (currentId == null) {
                        showCenter(R.string.server_unreachable, false);
                    }
                });
                return;
            }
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
                if (data.blocked) {
                    closeHome();
                    homePending = true;
                    wantsPlayback = false;
                    reportProgress(true, true);
                    overlay.setVisibility(View.GONE);
                    scheduleBlocked = true;
                    scheduleBlockReason = data.blockReason;
                    scheduleNextAllowedAt = data.scheduleNextAllowedAt;
                    cancelCurrentWork();
                    prepared = false;
                    video.stopPlayback();
                    currentId = null;
                    playlist.clear();
                    handler.removeCallbacks(scheduleRecheck);
                    handler.postDelayed(scheduleRecheck, 10000);
                    showCenter(scheduleMessage(), false);
                    renderOverlay();
                    reportTvState(true);
                    return;
                }
                scheduleBlocked = false;
                handler.removeCallbacks(scheduleRecheck);
                playlist.clear();
                playlist.addAll(data.items);
                emptyLibrary = data.emptyLibrary;
                cache.sync(playlist);
                downloadWorker.execute(cache::removeIncomplete);
                fillCache();
                long day = dayStartMillis();
                if (dailyGoalDayStart != day) {
                    dailyGoalDayStart = day;
                    dailyGoalNotified = false;
                    todayWatchMs = 0;
                }
                todayWatchMs = Math.max(Math.max(todayWatchMs, usedToday()), data.todayWatchMs + pendingWatchMs);
                dailyGoalMinutes = data.dailyGoalMinutes;
                dailyGoalPause = data.dailyGoalPause;
                if (data.scheduleAdvisory && !scheduleAdvisoryShown) {
                    scheduleAdvisoryShown = true;
                    showBadge(getString(R.string.schedule_advisory));
                }
                boolean currentGone = currentId != null && indexOf(currentId) < 0;
                if (currentGone) {
                    cancelCurrentWork();
                    prepared = false;
                    video.stopPlayback();
                    currentId = null;
                    openKidsHome();
                } else if (home != null) {
                    if (!homeSnapshot.equals(homeSignature())) openKidsHome();
                } else if (currentId == null && !downloading) {
                    homePending = false;
                    hideCenter();
                    openKidsHome();
                } else {
                    renderOverlay();
                }
                checkDailyGoal();
            });
        });
    }

    private void playNextNew() {
        if (playlist.isEmpty()) {
            showWaiting();
            return;
        }
        int index = -1;
        if (lastPlayedId == null) {
            index = 0;
        } else {
            int previousIndex = indexOf(lastPlayedId);
            if (previousIndex >= 0) {
                index = previousIndex + 1;
            } else {
                for (int i = 0; i < playlist.size(); i++) {
                    if (playlist.get(i).addedAt > lastPlayedAddedAt) {
                        index = i;
                        break;
                    }
                }
                if (index < 0) {
                    // The server hides watched items, so the last played entry can
                    // disappear. Start from the first remaining item instead of
                    // waiting forever for an item added later than it.
                    index = 0;
                }
            }
        }
        if (index < 0 || index >= playlist.size()) {
            index = 0;
        }
        int playable = nextPlayableIndex(index);
        if (playable < 0) {
            playable = nextPlayableIndex(0);
        }
        if (playable >= 0) {
            index = playable;
        }
        play(index);
    }

    private void showEmpty() {
        showWaiting();
    }

    private void showWaiting() {
        if (scheduleBlocked) {
            showCenter(scheduleMessage(), false);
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
            showCenter(R.string.waiting, false);
        }
    }

    private CharSequence scheduleMessage() {
        if ("pairing".equals(scheduleBlockReason)) return "等待家长配对   " + pairingCode();
        if ("daily_limit".equals(scheduleBlockReason)) return "今天的观看时间用完了，按确认键申请加时";
        String base;
        if ("bedtime".equals(scheduleBlockReason)) {
            base = getString(R.string.schedule_bedtime);
        } else {
            String next = scheduleNextAllowedAt > 0
                ? android.text.format.DateFormat
                    .format("HH:mm", scheduleNextAllowedAt).toString()
                : "";
            base = getString(R.string.schedule_blocked, next);
        }
        String hint = "按确认键向家长申请加时";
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
        showCenter(R.string.schedule_unlocking, true);
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        apiWorker.execute(() -> {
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
                    showCenter(scheduleMessage(), false);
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
        if (scheduleBlocked) {
            showCenter(scheduleMessage(), false);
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
            showCenter(R.string.waiting, false);
            return;
        }
        lastRecommendAt = now;
        recommendInFlight = true;
        showCenter(R.string.recommend_loading, true);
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
                // The loading overlay is shared with playback status messages, so it
                // must be cleared even when this request became stale or the app is
                // in the background. Otherwise it stays on screen forever.
                hideCenter();
                if (!foreground || generation != serverGeneration) {
                    return;
                }
                if (result != null && result.added > 0) {
                    showBadge(getString(R.string.recommend_added, result.added));
                    refreshPlaylist();
                    return;
                }
                if (result != null && "disabled".equals(result.reason)) {
                    showCenter(R.string.recommend_disabled, false);
                    return;
                }
                if (playlist.isEmpty()) {
                    showCenter(R.string.waiting, false);
                    scheduleRecommendRetry();
                } else {
                    // A failed manual recommendation must not claim that the queue
                    // is exhausted while a video is still playing.
                    showBadge(getString(R.string.recommend_none));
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
        overlay.setVisibility(View.VISIBLE);
        overlay.removeCallbacks(hideOverlay);
        if (prepared && wantsPlayback) {
            overlay.postDelayed(hideOverlay, OVERLAY_DURATION_MS);
        }
    }

    private void refreshProgress() {
        ServerApi.PlaylistItem item = currentItem();
        int duration = prepared ? video.getDuration()
            : item != null ? item.duration * 1000 : 0;
        if (!userSeeking) {
            progress.setMax(Math.max(1, duration));
            progress.setProgress(prepared ? Math.max(0, video.getCurrentPosition()) : 0);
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
        if (lastWatchAt <= 0) {
            lastWatchAt = now;
        }
        long delta = now - lastWatchAt;
        lastWatchAt = now;
        if (wantsPlayback && foreground && video.isPlaying() && position != lastPositionMs
                && delta > 0 && delta <= 2000) {
            pendingWatchMs = Math.min(60000, pendingWatchMs + delta);
            todayWatchMs += delta;
            continuousWatchMs += delta;
            if (continuousWatchMs >= EYE_BREAK_INTERVAL_MS) {
                continuousWatchMs = 0L;
                triggerEyeBreak();
            }
        }
        lastPositionMs = position;
        if (!force) {
            checkDailyGoal();
            if (!prepared) return;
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
        final long watchMs = Math.min(60000, pendingWatchMs);
        if (dailyGoalPause && watchMs > 0 && dailyGoalDayStart == dayStartMillis()) {
            String key = budgetKey();
            prefs.edit().putLong(key+".day", dailyGoalDayStart).putLong(key, todayWatchMs).apply();
        }
        pendingWatchMs = 0;
        final ServerApi currentApi = api;
        progressInFlight++;
        apiWorker.execute(() -> {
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
                if (!success) pendingWatchMs = Math.min(60000, pendingWatchMs + watchMs);
                if (success && watchMs > 0) {
                    checkDailyGoal();
                }
            });
        });
    }

    private void reportPosition(String id, long position) {
        if (id == null || api == null) {
            return;
        }
        final long watchMs = Math.min(60000, pendingWatchMs);
        pendingWatchMs = 0;
        final ServerApi currentApi = api;
        apiWorker.execute(() -> {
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
        apiWorker.execute(() -> {
            try {
                currentApi.reportTvState(reportedId, reportedPosition,
                    reportedDuration, reportedPlaying, reportedTitle,
                    sleepRemainingSeconds(), reportedDeviceName,
                    reportedDeviceModel, reportedAppVersion);
            } catch (IOException error) {
                // The remote page shows the TV offline until the next report.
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
            title.setText(KidsHome.shortTitle(item.title));
        } else {
            title.setText(R.string.app_name);
            detail.setText("");
        }
        status.setText(statusText());
        if (playPauseBtn != null) {
            playPauseBtn.setText(wantsPlayback ? "暂停" : "播放");
        }
        hint.setText(failed ? R.string.retry
            : serverError ? R.string.server_unreachable : R.string.controls);
        updateMediaSession();
        reportTvState(false);
    }

    private String statusText() {
        String label;
        if (scheduleBlocked) {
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

    private String detailText(ServerApi.PlaylistItem item) {
        StringBuilder text = new StringBuilder();
        if (item.keyword != null && !item.keyword.isEmpty()) {
            text.append('#').append(item.keyword);
        }
        int index = indexOf(item.id);
        if (index >= 0) {
            if (text.length() > 0) {
                text.append(" · ");
            }
            text.append(getString(R.string.queue_position, index + 1, playlist.size()));
        }
        if (item.duration > 0) {
            if (text.length() > 0) {
                text.append(" · ");
            }
            text.append(formatTime(item.duration * 1000));
        }
        if (dailyGoalMinutes > 0) {
            text.append(" · ").append(getString(R.string.today_goal,
                (int) (todayWatchMs / 60000), dailyGoalMinutes));
        }
        return item.withProvider(text.toString());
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

    private void showCenter(int text, boolean spinner) {
        showCenter(getString(text), spinner);
    }

    private void showCenter(CharSequence text, boolean spinner) {
        centerText.setText(text);
        centerProgress.setVisibility(spinner ? View.VISIBLE : View.GONE);
        center.setVisibility(View.VISIBLE);
    }

    private void hideCenter() {
        center.setVisibility(View.GONE);
    }

    private void closeHome() {
        if (home == null) return;
        home.remember();
        homeLayer.removeView(home);
        home = null;
    }

    private String homeSignature() {
        StringBuilder key = new StringBuilder().append(dailyGoalMinutes).append(dailyGoalPause)
            .append(todayWatchMs / 60000).append(emptyLibrary);
        for (ServerApi.PlaylistItem item : playlist) {
            key.append('|').append(item.id).append(item.feedback).append(item.position).append(item.title)
                .append(item.topic).append(item.played).append(item.featured).append(item.cover)
                .append(item.channelKey).append(item.seriesKey);
        }
        return key.toString();
    }

    private void openKidsHome() {
        if (scheduleBlocked) return;
        if (!prepared && currentId != null) {
            ++playGeneration;
            cancelCurrentWork();
            video.stopPlayback();
            currentId = null;
            wantsPlayback = false;
        }
        if (prepared) {
            reportProgress(true);
            if (wantsPlayback) mediaPause();
        }
        View focus = home == null ? null : home.findFocus();
        if (focus != null && focus.getTag() instanceof String) focusedId = (String) focus.getTag();
        closeHome();
        hideCenter();
        overlay.setVisibility(View.GONE);
        long remaining = Math.max(0, dailyGoalMinutes * 60000L - todayWatchMs);
        String time = dailyGoalPause && dailyGoalMinutes > 0
            ? "还可看 " + ((remaining + 59999) / 60000) + " 分钟"
            : "今天已看 " + todayWatchMs / 60000 + " 分钟";
        List<ServerApi.PlaylistItem> list = new ArrayList<>(playlist);
        homeSnapshot = homeSignature();
        java.util.Collections.sort(list, (a,b) -> Boolean.compare(b.position > 0, a.position > 0));
        boolean modern = prefs.getBoolean("homeV2",true);
        home = new KidsHome(this, list, time, cacheStatusText(), focusedId, homePosition, modern, emptyLibrary, new KidsHome.Actions() {
            public void cover(ImageView view, ServerApi.PlaylistItem item) { loadCover(view, item); }
            public boolean cached(String id) { return cache != null && cache.contains(id); }
            public void select(String id) {
                ServerApi.PlaylistItem item = findItem(id);
                if (item == null) return;
                if (item.seriesKey.isEmpty() || modern && item.position > 0) {
                    confirmAndPlay(item);
                } else {
                    browseItems(item.seriesKey, "series");
                }
            }
            public void channels() { browseChannels(); }
            public void passport() { openPassport(); }
            public void cacheSettings() { openCacheSettings(); }
            public void browse(boolean favorites) {
                if (favorites) browseItems("我的收藏", "like");
                else browseTopics();
            }
            public void feedback(String id) { rateItem(id); }
            public void topic(String name) { browseItems(name,"topic"); }
            public void menu() { openMenu(); }
        });
        home.setClickable(true);
        homeLayer.addView(home, new FrameLayout.LayoutParams(-1, -1));
        fillCache();
    }

    private void confirmAndPlay(ServerApi.PlaylistItem item) {
        if (item == null) return;
        long remaining = Math.max(0, dailyGoalMinutes * 60000L - todayWatchMs);
        long itemLeft = item.duration > 0 ? Math.max(0, item.duration * 1000L - item.position) : 0;
        if (dailyGoalPause && dailyGoalMinutes > 0 && remaining > 0 && itemLeft > remaining + 60000L) {
            long remMin = Math.max(1, (remaining + 59999) / 60000);
            long vidMin = Math.max(1, (itemLeft + 59999) / 60000);
            showTracked(new AlertDialog.Builder(this)
                .setTitle("时间小约定")
                .setMessage("这集还需要大约 " + vidMin + " 分钟，今天还能看 " + remMin
                    + " 分钟。到点会自动帮你记好进度，明天接着看。要开始看这集吗？")
                .setPositiveButton("好的，开始看", (d, w) -> play(indexOf(item.id)))
                .setNegativeButton("换一集短一点的", null)
                .create(), null);
            return;
        }
        play(indexOf(item.id));
    }

    private void openPassport() {
        final ServerApi currentApi = api;
        if (currentApi == null) return;
        apiWorker.execute(() -> {
            org.json.JSONObject data = null;
            try {
                data = currentApi.fetchPassport();
            } catch (IOException ignored) {
            }
            final org.json.JSONObject passport = data;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                showTracked(PassportDialog.build(PlayerActivity.this, passport, null), null);
            });
        });
    }

    private void triggerEyeBreak() {
        runOnUiThread(() -> {
            if (isFinishing() || !prepared) return;
            final boolean wasPlaying = wantsPlayback;
            if (wasPlaying) mediaPause();
            showTracked(EyeBreakDialog.build(PlayerActivity.this, 90, () -> {
                if (wasPlaying && prepared && !scheduleBlocked) mediaPlay();
            }), null);
        });
    }

    private void openPostWatchChallenge(String completedId, ServerApi.PlaylistItem item) {
        final Runnable showFinishedMenu = () -> {
            if (isFinishing()) return;
            String next = nextEpisode(item);
            String[] options = next == null ? new String[]{"今天看到这里", "回到选片"}
                : new String[]{"今天看到这里", "回到选片", "播放下一集 · " + KidsHome.shortTitle(findItem(next).title)};
            showTracked(new AlertDialog.Builder(PlayerActivity.this).setTitle("这一集看完了")
                .setItems(options, (d, i) -> {
                    if (i == 0) exitToTvHomeSilently();
                    if (i == 2 && next != null && next.equals(nextEpisode(item))) play(indexOf(next));
                }).create(), null);
        };
        final ServerApi currentApi = api;
        if (currentApi == null || completedId == null) {
            showFinishedMenu.run();
            return;
        }
        apiWorker.execute(() -> {
            org.json.JSONObject challenge = null;
            try {
                challenge = currentApi.fetchChallenge(completedId);
            } catch (IOException ignored) {
            }
            final org.json.JSONObject loaded = challenge;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (loaded == null) {
                    showFinishedMenu.run();
                    return;
                }
                showTracked(ChallengeDialog.build(PlayerActivity.this, loaded, new ChallengeDialog.Listener() {
                    @Override
                    public void onSubmit(int selectedIndex, ChallengeDialog.ResultCallback cb) {
                        apiWorker.execute(() -> {
                            boolean correct = selectedIndex == loaded.optInt("answerIndex", 0);
                            int stars = 0;
                            String exp = loaded.optString("explanation", "");
                            String tip = loaded.optString("actionTip", "");
                            try {
                                org.json.JSONObject res = currentApi.answerChallenge(completedId, selectedIndex);
                                correct = res.optBoolean("correct", correct);
                                stars = res.optInt("starsAwarded", 0);
                                org.json.JSONObject ch = res.optJSONObject("challenge");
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
                        showFinishedMenu.run();
                    }
                }), null);
            });
        });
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
        Map<String, List<ServerApi.PlaylistItem>> grouped = new java.util.LinkedHashMap<>();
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
        showTracked(CategoryBrowserDialog.buildGroups(this, "探索专题",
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
        Map<String, List<ServerApi.PlaylistItem>> grouped = new java.util.LinkedHashMap<>();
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
        java.util.Collections.sort(entries, (a, b) -> {
            if (a.cachedCount != b.cachedCount) return Integer.compare(b.cachedCount, a.cachedCount);
            return Integer.compare(b.count, a.count);
        });
        showTracked(CategoryBrowserDialog.buildGroups(this, "频道",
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
                : item.title.toLowerCase(java.util.Locale.ROOT).contains(text.toLowerCase(java.util.Locale.ROOT));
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
            java.util.Collections.sort(matches, (a, b) -> Integer.compare(
                a.episode > 0 ? a.episode : Integer.MAX_VALUE, b.episode > 0 ? b.episode : Integer.MAX_VALUE));
        } else {
            // Put already-cached videos first inside category views for instant playback.
            java.util.Collections.sort(matches, (a, b) -> {
                boolean ac = cache != null && cache.contains(a.id);
                boolean bc = cache != null && cache.contains(b.id);
                if (ac != bc) return Boolean.compare(bc, ac);
                return Boolean.compare(a.played, b.played);
            });
        }
        String page = mode + ":" + text;
        String selectedId = listSelection.get(page);
        String title = channel ? (matches.get(0).author.isEmpty() ? text : matches.get(0).author)
            : episodes ? (matches.get(0).series.isEmpty() ? text : matches.get(0).series)
            : text;
        AlertDialog dialog = CategoryBrowserDialog.buildItems(this, title, matches, channel, episodes,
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
                @Override public void onLongPress(ServerApi.PlaylistItem item) {
                    rateItem(item.id);
                }
            });
        showTracked(dialog, null);
    }

    private void rateItem(String id) {
        ServerApi.PlaylistItem item = findItem(id);
        if (item == null) return;
        String[] values = {"like","hard","skip","clear"};
        String[] labels = {"喜欢并收藏","太难了","不感兴趣","清除反馈和收藏"};
        showTracked(new AlertDialog.Builder(this).setTitle(KidsHome.shortTitle(item.title))
            .setItems(labels, (d,i) -> {
                ServerApi service = api;
                apiWorker.execute(() -> {
                    try {
                        service.feedback(id, values[i]);
                        handler.post(() -> {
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
        String[] labels = {
            getString(R.string.home),
            getString(R.string.search),
            getString(R.string.queue),
            getString(R.string.cover_wall),
            getString(R.string.continue_watching),
            getString(R.string.watch_report),
            getString(R.string.playback_settings),
            getString(R.string.reload_queue),
            getString(R.string.recommend_now),
            getString(R.string.parent_settings),
            "收藏与反馈",
            prefs.getBoolean("homeV2",true) ? "切换到经典首页" : "切换到新版首页"
        };
        menuDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.menu_title)
            .setItems(labels, (dialog, which) -> {
                dialog.dismiss();
                handler.post(() -> {
                    switch (which) {
                        case 0: openKidsHome(); break;
                        case 1: openSearch(); break;
                        case 2: openQueue(); break;
                        case 3: openCoverWall(); break;
                        case 4: openHistory(); break;
                        case 5: openReport(); break;
                        case 6: openPlaybackSettings(); break;
                        case 7: refreshPlaylist(); break;
                        case 8: requestRecommendation("manual", true); break;
                        case 9: openParentGate(); break;
                        case 10: rateItem(currentId != null ? currentId :
                            playlist.isEmpty() ? null : playlist.get(0).id); break;
                        case 11:
                            prefs.edit().putBoolean("homeV2",!prefs.getBoolean("homeV2",true)).apply();
                            openKidsHome();
                            break;
                        default: break;
                    }
                });
            })
            .setNegativeButton(R.string.cancel, null)
            .create();
        showTracked(menuDialog, () -> menuDialog = null);
    }

    private void openParentGate() {
        askParentPin(this::openParentMenu);
    }

    private void askParentPin(Runnable action) {
        if (pinOverlay == null) {
            action.run();
            return;
        }
        pinEntry.setLength(0);
        pinAction = action;
        renderPinEntry();
        pinError.setVisibility(View.GONE);
        pinOverlay.setVisibility(View.VISIBLE);
        homeLayer.setDescendantFocusability(FrameLayout.FOCUS_BLOCK_DESCENDANTS);
        if (pinFirstKey != null) {
            pinFirstKey.requestFocus();
        }
    }

    private boolean isPinShowing() {
        return pinOverlay != null && pinOverlay.getVisibility() == View.VISIBLE;
    }

    private String parentPinValue() {
        String pin = prefs.getString(PARENT_PIN, DEFAULT_PARENT_PIN);
        if (pin == null || pin.isEmpty()) {
            pin = DEFAULT_PARENT_PIN;
        }
        return pin;
    }

    private void renderPinEntry() {
        int total = Math.max(4, Math.min(8, parentPinValue().length()));
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < total; i++) {
            if (i > 0) {
                dots.append(' ');
            }
            dots.append(i < pinEntry.length() ? '●' : '○');
        }
        pinDots.setText(dots);
    }

    private void appendPinDigit(int digit) {
        if (pinEntry.length() >= 8) {
            return;
        }
        pinError.setVisibility(View.GONE);
        pinEntry.append(digit);
        renderPinEntry();
        if (pinEntry.length() >= parentPinValue().length()) {
            submitPinEntry();
        }
    }

    private void submitPinEntry() {
        if (pinEntry.length() == 0) {
            pinError.setText(R.string.pin_empty);
            pinError.setVisibility(View.VISIBLE);
            return;
        }
        if (!parentPinMatches(pinEntry.toString())) {
            pinEntry.setLength(0);
            renderPinEntry();
            pinError.setText(R.string.parent_pin_wrong);
            pinError.setVisibility(View.VISIBLE);
            return;
        }
        Runnable action = pinAction;
        hidePinPad();
        if (action != null) {
            action.run();
        }
    }

    private void hidePinPad() {
        pinEntry.setLength(0);
        pinAction = null;
        if (pinOverlay != null) {
            homeLayer.setDescendantFocusability(FrameLayout.FOCUS_BEFORE_DESCENDANTS);
            pinOverlay.setVisibility(View.GONE);
        }
        if (pinError != null) {
            pinError.setVisibility(View.GONE);
        }
    }

    private int pinDigitForKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    private boolean parentPinMatches(String value) {
        return parentPinValue().equals(value == null ? "" : value.trim());
    }

    void runWithParentAccess(Runnable action) {
        askParentPin(action);
    }

    private void openParentMenu() {
        String[] labels = {
            getString(R.string.settings),
            getString(R.string.device_lock),
            getString(R.string.parent_exit_player),
            getString(R.string.update_check),
            getString(R.string.remove_current),
            getString(R.string.crash_log),
            getString(R.string.parent_change_pin),
            toggleLabel(R.string.parent_search_pin, SEARCH_PIN_REQUIRED, true)
        };
        showTracked(new AlertDialog.Builder(this)
            .setTitle(R.string.parent_settings)
            .setItems(labels, (dialog, which) -> {
                dialog.dismiss();
                handler.post(() -> {
                    switch (which) {
                        case 0: openSettings(); break;
                        case 1: openDeviceLock(); break;
                        case 2: confirmExitToTvHome(); break;
                        case 3: if (updater != null) updater.check(true); break;
                        case 4: confirmRemoveCurrent(); break;
                        case 5: openCrashLog(); break;
                        case 6: openChangeParentPin(); break;
                        case 7: togglePreference(R.string.parent_search_pin,
                            SEARCH_PIN_REQUIRED, true); break;
                        default: break;
                    }
                });
            })
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private String toggleLabel(int label, String key, boolean fallback) {
        boolean on = prefs.getBoolean(key, fallback);
        return getString(R.string.parent_toggle, getString(label),
            getString(on ? R.string.setting_on : R.string.setting_off));
    }

    private void togglePreference(int label, String key, boolean fallback) {
        boolean next = !prefs.getBoolean(key, fallback);
        prefs.edit().putBoolean(key, next).apply();
        toast(getString(R.string.parent_toggle, getString(label),
            getString(next ? R.string.setting_on : R.string.setting_off)));
    }

    private void confirmExitToTvHome() {
        showTracked(new AlertDialog.Builder(this)
            .setTitle(R.string.parent_exit_player)
            .setMessage(R.string.parent_exit_confirm)
            .setPositiveButton(R.string.parent_exit, (dialog, which) ->
                exitToTvHomeSilently())
            .setNegativeButton(R.string.cancel, null)
            .create(), null);
    }

    private void exitToTvHomeSilently() {
        prefs.edit().putBoolean(KioskState.EXIT_TO_TV, true).apply();
        // Keep the accessibility service from pulling the player back while the
        // parent uses the TV.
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
        Intent home = findTvHomeIntent();
        if (home == null) {
            return;
        }
        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(home);
        } catch (RuntimeException error) {
            Log.w(TAG, "TV home launch failed: " + error.getMessage());
        }
    }

    private Intent findTvHomeIntent() {
        PackageManager pm = getPackageManager();
        Intent coocaa = new Intent(COOCAA_HOME_ACTION);
        coocaa.addCategory(COOCAA_HOME_CATEGORY);
        Intent match = pickTvHome(pm.queryIntentActivities(coocaa, 0), coocaa);
        if (match != null) {
            return match;
        }

        Intent coocaaAlt = new Intent(COOCAA_HOME_ACTION_ALT);
        coocaaAlt.addCategory(COOCAA_HOME_CATEGORY_ALT);
        match = pickTvHome(pm.queryIntentActivities(coocaaAlt, 0), coocaaAlt);
        if (match != null) {
            return match;
        }

        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        match = pickTvHome(pm.queryIntentActivities(home, 0), home);
        if (match != null) {
            return match;
        }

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
            if (launch != null) {
                return launch;
            }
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
            // FallbackHome is a bare home; only use it when nothing else exists.
            if ("com.android.packageinstaller".equals(info.activityInfo.packageName)) {
                continue;
            }
            if (best == null || isBetterHome(best, info)) {
                best = info;
            }
        }
        if (best == null) {
            return null;
        }
        return new Intent(template)
            .setClassName(best.activityInfo.packageName, best.activityInfo.name);
    }

    private boolean isBetterHome(ResolveInfo current, ResolveInfo candidate) {
        int flags = candidate.activityInfo.applicationInfo.flags
            & ApplicationInfo.FLAG_SYSTEM;
        int currentFlags = current.activityInfo.applicationInfo.flags
            & ApplicationInfo.FLAG_SYSTEM;
        return currentFlags == 0 && flags != 0;
    }

    private boolean isUserLaunch(Intent intent) {
        if (intent == null) {
            return false;
        }
        Set<String> categories = intent.getCategories();
        return categories != null
            && (categories.contains(Intent.CATEGORY_LAUNCHER)
                || categories.contains(Intent.CATEGORY_LEANBACK_LAUNCHER));
    }

    private void openChangeParentPin() {
        EditText first = new EditText(this);
        first.setInputType(InputType.TYPE_CLASS_NUMBER
            | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        first.setHint(R.string.parent_new_pin);
        first.setSingleLine(true);
        EditText second = new EditText(this);
        second.setInputType(InputType.TYPE_CLASS_NUMBER
            | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        second.setHint(R.string.parent_confirm_pin);
        second.setSingleLine(true);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(24), dp(8), dp(24), 0);
        wrapper.addView(first, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        wrapper.addView(second, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(R.string.parent_change_pin)
            .setView(wrapper)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
        dialog.setOnShowListener(ignored -> {
            first.requestFocus();
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    String pin = first.getText().toString().trim();
                    String confirmation = second.getText().toString().trim();
                    if (pin.length() < 4 || pin.length() > 8) {
                        first.setError(getString(R.string.parent_pin_short));
                        return;
                    }
                    if (!pin.equals(confirmation)) {
                        second.setError(getString(R.string.parent_pin_mismatch));
                        return;
                    }
                    prefs.edit().putString(PARENT_PIN, pin).apply();
                    dialog.dismiss();
                    toast(R.string.parent_pin_saved);
                });
        });
        showTracked(dialog, null);
    }

    private void openDeviceLock() {
        boolean enabled = isKioskServiceEnabled();
        showTracked(new AlertDialog.Builder(this)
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
        return new VideoCache(new File(getNoBackupFilesDir(), "videos"),
            prefs.getInt("cacheGB", 5) * VideoCache.GB, api.base(), deviceId(), api.deviceKey);
    }

    private boolean unmetered() {
        android.net.ConnectivityManager network =
            (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        return network != null && network.getActiveNetwork() != null && !network.isActiveNetworkMetered();
    }

    private boolean isIdleForCaching() {
        if (!foreground || scheduleBlocked || playlist.isEmpty() || !unmetered()) return false;
        if (prefs != null && !prefs.getBoolean(IDLE_CACHE_ENABLED, true)) return false;
        // Idle when browsing home, paused, or playing an already-cached local video.
        return home != null || !wantsPlayback || (prepared && localPlayback);
    }

    private String cacheStatusText() {
        if (cache == null || playlist.isEmpty()) return "";
        int cached = cache.countCached(playlist);
        if (filling && cachingId != null) {
            return "闲时缓存中 · " + cached + "/" + playlist.size();
        }
        return cached > 0 ? "已缓存秒播 " + cached + "/" + playlist.size() : "闲时自动缓存";
    }

    private void updateHomeCacheStatus() {
        if (home != null) {
            home.updateCacheStatus(cacheStatusText());
        }
    }

    private void fillCache() {
        if (filling || !isIdleForCaching()) return;
        VideoCache store = cache;
        ServerApi service = api;
        if (store == null || service == null) return;
        List<ServerApi.PlaylistItem> items = new ArrayList<>(playlist);
        String playing = currentId;
        filling = true;
        updateHomeCacheStatus();
        downloadWorker.execute(() -> {
            String selected = null;
            boolean success = false;
            boolean yielded = false;
            try {
                if (store.stats().bytes >= store.limit * 95 / 100) return;
                List<ServerApi.PlaylistItem> queue = new ArrayList<>();
                Set<String> added = new HashSet<>();
                // 1. Favorites first
                for (ServerApi.PlaylistItem item : items) {
                    if ("like".equals(item.feedback) && added.add(item.id)) queue.add(item);
                }
                // 2. Continue watching (in-progress unwatched)
                List<ServerApi.PlaylistItem> resuming = new ArrayList<>();
                for (ServerApi.PlaylistItem item : items) {
                    if (item.position > 0 && !item.played && added.add(item.id)) resuming.add(item);
                }
                java.util.Collections.sort(resuming, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
                queue.addAll(resuming);
                // 3. Featured home picks (prefer shorter/quicker videos first so cards become instant-play fast)
                List<ServerApi.PlaylistItem> featured = new ArrayList<>();
                for (ServerApi.PlaylistItem item : items) {
                    if (item.featured && !item.played && !item.skipped
                            && !"skip".equals(item.feedback) && !"hard".equals(item.feedback)
                            && added.add(item.id)) {
                        featured.add(item);
                    }
                }
                java.util.Collections.sort(featured, (a, b) -> {
                    int da = a.duration > 0 ? a.duration : 9999;
                    int db = b.duration > 0 ? b.duration : 9999;
                    return Integer.compare(da, db);
                });
                queue.addAll(featured);
                // 4. Remaining unwatched items balanced round-robin across topics (shorter first within each topic)
                Map<String, List<ServerApi.PlaylistItem>> byTopic = new java.util.LinkedHashMap<>();
                for (ServerApi.PlaylistItem item : items) {
                    if (!item.played && !item.skipped && !"skip".equals(item.feedback)
                            && !"hard".equals(item.feedback) && added.add(item.id)) {
                        String topic = item.topic == null ? "" : item.topic;
                        List<ServerApi.PlaylistItem> bucket = byTopic.get(topic);
                        if (bucket == null) {
                            bucket = new ArrayList<>();
                            byTopic.put(topic, bucket);
                        }
                        bucket.add(item);
                    }
                }
                for (List<ServerApi.PlaylistItem> bucket : byTopic.values()) {
                    java.util.Collections.sort(bucket, (a, b) -> {
                        int da = a.duration > 0 ? a.duration : 9999;
                        int db = b.duration > 0 ? b.duration : 9999;
                        return Integer.compare(da, db);
                    });
                }
                int maxAuto = 60;
                int round = 0;
                while (queue.size() < maxAuto) {
                    boolean any = false;
                    for (List<ServerApi.PlaylistItem> bucket : byTopic.values()) {
                        if (round < bucket.size() && queue.size() < maxAuto) {
                            queue.add(bucket.get(round));
                            any = true;
                        }
                    }
                    if (!any) break;
                    round++;
                }
                for (ServerApi.PlaylistItem item : queue) {
                    Long retry = retryCacheAt.get(item.id);
                    if (store.contains(item.id) || (item.id.equals(playing) && !"like".equals(item.feedback))
                            || (retry != null && retry > SystemClock.elapsedRealtime())) continue;
                    selected = item.id;
                    break;
                }
                if (selected == null) return;
                cachingId = selected;
                handler.post(this::updateHomeCacheStatus);
                VideoCache.Cancellation stop = new VideoCache.Cancellation() {
                    long checkAt;
                    boolean metered;
                    public boolean requested() {
                        long now = SystemClock.elapsedRealtime();
                        if (now >= checkAt) {
                            metered = !unmetered();
                            checkAt = now + 1000;
                        }
                        return metered || !isIdleForCaching() || cache != store
                            || Thread.currentThread().isInterrupted();
                    }
                };
                if (stop.requested()) {
                    yielded = true;
                    return;
                }
                String url = service.prepare(selected, null, true, true);
                if (stop.requested()) {
                    yielded = true;
                    return;
                }
                File file = store.download(selected, url, stop, null);
                if (file == null && !url.equals(service.videoUrl(selected)) && !stop.requested()) {
                    file = store.download(selected, service.videoUrl(selected), stop, null);
                }
                yielded = stop.requested();
                success = file != null;
                if (success) Log.i(TAG, "Idle cached " + selected + " bytes=" + file.length());
            } catch (IOException | RuntimeException error) {
                Log.w(TAG, "Cache unavailable for " + selected + ": " + error.getMessage());
            } finally {
                boolean more = selected != null;
                if (more && !success && !yielded && foreground && !scheduleBlocked && store == cache && unmetered()) {
                    retryCacheAt.put(selected, SystemClock.elapsedRealtime() + 600000L);
                }
                final boolean didSuccess = success;
                final boolean didYield = yielded;
                cachingId = null;
                handler.post(() -> {
                    filling = false;
                    updateHomeCacheStatus();
                    if (didSuccess && home != null && !isDialogShowing()) {
                        // Refresh home badges softly when user isn't inside a dialog.
                        home.remember();
                        openKidsHome();
                    } else if (more && !didYield && isIdleForCaching()) {
                        handler.postDelayed(this::fillCache, 800);
                    }
                });
            }
        });
    }

    private void openCacheSettings() {
        int[] sizes = {5, 10, 20, 30};
        boolean idleEnabled = prefs.getBoolean(IDLE_CACHE_ENABLED, true);
        VideoCache.Stats stats = cache.stats();
        int cachedInList = cache.countCached(playlist);
        String[] options = new String[sizes.length + 2];
        options[0] = "闲时自动缓存到本地：" + (idleEnabled ? "开（推荐）" : "关");
        for (int i = 0; i < sizes.length; i++) {
            boolean current = cache.limit == sizes[i] * VideoCache.GB;
            options[i + 1] = "缓存空间上限：" + sizes[i] + " GB" + (current ? "  ✓" : "");
        }
        options[sizes.length + 1] = "清空非收藏缓存";
        showTracked(new AlertDialog.Builder(this)
            .setTitle("本机秒播缓存 · " + cachedInList + "/" + playlist.size() + " 条 · " + formatBytes(stats.bytes))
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
                    cache.limit = gb * VideoCache.GB;
                    downloadWorker.execute(cache::removeIncomplete);
                    Toast.makeText(this, "缓存上限已设为 " + gb + " GB", Toast.LENGTH_SHORT).show();
                    fillCache();
                } else {
                    downloadWorker.execute(() -> {
                        cache.clearNonFavorites();
                        retryCacheAt.clear();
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
        String[] labels = {
            getString(R.string.playback_speed),
            getString(R.string.sleep_timer),
            getString(R.string.ab_loop),
            getString(R.string.subtitles),
            getString(R.string.mute_playback),
            "本机视频缓存 · " + formatBytes(cache.limit)
        };
        showTracked(new AlertDialog.Builder(this)
            .setTitle(R.string.playback_settings)
            .setItems(labels, (dialog, which) -> {
                dialog.dismiss();
                handler.post(() -> {
                    switch (which) {
                        case 0: openSpeedDialog(); break;
                        case 1: openSleepDialog(); break;
                        case 2: openLoopDialog(); break;
                        case 3: toggleSubtitles(); break;
                        case 4: toggleMute(); break;
                        case 5: openCacheSettings(); break;
                        default: break;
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
            if (minutes[i] == 0) {
                labels[i] = getString(R.string.sleep_off);
            } else {
                labels[i] = getString(R.string.sleep_minutes, minutes[i]);
            }
            if (remaining > 0 && Math.abs(remaining - minutes[i] * 60L) <= 60) {
                checked = i;
            }
        }
        showTracked(new AlertDialog.Builder(this)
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
            showBadge(getString(R.string.sleep_off));
        } else {
            sleepDeadline = SystemClock.elapsedRealtime() + minutes * 60000L;
            handler.post(sleepTick);
            showBadge(getString(R.string.sleep_started, minutes));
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
        showTracked(queueDialog, () -> queueDialog = null);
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
            Math.min(itemWidth * 9 / 16, (int) (screenHeight * 0.12)));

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
        showTracked(coverDialog, () -> coverDialog = null);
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


    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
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
        positions.sort((first, second) -> {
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
        showTracked(historyDialog, () -> historyDialog = null);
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

        @Override
        public int getCount() {
            return playlist.size();
        }

        @Override
        public Object getItem(int position) {
            return playlist.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            CoverRow holder;
            if (convertView instanceof LinearLayout && ((LinearLayout) convertView).getTag()
                    instanceof CoverRow) {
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
                holder.title.setTextSize(13);
                holder.title.setTextColor(0xFFF5F2E8);
                holder.title.setMaxLines(2);
                holder.title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
                titleParams.setMargins(dp(2), dp(7), dp(2), 0);
                row.addView(holder.title, titleParams);

                holder.meta = new TextView(PlayerActivity.this);
                holder.meta.setTextSize(11);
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
            if (convertView instanceof LinearLayout && ((LinearLayout) convertView).getTag()
                    instanceof QueueRow) {
                row = (LinearLayout) convertView;
                holder = (QueueRow) row.getTag();
            } else {
                row = new LinearLayout(PlayerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                holder = new QueueRow();

                holder.index = new TextView(PlayerActivity.this);
                holder.index.setTextSize(12);
                holder.index.setTextColor(0xFF718078);
                holder.index.setGravity(Gravity.CENTER);
                row.addView(holder.index, new LinearLayout.LayoutParams(dp(28),
                    LinearLayout.LayoutParams.WRAP_CONTENT));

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
                holder.title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                body.addView(holder.title, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
                holder.meta = new TextView(PlayerActivity.this);
                holder.meta.setTextSize(12);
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
                meta = getString(R.string.queue_watched, formatTime(item.duration * 1000),
                    percent);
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

    private File coverDiskFile(String key) {
        File dir = new File(getCacheDir(), "covers");
        if (!dir.isDirectory()) dir.mkdirs();
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 80) safe = Integer.toHexString(key.hashCode());
        return new File(dir, safe + ".jpg");
    }

    private void loadCover(ImageView view, ServerApi.PlaylistItem item) {
        if (item == null) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        final String cacheKey = item.id;
        Bitmap cached = coverCache.get(cacheKey);
        if (cached != null) {
            view.setTag(null);
            view.setImageBitmap(cached);
            return;
        }
        if (cacheKey.equals(view.getTag())) {
            return;
        }
        view.setTag(cacheKey);
        view.setImageDrawable(null);
        final String primaryCover = item.cover == null ? "" : item.cover;
        final String serverCover = api == null ? "" : (api.base() + "/api/cover/" + item.id);
        final VideoCache currentCache = cache;
        try {
            imageWorker.execute(() -> {
                Bitmap bitmap = loadCoverBitmap(cacheKey, primaryCover, serverCover, currentCache);
                handler.post(() -> {
                    if (bitmap != null) {
                        coverCache.put(cacheKey, bitmap);
                    }
                    if (cacheKey.equals(view.getTag())) {
                        view.setTag(null);
                        if (bitmap != null) {
                            view.setImageBitmap(bitmap);
                        }
                    }
                });
            });
        } catch (RuntimeException ignored) {
        }
    }

    private Bitmap loadCoverBitmap(String id, String primaryCover, String serverCover, VideoCache currentCache) {
        File disk = coverDiskFile(id);
        if (disk.isFile() && disk.length() > 128) {
            Bitmap fromDisk = decodeScaledFile(disk);
            if (fromDisk != null) return fromDisk;
        }
        // 1. Try direct cover unless it's a host commonly blocked on LAN TVs (go straight to server proxy).
        boolean preferProxy = primaryCover.contains("ytimg.com") || primaryCover.contains("ggpht.com")
            || primaryCover.contains("googleusercontent.com") || primaryCover.startsWith("/api/cover/");
        byte[] bytes = null;
        if (!preferProxy && primaryCover.startsWith("http")) {
            bytes = downloadCoverBytes(primaryCover);
        }
        // 2. Fallback to server-side cover proxy / ffmpeg frame extractor.
        if ((bytes == null || bytes.length == 0) && !serverCover.isEmpty()) {
            bytes = downloadCoverBytes(serverCover);
        }
        // 3. Last resort direct try if proxy failed on a proxy-preferred URL.
        if ((bytes == null || bytes.length == 0) && preferProxy && primaryCover.startsWith("http")) {
            bytes = downloadCoverBytes(primaryCover);
        }
        if (bytes != null && bytes.length > 128) {
            Bitmap decoded = decodeScaledBytes(bytes);
            if (decoded != null) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(disk)) {
                    out.write(bytes);
                } catch (IOException ignored) {
                }
                return decoded;
            }
        }
        // 4. Extract actual first frame from locally cached MP4 if available.
        if (currentCache != null) {
            File localVideo = currentCache.find(id);
            if (localVideo != null && localVideo.isFile()) {
                Bitmap frame = extractVideoFirstFrame(localVideo);
                if (frame != null) {
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(disk)) {
                        frame.compress(Bitmap.CompressFormat.JPEG, 82, out);
                    } catch (IOException ignored) {
                    }
                    return frame;
                }
            }
        }
        return null;
    }

    private Bitmap extractVideoFirstFrame(File videoFile) {
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try {
            retriever.setDataSource(videoFile.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(1_000_000L,
                android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) {
                frame = retriever.getFrameAtTime(0L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            int maxW = 480;
            if (frame.getWidth() > maxW) {
                int targetH = Math.max(1, frame.getHeight() * maxW / frame.getWidth());
                Bitmap scaled = Bitmap.createScaledBitmap(frame, maxW, targetH, true);
                if (scaled != frame) frame.recycle();
                return scaled;
            }
            return frame;
        } catch (RuntimeException error) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (RuntimeException | IOException ignored) {
            }
        }
    }

    private void loadCover(ImageView view, String address) {
        if (address != null && address.startsWith("/api/cover/")) {
            loadCover(view, api.base() + address);
            return;
        }
        if (address == null || address.isEmpty()) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        Bitmap cached = coverCache.get(address);
        if (cached != null) {
            view.setTag(null);
            view.setImageBitmap(cached);
            return;
        }
        if (address.equals(view.getTag())) {
            return;
        }
        view.setTag(address);
        view.setImageDrawable(null);
        try {
            imageWorker.execute(() -> {
                Bitmap bitmap = downloadCover(address);
                handler.post(() -> {
                    if (bitmap != null) {
                        coverCache.put(address, bitmap);
                    }
                    if (address.equals(view.getTag())) {
                        view.setTag(null);
                        if (bitmap != null) {
                            view.setImageBitmap(bitmap);
                        }
                    }
                });
            });
        } catch (RuntimeException ignored) {
            // The activity may be finishing while the queue is scrolling.
        }
    }

    private Bitmap decodeScaledBytes(byte[] bytes) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 270) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private Bitmap decodeScaledFile(File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 270) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    private byte[] downloadCoverBytes(String address) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setConnectTimeout(4500);
            connection.setReadTimeout(8000);
            boolean ownCover = api != null && address.startsWith(api.base() + "/api/cover/");
            connection.setInstanceFollowRedirects(!ownCover);
            connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36");
            if (ownCover) {
                connection.setRequestProperty("X-Device-Id", deviceId());
                connection.setRequestProperty("X-Device-Key", api.deviceKey);
            } else if (address.contains("hdslb.com") || address.contains("bilibili.com")) {
                connection.setRequestProperty("Referer", "https://www.bilibili.com/");
            } else if (address.contains("douyinpic.com") || address.contains("douyin.com")) {
                connection.setRequestProperty("Referer", "https://www.douyin.com/");
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                return null;
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 3 * 1024 * 1024) {
                        return null;
                    }
                    output.write(buffer, 0, count);
                }
            }
            return output.toByteArray();
        } catch (IOException error) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Bitmap downloadCover(String address) {
        byte[] bytes = downloadCoverBytes(address);
        return bytes == null ? null : decodeScaledBytes(bytes);
    }

    private void openSearch() {
        if (prefs.getBoolean(SEARCH_PIN_REQUIRED, true)) {
            askParentPin(this::openSearchDialog);
            return;
        }
        openSearchDialog();
    }

    private void openSearchDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setHint(R.string.search_hint);
        input.setSingleLine(true);
        input.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER
                    && keyCode != KeyEvent.KEYCODE_ENTER) {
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
        searchDialog.setOnShowListener(dialog -> {
            searchDialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> submitSearch(input));
        });
        showTracked(searchDialog, null);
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

    private void showTracked(AlertDialog dialog, Runnable onDismiss) {
        if (dialog == null) {
            return;
        }
        activeDialogs.add(dialog);
        dialog.setOnDismissListener(ignored -> {
            activeDialogs.remove(dialog);
            // The key that dismissed the dialog can still be delivered to the
            // player once the activity regains focus. Absorb that follow-up.
            suppressPlaybackKeysUntil = SystemClock.uptimeMillis() + 600;
            if (onDismiss != null) {
                onDismiss.run();
            }
        });
        Window window = dialog.getWindow();
        if (window != null) {
            // No dialog window animation: some TV firmwares leave a translucent
            // dialog window half-faded, which hides its content and eats keys.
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
        showTracked(settingsDialog, null);
        checkStatus(input);
    }

    private void saveServer(EditText input, EditText nameInput) {
        String address;
        try {
            address = ServerApi.normalize(input.getText().toString());
        } catch (IllegalArgumentException error) {
            input.setError(getString(R.string.server_invalid));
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
        eventsRunning = false;
        eventGeneration++;
        cancelCurrentWork();
        if (api != null) {
            api.closeEvents();
        }
        prepared = false;
        video.stopPlayback();
        currentId = null;
        lastPlayedId = null;
        lastPlayedAddedAt = 0;
        playlist.clear();
        api = new ServerApi(address, deviceId(), deviceKey(address));
        cache = createCache();
        final VideoCache newCache = cache;
        downloadWorker.execute(newCache::removeIncomplete);
        serverError = false;
        startEvents();
        refreshPlaylist();
    }

    private void checkStatus(EditText input) {
        String address;
        try {
            address = ServerApi.normalize(input.getText().toString());
        } catch (IllegalArgumentException error) {
            input.setError(getString(R.string.server_invalid));
            return;
        }
        ServerApi currentApi = new ServerApi(address, deviceId(), deviceKey(address));
        final VideoCache currentCache = cache;
        apiWorker.execute(() -> {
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
                        smartText += " · " + getString(
                            R.string.smart_pending, smart.pendingReviews);
                    }
                } catch (IOException error) {
                    smartText = getString(R.string.smart_unavailable);
                }
                if (currentCache != null) {
                    VideoCache.Stats cacheStats = currentCache.stats();
                    smartText += "\n" + getString(R.string.cache_detail,
                        cacheStats.entries, formatBytes(cacheStats.bytes),
                        formatBytes(currentCache.limit));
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
        showTracked(new AlertDialog.Builder(this)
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
        apiWorker.execute(() -> {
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
        showTracked(crashDialog, null);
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
        showTracked(reportDialog, () -> reportDialog = null);
        final ServerApi currentApi = api;
        final int generation = serverGeneration;
        apiWorker.execute(() -> {
            try {
                ServerApi.WatchReport report = currentApi.report();
                handler.post(() -> {
                    if (!foreground || generation != serverGeneration
                            || reportDialog == null) {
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
            formatWatch(report.todayMs), report.goalMinutes, formatWatch(report.totalMs)));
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
        apiWorker.execute(() -> {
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

    private void toastLong(CharSequence text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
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


    private static final class SubtitleCue {
        final long start;
        final long end;
        final String text;

        SubtitleCue(long start, long end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }
}
