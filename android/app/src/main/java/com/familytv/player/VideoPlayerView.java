package com.familytv.player;

import android.content.Context;
import android.net.Uri;
import android.util.AttributeSet;
import android.util.Log;
import android.view.SurfaceView;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import okhttp3.OkHttpClient;

/**
 * Jetpack Media3 ({@link ExoPlayer}) backed video surface view:
 * - Supports progressive MP4, fMP4, HLS (.m3u8), DASH (.mpd), MKV/WebM, and local file:// URIs.
 * - Uses credential-isolated {@link OkHttpDataSource} so server auth headers never leak on redirects.
 * - Handles AudioFocus and {@code ACTION_AUDIO_BECOMING_NOISY} natively via Media3.
 * - Seeks directly via {@code setMediaItem(item, startPositionMs)} before {@code prepare()} so
 *   resuming never flashes frame 0 and survives surface lifecycle cleanly.
 * - Changing playback speed while paused never implicitly unpauses playback.
 */
public final class VideoPlayerView extends SurfaceView {
    private static final String TAG = "VideoPlayerView";

    public interface OnPreparedListener {
        void onPrepared();
    }

    public interface OnCompletionListener {
        void onCompletion();
    }

    public interface OnErrorListener {
        boolean onError(int errorCode, String message);
    }

    public interface OnBufferingListener {
        void onBufferingStateChanged(boolean buffering, int bufferedPercent);
        void onRenderedFirstFrame();
    }

    public interface OnPlaybackStateSyncListener {
        void onExternalPause();
    }

    private ExoPlayer player;
    private OkHttpClient currentHttpClient;
    private String configuredServerBase = "";
    private String configuredDeviceId = "";
    private String configuredDeviceKey = "";

    private boolean prepared;
    private boolean reportedPreparedForCurrentItem;
    private boolean playWhenReady;
    private float speed = 1f;
    private float volume = 1f;
    private int videoWidth;
    private int videoHeight;
    private float pixelWidthHeightRatio = 1f;

    private OnPreparedListener preparedListener;
    private OnCompletionListener completionListener;
    private OnErrorListener errorListener;
    private OnBufferingListener bufferingListener;
    private OnPlaybackStateSyncListener stateSyncListener;

    private final Player.Listener exoListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int playbackState) {
            if (player == null) return;
            if (playbackState == Player.STATE_BUFFERING) {
                if (bufferingListener != null) {
                    bufferingListener.onBufferingStateChanged(true, getBufferedPercentage());
                }
            } else if (playbackState == Player.STATE_READY) {
                boolean firstReady = !reportedPreparedForCurrentItem;
                prepared = true;
                reportedPreparedForCurrentItem = true;
                if (bufferingListener != null) {
                    bufferingListener.onBufferingStateChanged(false, getBufferedPercentage());
                }
                if (firstReady && preparedListener != null) {
                    preparedListener.onPrepared();
                }
            } else if (playbackState == Player.STATE_ENDED) {
                if (completionListener != null) {
                    completionListener.onCompletion();
                }
            }
        }

        @Override
        public void onRenderedFirstFrame() {
            if (bufferingListener != null) {
                bufferingListener.onRenderedFirstFrame();
            }
        }

        @Override
        public void onVideoSizeChanged(VideoSize videoSize) {
            videoWidth = videoSize.width;
            videoHeight = videoSize.height;
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio > 0f
                ? videoSize.pixelWidthHeightRatio : 1f;
            requestLayout();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean newPlayWhenReady, int reason) {
            playWhenReady = newPlayWhenReady;
            if (!newPlayWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                    || reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) {
                if (stateSyncListener != null) {
                    stateSyncListener.onExternalPause();
                }
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            prepared = false;
            reportedPreparedForCurrentItem = false;
            playWhenReady = false;
            Log.e(TAG, "ExoPlayer error (" + error.getErrorCodeName() + "): " + error.getMessage());
            if (errorListener != null) {
                errorListener.onError(error.errorCode, error.getErrorCodeName());
            }
        }
    };

    public VideoPlayerView(Context context) {
        super(context);
        init();
    }

    public VideoPlayerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setFocusable(false);
        setKeepScreenOn(true);
    }

    public void configureNetwork(String serverBase, String deviceId, String deviceKey) {
        String safeBase = serverBase == null ? "" : serverBase.trim();
        String safeId = deviceId == null ? "" : deviceId.trim();
        String safeKey = deviceKey == null ? "" : deviceKey.trim();
        if (safeBase.equals(configuredServerBase)
                && safeId.equals(configuredDeviceId)
                && safeKey.equals(configuredDeviceKey)
                && currentHttpClient != null) {
            return;
        }
        configuredServerBase = safeBase;
        configuredDeviceId = safeId;
        configuredDeviceKey = safeKey;
        currentHttpClient = HttpClients.mediaClient(safeBase, safeId, safeKey);
        // Recreate player on next openMedia so DataSourceFactory uses updated credentials/origin.
        releasePlayer();
    }

    public void setOnPreparedListener(OnPreparedListener listener) {
        this.preparedListener = listener;
    }

    public void setOnCompletionListener(OnCompletionListener listener) {
        this.completionListener = listener;
    }

    public void setOnErrorListener(OnErrorListener listener) {
        this.errorListener = listener;
    }

    public void setOnBufferingListener(OnBufferingListener listener) {
        this.bufferingListener = listener;
    }

    public void setOnPlaybackStateSyncListener(OnPlaybackStateSyncListener listener) {
        this.stateSyncListener = listener;
    }

    public void setVideoURI(Uri uri, long startPositionMs, boolean autoStart) {
        if (uri == null) {
            stopPlayback();
            return;
        }
        ensurePlayer();
        prepared = false;
        reportedPreparedForCurrentItem = false;
        playWhenReady = autoStart;
        try {
            player.stop();
            player.clearMediaItems();
            player.setPlaybackParameters(new PlaybackParameters(speed));
            player.setVolume(volume);
            player.setPlayWhenReady(autoStart);
            MediaItem item = MediaItem.fromUri(uri);
            if (startPositionMs > 0) {
                player.setMediaItem(item, startPositionMs);
            } else {
                player.setMediaItem(item);
            }
            player.prepare();
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not prepare media: " + error.getMessage());
            if (errorListener != null) {
                errorListener.onError(PlaybackException.ERROR_CODE_UNSPECIFIED, error.getMessage());
            }
        }
    }

    public void start() {
        playWhenReady = true;
        if (player != null) {
            player.setPlayWhenReady(true);
        }
    }

    public void pause() {
        playWhenReady = false;
        if (player != null) {
            player.setPlayWhenReady(false);
        }
    }

    public void seekTo(int positionMs) {
        long target = Math.max(0L, positionMs);
        if (player != null) {
            player.seekTo(target);
        }
    }

    public int getDuration() {
        if (!prepared || player == null) {
            return 0;
        }
        long d = player.getDuration();
        if (d == C.TIME_UNSET || d <= 0) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, d);
    }

    public int getCurrentPosition() {
        if (player == null) {
            return 0;
        }
        long pos = player.getCurrentPosition();
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, pos));
    }

    public int getBufferedPercentage() {
        if (player == null) {
            return 0;
        }
        return Math.max(0, Math.min(100, player.getBufferedPercentage()));
    }

    public boolean isPlaying() {
        return prepared && player != null && player.isPlaying();
    }

    public void stopPlayback() {
        playWhenReady = false;
        prepared = false;
        reportedPreparedForCurrentItem = false;
        if (player != null) {
            try {
                player.stop();
                player.clearMediaItems();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void release() {
        stopPlayback();
        releasePlayer();
    }

    public boolean setPlaybackSpeed(float value) {
        speed = Math.max(0.25f, Math.min(3f, value));
        if (player != null) {
            try {
                // ExoPlayer applies PlaybackParameters without altering playWhenReady!
                player.setPlaybackParameters(new PlaybackParameters(speed));
            } catch (RuntimeException error) {
                Log.w(TAG, "Playback speed " + speed + " failed: " + error.getMessage());
                return false;
            }
        }
        return true;
    }

    public float getPlaybackSpeed() {
        return speed;
    }

    public void setVolume(float value) {
        volume = Math.max(0f, Math.min(1f, value));
        if (player != null) {
            player.setVolume(volume);
        }
    }

    private void ensurePlayer() {
        if (player != null) {
            return;
        }
        if (currentHttpClient == null) {
            currentHttpClient = HttpClients.mediaClient(
                configuredServerBase, configuredDeviceId, configuredDeviceKey);
        }
        OkHttpDataSource.Factory okHttpFactory = new OkHttpDataSource.Factory(currentHttpClient)
            .setUserAgent("FamilyTV/1.0 (Android; Media3)");
        DefaultDataSource.Factory dataSourceFactory =
            new DefaultDataSource.Factory(getContext(), okHttpFactory);
        DefaultMediaSourceFactory mediaSourceFactory =
            new DefaultMediaSourceFactory(getContext()).setDataSourceFactory(dataSourceFactory);

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build();

        ExoPlayer created = new ExoPlayer.Builder(getContext())
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
            .setHandleAudioBecomingNoisy(true)
            .build();
        created.addListener(exoListener);
        created.setVideoSurfaceView(this);
        created.setPlaybackParameters(new PlaybackParameters(speed));
        created.setVolume(volume);
        player = created;
    }

    private void releasePlayer() {
        prepared = false;
        reportedPreparedForCurrentItem = false;
        if (player == null) {
            return;
        }
        ExoPlayer old = player;
        player = null;
        try {
            old.removeListener(exoListener);
            old.clearVideoSurfaceView(this);
            old.release();
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        releasePlayer();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int displayVideoWidth = Math.round(videoWidth * pixelWidthHeightRatio);
        int width = getDefaultSize(displayVideoWidth, widthMeasureSpec);
        int height = getDefaultSize(videoHeight, heightMeasureSpec);
        if (displayVideoWidth > 0 && videoHeight > 0) {
            int widthMode = MeasureSpec.getMode(widthMeasureSpec);
            int widthSize = MeasureSpec.getSize(widthMeasureSpec);
            int heightMode = MeasureSpec.getMode(heightMeasureSpec);
            int heightSize = MeasureSpec.getSize(heightMeasureSpec);
            if (widthMode == MeasureSpec.EXACTLY && heightMode == MeasureSpec.EXACTLY) {
                width = widthSize;
                height = heightSize;
                if ((long) displayVideoWidth * height < (long) width * videoHeight) {
                    width = (int) ((long) height * displayVideoWidth / videoHeight);
                } else if ((long) displayVideoWidth * height > (long) width * videoHeight) {
                    height = (int) ((long) width * videoHeight / displayVideoWidth);
                }
            } else if (widthMode == MeasureSpec.EXACTLY) {
                width = widthSize;
                height = (int) ((long) width * videoHeight / displayVideoWidth);
                if (heightMode == MeasureSpec.AT_MOST && height > heightSize) {
                    height = heightSize;
                }
            } else if (heightMode == MeasureSpec.EXACTLY) {
                height = heightSize;
                width = (int) ((long) height * displayVideoWidth / videoHeight);
                if (widthMode == MeasureSpec.AT_MOST && width > widthSize) {
                    width = widthSize;
                }
            } else {
                width = displayVideoWidth;
                height = videoHeight;
                if (heightMode == MeasureSpec.AT_MOST && height > heightSize) {
                    height = heightSize;
                    width = (int) ((long) height * displayVideoWidth / videoHeight);
                }
                if (widthMode == MeasureSpec.AT_MOST && width > widthSize) {
                    width = widthSize;
                    height = (int) ((long) width * videoHeight / displayVideoWidth);
                }
            }
        }
        setMeasuredDimension(width, height);
    }
}
