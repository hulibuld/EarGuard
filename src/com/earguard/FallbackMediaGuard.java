package com.earguard;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 通知 / MediaSession 降级热备引擎（零轮询）：
 *
 * 仅在 Shizuku 主引擎不可用或断开时自动接管：
 *  1. 维护一个 STATE_PLAYING 的 MediaSession 拦截媒体按键（严格按 ACTION_DOWN 计数，避免翻倍）；
 *  2. 配合 EarNoticeListener 的 OnActiveSessionsChangedListener + AudioPlaybackCallback（API 26+）
 *     + OnModeChangedListener（API 31+）三路事件驱动秒级重夺队首；
 *  3. Shizuku 恢复后立刻 stop() 释放会话，不污染锁屏播控卡片。
 */
final class FallbackMediaGuard {

    private static final long REASSERT_DEBOUNCE_MS = 280L;

    private final Context app;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger blockedCount = new AtomicInteger(0);

    private volatile boolean active = false;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioManager.AudioPlaybackCallback playbackCallback;
    private AudioManager.OnModeChangedListener modeListener;
    private int lastMode = AudioManager.MODE_NORMAL;
    private boolean sawFirstPlaybackCallback = false;

    private final Runnable debouncedReassert = new Runnable() {
        @Override
        public void run() {
            reassertNow(true);
        }
    };

    private final MediaSession.Callback sessionCallback = new MediaSession.Callback() {
        @Override
        public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
            if (!active) {
                return false;
            }
            KeyEvent event = extractKeyEvent(mediaButtonIntent);
            if (event == null || (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0)) {
                int total = blockedCount.incrementAndGet();
                GuardState.blockedCount = total;
                GuardState.lastEvent = "兜底通道拦截媒体键";
                GuardState.notifyChanged();
            }
            return true;
        }

        @Override public void onPlay() { }
        @Override public void onPause() { }
        @Override public void onStop() { }
        @Override public void onSkipToNext() { }
        @Override public void onSkipToPrevious() { }
        @Override public void onFastForward() { }
        @Override public void onRewind() { }
    };

    FallbackMediaGuard(Context appContext) {
        this.app = appContext.getApplicationContext();
    }

    boolean isActive() {
        return active;
    }

    int getBlockedCount() {
        return blockedCount.get();
    }

    void start() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (active) {
                    return;
                }
                active = true;
                sawFirstPlaybackCallback = false;
                session = buildSession();
                registerAudioCallbacks();
                GuardState.fallbackActive = true;
                GuardState.notifyChanged();
            }
        });
    }

    void stop() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!active && session == null) {
                    return;
                }
                active = false;
                mainHandler.removeCallbacks(debouncedReassert);
                unregisterAudioCallbacks();
                MediaSession s = session;
                session = null;
                if (s != null) {
                    try {
                        s.setActive(false);
                    } catch (Throwable ignored) {
                    }
                    try {
                        s.release();
                    } catch (Throwable ignored) {
                    }
                }
                GuardState.fallbackActive = false;
                GuardState.notifyChanged();
            }
        });
    }

    void resetCount() {
        blockedCount.set(0);
    }

    /** 由通知监听或音频播放回调触发，防抖后重夺队首。 */
    void scheduleReassert() {
        if (!active) {
            return;
        }
        mainHandler.removeCallbacks(debouncedReassert);
        mainHandler.postDelayed(debouncedReassert, REASSERT_DEBOUNCE_MS);
    }

    private void reassertNow(boolean forceReorder) {
        if (!active) {
            return;
        }
        MediaSession s = session;
        if (s == null) {
            session = buildSession();
            return;
        }
        try {
            if (forceReorder && s.isActive()) {
                s.setActive(false);
            }
            s.setActive(true);
            s.setPlaybackState(playingState());
        } catch (Throwable ignored) {
        }
    }

    private MediaSession buildSession() {
        MediaSession s = new MediaSession(app, "EarGuardFallback");
        s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        s.setCallback(sessionCallback, mainHandler);
        s.setPlaybackState(playingState());
        s.setActive(true);
        return s;
    }

    private static PlaybackState playingState() {
        return new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_FAST_FORWARD
                        | PlaybackState.ACTION_REWIND)
                .setState(PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        1.0f)
                .build();
    }

    private void registerAudioCallbacks() {
        audioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback == null) {
            playbackCallback = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    if (!sawFirstPlaybackCallback) {
                        sawFirstPlaybackCallback = true;
                        return;
                    }
                    if (active && configs != null && !configs.isEmpty()) {
                        scheduleReassert();
                    }
                }
            };
            try {
                audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler);
            } catch (Throwable t) {
                playbackCallback = null;
            }
        }
        lastMode = audioManager.getMode();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeListener == null) {
            modeListener = new AudioManager.OnModeChangedListener() {
                @Override
                public void onModeChanged(int mode) {
                    int prev = lastMode;
                    lastMode = mode;
                    if (active && mode == AudioManager.MODE_NORMAL
                            && prev != AudioManager.MODE_NORMAL) {
                        scheduleReassert();
                    }
                }
            };
            try {
                audioManager.addOnModeChangedListener(
                        new java.util.concurrent.Executor() {
                            @Override
                            public void execute(Runnable command) {
                                mainHandler.post(command);
                            }
                        },
                        modeListener);
            } catch (Throwable t) {
                modeListener = null;
            }
        }
    }

    private void unregisterAudioCallbacks() {
        if (audioManager != null) {
            if (playbackCallback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    audioManager.unregisterAudioPlaybackCallback(playbackCallback);
                } catch (Throwable ignored) {
                }
            }
            if (modeListener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    audioManager.removeOnModeChangedListener(modeListener);
                } catch (Throwable ignored) {
                }
            }
        }
        playbackCallback = null;
        modeListener = null;
        audioManager = null;
    }

    @SuppressWarnings("deprecation")
    private static KeyEvent extractKeyEvent(Intent intent) {
        if (intent == null) {
            return null;
        }
        try {
            return intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        } catch (Throwable t) {
            return null;
        }
    }
}
