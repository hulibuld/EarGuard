package com.earguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 干活的就这一个类。原理：
 *
 * 系统收到耳机按键后，会把它交给「最近活跃、状态为正在播放」的那个媒体会话。
 * 我们注册一个这样的会话占住这个位置，按键就送到我们这里，我们直接吃掉。
 *
 * 关键是不用一直轮询。会话来电后被系统顶掉，靠 AudioManager 的模式变化回调
 * 才知道（只有真正变化时才回调一次），电话结束再把自己重新挂回去。
 * 平时不唤醒 CPU，所以不费电、不发热。
 */
public class GuardService extends Service {

    public static final String ACTION_START = "com.earguard.action.START";
    public static final String ACTION_STOP = "com.earguard.action.STOP";

    private static final String CHANNEL_ID = "guard";
    private static final int NOTIF_ID = 1001;

    /**
     * 兜底自愈间隔。正常情况下全靠事件回调，这个只是防止极端情况下会话悄悄失效
     * 而没人通知我们。5 分钟一次，一天 288 次，对电量基本无感。
     */
    private static final long WATCHDOG_MS = 5L * 60L * 1000L;

    private MediaSession session;
    private Handler handler;
    private AudioManager audioManager;
    private AudioManager.OnModeChangedListener modeListener;
    private int lastMode = -1;

    /** 所有耳机按键的最后一道关卡：return true 表示吞掉，不再往下传。 */
    private final MediaSession.Callback callback = new MediaSession.Callback() {
        @Override
        public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
            GuardState.blocked++;
            pushNotification();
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

    /** 只用来自愈，不是轮询。 */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            reassert();
            if (handler != null) {
                handler.postDelayed(this, WATCHDOG_MS);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
        session = buildSession();
        GuardState.running = true;
        startForegroundCompat(buildNotification());
        registerModeListener();
        handler.postDelayed(watchdog, WATCHDOG_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (session == null) {
            session = buildSession();
        }
        GuardState.running = true;
        startForegroundCompat(buildNotification());
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------- 事件驱动：来电后自愈

    /**
     * 电话、闹钟、语音消息会让 AudioManager 切到非 NORMAL 模式。这个回调只在模式
     * 真正变化时触发一次，平时不产生任何唤醒。等到模式回到 NORMAL（电话挂断），
     * 说明音频焦点的抢占结束了，我们立刻把会话重新挂回去。
     */
    private void registerModeListener() {
        audioManager = getSystemService(AudioManager.class);
        if (audioManager == null) {
            return;
        }
        lastMode = audioManager.getMode();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                modeListener = new AudioManager.OnModeChangedListener() {
                    @Override
                    public void onModeChanged(int mode) {
                        if (mode == AudioManager.MODE_NORMAL && lastMode != AudioManager.MODE_NORMAL) {
                            final Handler h = handler;
                            if (h != null) {
                                h.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        reassert();
                                    }
                                });
                            }
                        }
                        lastMode = mode;
                    }
                };
                audioManager.addOnModeChangedListener(
                        new java.util.concurrent.Executor() {
                            @Override
                            public void execute(Runnable r) {
                                Handler h = handler;
                                if (h != null) {
                                    h.post(r);
                                }
                            }
                        },
                        modeListener);
            } catch (Throwable t) {
                modeListener = null;
            }
        }
    }

    /** 把会话重新申明为「活跃且正在播放」，重新排到投递队首。 */
    private void reassert() {
        MediaSession s = session;
        if (s == null) {
            session = buildSession();
            return;
        }
        try {
            if (!s.isActive()) {
                s.setActive(true);
            }
            s.setPlaybackState(playingState());
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 媒体会话

    private MediaSession buildSession() {
        MediaSession s = new MediaSession(this, "EarGuard");
        s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        s.setCallback(callback);
        s.setPlaybackState(playingState());
        s.setActive(true);
        return s;
    }

    /**
     * 必须是 STATE_PLAYING，系统才会把这个会话当成按键的投递目标。
     * 声明支持播放/暂停/切歌，是为了让系统认为我们能处理这些键，从而不往下转发。
     */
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
                .setState(PlaybackState.STATE_PLAYING, SystemClock.elapsedRealtime(), 1.0f)
                .build();
    }

    // ---------------------------------------------------------------- 通知

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "防护运行中", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setSound(null, null);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(
                this, 0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        PendingIntent stop = PendingIntent.getService(
                this, 1,
                new Intent(this, GuardService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        long n = GuardState.blocked;
        String text = n > 0
                ? "已挡住 " + n + " 次耳机按键 · 音乐照常播放"
                : "耳机触摸已无效 · 音乐照常播放";

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("耳机防误触")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        null, "关闭防护", stop).build())
                .build();
    }

    private void pushNotification() {
        if (!GuardState.running) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification());
        }
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    // ---------------------------------------------------------------- 收摊

    private void shutdown() {
        GuardState.running = false;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (audioManager != null && modeListener != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.removeOnModeChangedListener(modeListener);
            } catch (Throwable ignored) {
            }
        }
        modeListener = null;
        audioManager = null;

        MediaSession s = session;
        session = null;
        if (s != null) {
            try {
                s.setActive(false);
            } catch (Throwable ignored) {
            }
            s.release();
        }
        handler = null;
        stopForeground(true);
        stopSelf();
    }
}
