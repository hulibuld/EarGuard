package com.earguard;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.provider.Settings;

import com.earguard.shizuku.IUserService;
import com.earguard.shizuku.PolicyUserService;
import com.earguard.shizuku.Reconciler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * EarGuard v2.5 调度中心（Shizuku + 通知双重保障）：
 *
 * 三级热备引擎自动切换：
 *   1. 主引擎（SHIZUKU）：Shizuku OnMediaKeyListener 直接在系统分发前吞掉媒体键，
 *      零播控卡片污染、零漏键，同时可辅以会话策略打标加固；
 *   2. 次引擎（FALLBACK_NOTICE）：当 Shizuku 未启动或断开时，无缝切至
 *      FallbackMediaGuard + EarNoticeListener（OnActiveSessionsChangedListener）秒级自愈；
 *   3. 零权限兜底（FALLBACK_BASIC）：两者都未授权时，靠 AudioPlaybackCallback 兜底拦截。
 *
 * 附加零权限蓝牙耳机感知（AudioDeviceCallback）：耳机断开可自动关闭防护。
 */
public final class GuardEngine {

    private static final String PREFS = "earguard";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_AUTO_OFF = "auto_off_disconnect";
    private static final long DEBOUNCE_MS = 280L;
    private static final long FALLBACK_MS = 30L * 60L * 1000L;

    private static GuardEngine sInstance;

    public static synchronized GuardEngine get(Context context) {
        if (sInstance == null) {
            sInstance = new GuardEngine(context.getApplicationContext());
        }
        return sInstance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final HandlerThread workerThread;
    private final Handler worker;
    private final FallbackMediaGuard fallbackGuard;

    private final Map<String, MediaSession.Token> tokenByKey =
            new HashMap<String, MediaSession.Token>();

    private volatile IUserService service;
    private volatile boolean bound;

    private Shizuku.UserServiceArgs userServiceArgs;
    private Reconciler reconciler;
    private AudioManager audioManager;
    private AudioDeviceCallback audioDeviceCallback;
    private boolean started;
    private boolean receiverRegistered;

    private final Runnable reconcileTask = new Runnable() {
        @Override
        public void run() {
            reconcileNow("状态同步");
        }
    };

    private final Runnable fallbackTask = new Runnable() {
        @Override
        public void run() {
            reconcileNow("定时自检");
            worker.postDelayed(this, FALLBACK_MS);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IUserService.Stub.asInterface(binder);
            bound = true;
            GuardState.shizukuReady = true;
            GuardState.shizukuGranted = checkGranted();
            GuardState.note = "Shizuku 引擎已就绪";
            publishState();
            if (GuardState.enabled) {
                requestReconcile("Shizuku 引擎就绪");
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            bound = false;
            GuardState.shizukuKeyGuardActive = false;
            if (GuardState.enabled) {
                activateFallbackLocked("Shizuku 服务断开，已自动切换通知通道热备");
            } else {
                publishState();
            }
        }
    };

    private final Shizuku.OnBinderReceivedListener binderReceived =
            new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    worker.post(new Runnable() {
                        @Override
                        public void run() {
                            bindIfPossible();
                        }
                    });
                }
            };

    private final Shizuku.OnBinderDeadListener binderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            service = null;
            bound = false;
            GuardState.shizukuReady = false;
            GuardState.shizukuGranted = false;
            GuardState.shizukuKeyGuardActive = false;
            try {
                com.earguard.shizuku.PolicyBridge.resetProxy();
            } catch (Throwable ignored) {
            }
            if (GuardState.enabled) {
                activateFallbackLocked("Shizuku 已断开，已无缝切至通知通道继续防护");
            } else {
                publishState();
            }
        }
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResult =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        GuardState.shizukuGranted = true;
                        worker.post(new Runnable() {
                            @Override
                            public void run() {
                                bindIfPossible();
                            }
                        });
                    } else {
                        GuardState.shizukuGranted = false;
                        GuardState.note = "Shizuku 授权被拒绝";
                    }
                    publishState();
                }
            };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = (intent == null) ? null : intent.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(action)) {
                requestReconcile("屏幕解锁");
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                refreshHeadsetState(false);
                requestReconcile("蓝牙连接");
            }
        }
    };

    private final Reconciler.Bridge bridge = new Reconciler.Bridge() {
        @Override
        public int setPolicies(byte[] tokenParcel, int policies) {
            MediaSession.Token token = tokenByKey.get(Arrays.toString(tokenParcel));
            IUserService s = service;
            if (token == null || s == null) {
                return -1;
            }
            try {
                return s.setPolicies(token, policies);
            } catch (Throwable t) {
                return -1;
            }
        }

        @Override
        public int getPolicies(byte[] tokenParcel) {
            MediaSession.Token token = tokenByKey.get(Arrays.toString(tokenParcel));
            IUserService s = service;
            if (token == null || s == null) {
                return -1;
            }
            try {
                return s.getPolicies(token);
            } catch (Throwable t) {
                return -1;
            }
        }
    };

    private final Reconciler.Sessions sessions = new Reconciler.Sessions() {
        @Override
        public List<Reconciler.SessionInfo> getActiveSessions() {
            List<Reconciler.SessionInfo> out = new ArrayList<Reconciler.SessionInfo>();
            List<MediaController> controllers = EarNoticeListener.activeControllers();
            tokenByKey.clear();
            for (MediaController c : controllers) {
                if (c == null) {
                    continue;
                }
                try {
                    MediaSession.Token token = c.getSessionToken();
                    if (token == null) {
                        continue;
                    }
                    String pkg = null;
                    try {
                        pkg = c.getPackageName();
                    } catch (Throwable ignored) {
                    }
                    byte[] key = keyOf(pkg, token);
                    tokenByKey.put(Arrays.toString(key), token);
                    out.add(new Reconciler.SessionInfo(pkg, key));
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
    };

    private GuardEngine(Context appContext) {
        app = appContext;
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        workerThread = new HandlerThread("earguard-worker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        fallbackGuard = new FallbackMediaGuard(app);
        GuardState.enabled = prefs.getBoolean(KEY_ENABLED, false);
        GuardState.autoOffOnDisconnect = prefs.getBoolean(KEY_AUTO_OFF, true);
        GuardState.noticeGranted = hasNotificationAccess();
        reconciler = new Reconciler(bridge, sessions);
    }

    /** 幂等启动：Activity、通知服务与快捷磁贴均可调用。 */
    public void start() {
        if (started) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    GuardState.noticeGranted = hasNotificationAccess();
                    refreshHeadsetState(false);
                    bindIfPossible();
                    syncBlockedCount();
                    publishState();
                }
            });
            return;
        }
        started = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived);
            Shizuku.addBinderDeadListener(binderDead);
            Shizuku.addRequestPermissionResultListener(permissionResult);
        } catch (Throwable t) {
            GuardState.note = "未检测到 Shizuku，将使用通知通道兜底";
        }
        if (!receiverRegistered) {
            receiverRegistered = true;
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_USER_PRESENT);
                filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
                app.registerReceiver(screenReceiver, filter);
            } catch (Throwable ignored) {
            }
        }
        registerAudioDeviceMonitor();
        worker.post(new Runnable() {
            @Override
            public void run() {
                GuardState.noticeGranted = hasNotificationAccess();
                refreshHeadsetState(false);
                bindIfPossible();
                publishState();
            }
        });
        worker.postDelayed(fallbackTask, FALLBACK_MS);
        if (GuardState.enabled) {
            requestReconcile("服务启动");
        }
    }

    public void requestShizukuPermission(final int requestCode) {
        worker.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!Shizuku.pingBinder()) {
                        GuardState.shizukuReady = false;
                        GuardState.note = "请先打开 Shizuku 应用并启动服务";
                        publishState();
                        return;
                    }
                    if (Shizuku.isPreV11()) {
                        GuardState.note = "Shizuku 版本过低，需要 v11 以上";
                        publishState();
                        return;
                    }
                    if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                        bindIfPossible();
                    } else {
                        Shizuku.requestPermission(requestCode);
                    }
                } catch (Throwable t) {
                    GuardState.note = "请先安装并启动 Shizuku";
                    publishState();
                }
            }
        });
    }

    public boolean isEnabled() {
        return GuardState.enabled;
    }

    public void setEnabled(final boolean enabled) {
        GuardState.enabled = enabled;
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
        publishState();
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (enabled) {
                    GuardState.blockedCount = 0;
                    fallbackGuard.resetCount();
                    bindIfPossible();
                    reconcileNow("用户开启防护");
                } else {
                    shutdownGuardLocked("防护已关闭");
                }
            }
        });
    }

    public void setAutoOffOnDisconnect(boolean enabled) {
        GuardState.autoOffOnDisconnect = enabled;
        prefs.edit().putBoolean(KEY_AUTO_OFF, enabled).apply();
        publishState();
    }

    public void reset() {
        setEnabled(false);
    }

    /** 通知服务回调：活跃媒体会话发生变化。 */
    public void onActiveSessionsChanged(final boolean foreignOnTop) {
        GuardState.noticeGranted = true;
        if (!GuardState.enabled) {
            publishState();
            return;
        }
        if (fallbackGuard.isActive() && foreignOnTop) {
            GuardState.lastEvent = "其他播放器抢占，立即夺回";
            fallbackGuard.scheduleReassert();
            publishState();
            return;
        }
        requestReconcile("媒体会话变化");
    }

    public void requestReconcile(String reason) {
        GuardState.lastEvent = reason;
        worker.removeCallbacks(reconcileTask);
        worker.postDelayed(reconcileTask, DEBOUNCE_MS);
    }

    /** 前台界面可见时调用，刷新 Shizuku 侧的拦截次数。 */
    public void syncStatsAsync() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                GuardState.noticeGranted = hasNotificationAccess();
                syncBlockedCount();
                publishState();
            }
        });
    }

    public void autoGrantNotificationAccess() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                IUserService s = service;
                if (s == null) {
                    GuardState.note = "Shizuku 未连接，请点右侧手动打开通知使用权";
                    publishState();
                    return;
                }
                try {
                    String component = app.getPackageName() + "/.EarNoticeListener";
                    int code = s.allowNotificationListener(component, 0);
                    GuardState.noticeGranted = hasNotificationAccess();
                    GuardState.note = (code == 0)
                            ? "已通过 Shizuku 自动授予通知使用权"
                            : ("自动授权失败（码 " + code + "），请点击手动设置");
                    publishState();
                    requestReconcile("自动授权通知使用权");
                } catch (Throwable t) {
                    GuardState.note = "自动授权异常，请点击手动设置";
                    publishState();
                }
            }
        });
    }

    // ------------------------------------------------------------------ 内部调度

    private void shutdownGuardLocked(String reasonNote) {
        fallbackGuard.stop();
        fallbackGuard.resetCount();
        IUserService s = service;
        if (s != null) {
            try {
                s.setMediaKeyGuardEnabled(false);
            } catch (Throwable ignored) {
            }
        }
        int restored = reconciler.reset();
        GuardState.shizukuKeyGuardActive = false;
        GuardState.fallbackActive = false;
        GuardState.mode = "OFF";
        GuardState.markedCount = 0;
        GuardState.totalCount = 0;
        GuardState.blockedCount = 0;
        GuardState.note = (restored > 0)
                ? (reasonNote + "（已还原 " + restored + " 个会话）")
                : reasonNote;
        publishState();
    }

    private void bindIfPossible() {
        try {
            if (!Shizuku.pingBinder()) {
                GuardState.shizukuReady = false;
                GuardState.shizukuGranted = false;
                publishState();
                return;
            }
            GuardState.shizukuReady = true;
            GuardState.shizukuUid = Shizuku.getUid();
            GuardState.shizukuGranted = checkGranted();
            if (!GuardState.shizukuGranted) {
                GuardState.note = "已检测到 Shizuku，点击卡片授权";
                publishState();
                return;
            }
            if (bound && service != null) {
                publishState();
                return;
            }
            if (userServiceArgs == null) {
                userServiceArgs = new Shizuku.UserServiceArgs(
                        new ComponentName(app, PolicyUserService.class))
                        .daemon(false)
                        .processNameSuffix("policy")
                        .debuggable(false)
                        .version(2);
            }
            Shizuku.bindUserService(userServiceArgs, connection);
        } catch (Throwable t) {
            GuardState.shizukuReady = false;
            GuardState.shizukuGranted = false;
            publishState();
        }
    }

    private void reconcileNow(String reason) {
        GuardState.noticeGranted = hasNotificationAccess();
        GuardState.lastRunAt = System.currentTimeMillis();
        GuardState.lastEvent = reason;

        if (!GuardState.enabled) {
            publishState();
            return;
        }

        IUserService s = service;
        if (s != null) {
            // ① 首选：Shizuku 系统级 OnMediaKeyListener（零播控卡片污染、零漏键）
            boolean keyGuardOk = false;
            try {
                keyGuardOk = s.setMediaKeyGuardEnabled(true);
            } catch (Throwable ignored) {
            }
            GuardState.shizukuKeyGuardActive = keyGuardOk;

            // 同步尝试会话策略打标（当通知使用权也开启时作为双保险）
            Reconciler.Report r = null;
            if (GuardState.noticeGranted) {
                r = reconciler.reconcile();
                GuardState.totalCount = r.total;
                GuardState.markedCount = r.marked;
            } else {
                GuardState.totalCount = 0;
                GuardState.markedCount = 0;
            }

            if (keyGuardOk) {
                // Shizuku 系统级拦截生效 -> 立刻停掉假 MediaSession，保持锁屏卡片干净
                fallbackGuard.stop();
                syncBlockedCount();
                GuardState.mode = "SHIZUKU";
                GuardState.note = GuardState.noticeGranted
                        ? "Shizuku 系统级拦截 + 通知会话双保险生效中"
                        : "Shizuku 系统级拦截生效中（零卡片污染）";
                publishState();
                return;
            }

            if (r != null && "ACTIVE".equals(r.mode)) {
                fallbackGuard.stop();
                GuardState.mode = "SHIZUKU_POLICY";
                GuardState.note = "Shizuku 会话策略拦截生效中";
                publishState();
                return;
            }
        }

        // ② 降级热备：Shizuku 不可用或未就绪 -> 无缝启用通知 + MediaSession 通道
        activateFallbackLocked(GuardState.noticeGranted
                ? "通知使用权秒级自愈防护中（Shizuku 未就绪）"
                : "基础媒体会话防护中（建议开启 Shizuku 或通知使用权）");
    }

    private void activateFallbackLocked(String note) {
        fallbackGuard.start();
        GuardState.mode = GuardState.noticeGranted ? "FALLBACK_NOTICE" : "FALLBACK_BASIC";
        GuardState.note = note;
        GuardState.blockedCount = fallbackGuard.getBlockedCount();
        publishState();
    }

    private void syncBlockedCount() {
        IUserService s = service;
        if (GuardState.shizukuKeyGuardActive && s != null) {
            try {
                GuardState.blockedCount = s.getMediaKeyBlockedCount();
                return;
            } catch (Throwable ignored) {
            }
        }
        if (fallbackGuard.isActive()) {
            GuardState.blockedCount = fallbackGuard.getBlockedCount();
        }
    }

    // ------------------------------------------------------------------ 蓝牙耳机感知

    private void registerAudioDeviceMonitor() {
        audioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null || audioDeviceCallback != null) {
            return;
        }
        audioDeviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                refreshHeadsetState(false);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                refreshHeadsetState(true);
            }
        };
        try {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, worker);
        } catch (Throwable ignored) {
        }
    }

    private void refreshHeadsetState(boolean fromRemoval) {
        AudioManager am = audioManager;
        if (am == null) {
            am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        }
        if (am == null) {
            return;
        }
        boolean wasConnected = GuardState.headsetConnected;
        boolean connected = false;
        String name = "";
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo d : outputs) {
                if (isHeadsetDevice(d)) {
                    connected = true;
                    CharSequence pn = d.getProductName();
                    if (pn != null && pn.length() > 0) {
                        name = pn.toString();
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        GuardState.headsetConnected = connected;
        GuardState.headsetName = name;

        if (fromRemoval && wasConnected && !connected
                && GuardState.enabled && GuardState.autoOffOnDisconnect) {
            GuardState.enabled = false;
            prefs.edit().putBoolean(KEY_ENABLED, false).apply();
            shutdownGuardLocked("耳机已断开，自动关闭防护");
            return;
        }
        publishState();
    }

    private static boolean isHeadsetDevice(AudioDeviceInfo d) {
        if (d == null) {
            return false;
        }
        int type = d.getType();
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            // TYPE_BLE_HEADSET = 26, TYPE_BLE_SPEAKER = 27
            return type == 26 || type == 27;
        }
        return false;
    }

    // ------------------------------------------------------------------ 工具

    boolean hasNotificationAccess() {
        try {
            String flat = Settings.Secure.getString(
                    app.getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(app.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean checkGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void publishState() {
        GuardState.notifyChanged();
        GuardTileService.requestRefresh(app);
    }

    private static byte[] keyOf(String pkg, MediaSession.Token token) {
        String s = (pkg == null ? "?" : pkg) + "#" + System.identityHashCode(token);
        return s.getBytes();
    }
}
