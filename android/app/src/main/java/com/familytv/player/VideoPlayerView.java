package com.familytv.player;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.util.AttributeSet;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.io.IOException;
import java.util.Map;

/**
 * A small VideoView replacement that exposes MediaPlayer playback speed while
 * keeping the same surface/prepare lifecycle callers use.
 */
public final class VideoPlayerView extends SurfaceView
        implements SurfaceHolder.Callback,
        MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener,
        MediaPlayer.OnInfoListener,
        MediaPlayer.OnBufferingUpdateListener {
    private static final String TAG = "VideoPlayerView";

    private Uri uri;
    private Map<String, String> headers;
    private MediaPlayer player;
    private boolean prepared;
    private boolean playWhenReady;
    private boolean surfaceReady;
    private int pendingSeek = -1;
    private int resumePosition;
    private float speed = 1f;
    private float volume = 1f;
    private int videoWidth;
    private int videoHeight;

    private MediaPlayer.OnPreparedListener preparedListener;
    private MediaPlayer.OnCompletionListener completionListener;
    private MediaPlayer.OnErrorListener errorListener;
    private MediaPlayer.OnInfoListener infoListener;
    private MediaPlayer.OnBufferingUpdateListener bufferingListener;

    public VideoPlayerView(Context context) {
        super(context);
        init();
    }

    public VideoPlayerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        getHolder().addCallback(this);
        setFocusable(false);
    }

    public void setVideoURI(Uri value) {
        setVideoURI(value, null);
    }

    public void setVideoURI(Uri value, Map<String, String> valueHeaders) {
        uri = value;
        headers = valueHeaders;
        pendingSeek = -1;
        resumePosition = 0;
        openVideo();
    }

    public void setOnPreparedListener(MediaPlayer.OnPreparedListener listener) {
        preparedListener = listener;
    }

    public void setOnCompletionListener(MediaPlayer.OnCompletionListener listener) {
        completionListener = listener;
    }

    public void setOnErrorListener(MediaPlayer.OnErrorListener listener) {
        errorListener = listener;
    }

    public void setOnInfoListener(MediaPlayer.OnInfoListener listener) {
        infoListener = listener;
    }

    public void setOnBufferingUpdateListener(MediaPlayer.OnBufferingUpdateListener listener) {
        bufferingListener = listener;
    }

    public void start() {
        playWhenReady = true;
        if (prepared && player != null) {
            player.start();
            applySpeed();
        }
    }

    public void pause() {
        playWhenReady = false;
        if (prepared && player != null) {
            player.pause();
        }
    }

    public void seekTo(int position) {
        int target = Math.max(0, position);
        if (prepared && player != null) {
            try {
                player.seekTo(target);
            } catch (IllegalStateException error) {
                Log.w(TAG, "Seek failed: " + error.getMessage());
            }
        } else {
            pendingSeek = target;
        }
    }

    public int getDuration() {
        if (!prepared || player == null) {
            return 0;
        }
        try {
            return Math.max(0, player.getDuration());
        } catch (IllegalStateException error) {
            return 0;
        }
    }

    public int getCurrentPosition() {
        if (!prepared || player == null) {
            return 0;
        }
        try {
            return Math.max(0, player.getCurrentPosition());
        } catch (IllegalStateException error) {
            return 0;
        }
    }

    public boolean isPlaying() {
        return prepared && player != null && player.isPlaying();
    }

    public void stopPlayback() {
        playWhenReady = false;
        uri = null;
        headers = null;
        pendingSeek = -1;
        resumePosition = 0;
        releasePlayer();
    }

    public boolean setPlaybackSpeed(float value) {
        speed = Math.max(0.25f, Math.min(3f, value));
        return applySpeed();
    }

    public float getPlaybackSpeed() {
        return speed;
    }

    public void setVolume(float value) {
        volume = Math.max(0f, Math.min(1f, value));
        applyVolume();
    }

    private void applyVolume() {
        if (player != null) {
            try {
                player.setVolume(volume, volume);
            } catch (RuntimeException error) {
                Log.w(TAG, "Set volume failed: " + error.getMessage());
            }
        }
    }

    private void openVideo() {
        if (uri == null || !surfaceReady) {
            return;
        }
        releasePlayer();
        MediaPlayer next = new MediaPlayer();
        player = next;
        try {
            next.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
            next.setDataSource(getContext(), uri, headers);
            next.setDisplay(getHolder());
            next.setOnPreparedListener(this);
            next.setOnCompletionListener(this);
            next.setOnErrorListener(this);
            next.setOnInfoListener(this);
            next.setOnBufferingUpdateListener(this);
            next.setScreenOnWhilePlaying(true);
            applyVolume();
            next.prepareAsync();
        } catch (IOException | RuntimeException error) {
            Log.e(TAG, "Could not open media: " + error.getClass().getSimpleName());
            if (errorListener != null) {
                errorListener.onError(next, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0);
            }
            releasePlayer();
        }
    }

    private void releasePlayer() {
        prepared = false;
        if (player == null) {
            return;
        }
        MediaPlayer old = player;
        player = null;
        try {
            old.reset();
        } catch (RuntimeException ignored) {
        }
        try {
            old.release();
        } catch (RuntimeException ignored) {
        }
    }

    private boolean applySpeed() {
        if (!prepared || player == null) {
            return true;
        }
        try {
            PlaybackParams params = player.getPlaybackParams();
            params.setSpeed(speed);
            player.setPlaybackParams(params);
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Playback speed " + speed + " failed: " + error.getMessage());
            return false;
        }
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (mp != player) {
            return;
        }
        prepared = true;
        videoWidth = mp.getVideoWidth();
        videoHeight = mp.getVideoHeight();
        if (pendingSeek >= 0) {
            int target = pendingSeek;
            pendingSeek = -1;
            seekTo(target);
        } else if (resumePosition > 0) {
            int target = resumePosition;
            resumePosition = 0;
            seekTo(target);
        }
        applySpeed();
        applyVolume();
        if (playWhenReady) {
            mp.start();
        }
        requestLayout();
        if (preparedListener != null) {
            preparedListener.onPrepared(mp);
        }
    }

    @Override
    public void onCompletion(MediaPlayer mp) {
        if (mp != player) {
            return;
        }
        if (completionListener != null) {
            completionListener.onCompletion(mp);
        }
    }

    @Override
    public boolean onError(MediaPlayer mp, int what, int extra) {
        return errorListener != null && errorListener.onError(mp, what, extra);
    }

    @Override
    public boolean onInfo(MediaPlayer mp, int what, int extra) {
        return infoListener != null && infoListener.onInfo(mp, what, extra);
    }

    @Override
    public void onBufferingUpdate(MediaPlayer mp, int percent) {
        if (mp == player && bufferingListener != null) {
            bufferingListener.onBufferingUpdate(mp, percent);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (uri != null) {
            openVideo();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (prepared && player != null) {
            try {
                resumePosition = Math.max(0, player.getCurrentPosition());
            } catch (RuntimeException ignored) {
            }
        }
        releasePlayer();
    }

    @Override
    protected void onDetachedFromWindow() {
        surfaceReady = false;
        releasePlayer();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = getDefaultSize(videoWidth, widthMeasureSpec);
        int height = getDefaultSize(videoHeight, heightMeasureSpec);
        if (videoWidth > 0 && videoHeight > 0) {
            int widthMode = MeasureSpec.getMode(widthMeasureSpec);
            int widthSize = MeasureSpec.getSize(widthMeasureSpec);
            int heightMode = MeasureSpec.getMode(heightMeasureSpec);
            int heightSize = MeasureSpec.getSize(heightMeasureSpec);
            if (widthMode == MeasureSpec.EXACTLY && heightMode == MeasureSpec.EXACTLY) {
                width = widthSize;
                height = heightSize;
                if (videoWidth * height < width * videoHeight) {
                    width = height * videoWidth / videoHeight;
                } else if (videoWidth * height > width * videoHeight) {
                    height = width * videoHeight / videoWidth;
                }
            } else if (widthMode == MeasureSpec.EXACTLY) {
                width = widthSize;
                height = width * videoHeight / videoWidth;
                if (heightMode == MeasureSpec.AT_MOST && height > heightSize) {
                    height = heightSize;
                }
            } else if (heightMode == MeasureSpec.EXACTLY) {
                height = heightSize;
                width = height * videoWidth / videoHeight;
                if (widthMode == MeasureSpec.AT_MOST && width > widthSize) {
                    width = widthSize;
                }
            } else {
                width = videoWidth;
                height = videoHeight;
                if (heightMode == MeasureSpec.AT_MOST && height > heightSize) {
                    height = heightSize;
                    width = height * videoWidth / videoHeight;
                }
                if (widthMode == MeasureSpec.AT_MOST && width > widthSize) {
                    width = widthSize;
                    height = width * videoHeight / videoWidth;
                }
            }
        }
        setMeasuredDimension(width, height);
    }
}
