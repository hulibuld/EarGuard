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
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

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
 * 全进程唯一的调度中心：
 *   · 管 Shizuku binder 的生死与用户服务的绑定；
 *   · 在会话变化 / 屏幕解锁 / 蓝牙连接 / 30 分钟兜底时触发 reconcile；
 *   · 把 shell 侧返回的结果写回 GuardState 供界面读取。
 *
 * 所有 Binder 调用都在一条独立的后台线程上跑，不占主线程。
 */
public final class GuardEngine {

    private static final String PREFS = "earguard";
    private static final String KEY_ENABLED = "enabled";
    private static final long DEBOUNCE_MS = 300L;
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

    /**
     * 身份摘要 -> 真实 Token。
     * Reconciler 是纯 Java、不引用 android.*，所以它用 byte[] 当会话身份；
     * 这里负责在 byte[] 与 MediaSession.Token 之间做映射。
     */
    private final Map<String, MediaSession.Token> tokenByKey =
            new HashMap<String, MediaSession.Token>();

    private volatile IUserService service;
    private volatile boolean bound;

    private Shizuku.UserServiceArgs userServiceArgs;
    private Reconciler reconciler;
    private boolean started;
    private boolean receiverRegistered;

    private final Runnable reconcileTask = new Runnable() {
        @Override
        public void run() {
            reconcileNow("合并后的触发");
        }
    };

    private final Runnable fallbackTask = new Runnable() {
        @Override
        public void run() {
            reconcileNow("30 分钟兜底");
            worker.postDelayed(this, FALLBACK_MS);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IUserService.Stub.asInterface(binder);
            bound = true;
            GuardState.note = "Shizuku 用户服务已连接";
            requestReconcile("用户服务连接成功");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            bound = false;
            if (GuardState.enabled) {
                GuardState.mode = "DEGRADED";
                GuardState.note = "Shizuku 用户服务断开，等待重绑";
            }
        }
    };

    private final Shizuku.OnBinderReceivedListener binderReceived =
            new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    bindIfPossible();
                }
            };

    private final Shizuku.OnBinderDeadListener binderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            service = null;
            bound = false;
            try {
                com.earguard.shizuku.PolicyBridge.resetProxy();
            } catch (Throwable ignored) {
            }
            GuardState.shizukuReady = false;
            GuardState.shizukuGranted = false;
            if (GuardState.enabled) {
                GuardState.mode = "DEGRADED";
                GuardState.note = "Shizuku 已断开，请回到 Shizuku 里重新启动";
            }
        }
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResult =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        bindIfPossible();
                    } else {
                        GuardState.note = "Shizuku 授权被拒绝";
                    }
                }
            };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = (intent == null) ? null : intent.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(action)) {
                requestReconcile("屏幕解锁");
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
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
                        // 个别 controller 已失效时会抛，包名留空不影响打标
                    }
                    byte[] key = keyOf(pkg, token);
                    tokenByKey.put(Arrays.toString(key), token);
                    out.add(new Reconciler.SessionInfo(pkg, key));
                } catch (Throwable ignored) {
                    // 会话在枚举与读取之间消失，跳过即可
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
        GuardState.enabled = prefs.getBoolean(KEY_ENABLED, false);
        reconciler = new Reconciler(bridge, sessions);
    }

    /** 幂等：Activity 与通知服务都可以调。 */
    public void start() {
        if (started) {
            return;
        }
        started = true;
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived);
            Shizuku.addBinderDeadListener(binderDead);
            Shizuku.addRequestPermissionResultListener(permissionResult);
        } catch (Throwable t) {
            GuardState.note = "Shizuku 未安装或不可用：" + t;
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
        worker.post(new Runnable() {
            @Override
            public void run() {
                bindIfPossible();
            }
        });
        worker.postDelayed(fallbackTask, FALLBACK_MS);
        if (GuardState.enabled) {
            requestReconcile("服务启动");
        }
    }

    /** 申请 Shizuku 权限（界面上的按钮调）。 */
    public void requestShizukuPermission(final int requestCode) {
        worker.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Shizuku.isPreV11()) {
                        GuardState.note = "Shizuku 版本过低，需要 v11 以上";
                        return;
                    }
                    if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                        bindIfPossible();
                    } else {
                        Shizuku.requestPermission(requestCode);
                    }
                } catch (Throwable t) {
                    GuardState.note = "申请 Shizuku 权限失败：" + t;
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
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (enabled) {
                    bindIfPossible();
                    reconcileNow("用户开启防护");
                } else {
                    int restored = reconciler.reset();
                    GuardState.mode = "OFF";
                    GuardState.note = (restored > 0)
                            ? ("已还原 " + restored + " 个会话的策略")
                            : "防护已关闭";
                    GuardState.markedCount = 0;
                    GuardState.totalCount = 0;
                }
            }
        });
    }

    /** 一键重置：只还原本 App 打过的标记。 */
    public void reset() {
        setEnabled(false);
    }

    /** 事件入口：会做 300ms 合并，避免会话连环变化时反复打标。 */
    public void requestReconcile(String reason) {
        GuardState.lastEvent = reason;
        worker.removeCallbacks(reconcileTask);
        worker.postDelayed(reconcileTask, DEBOUNCE_MS);
    }

    /** 让 shell 侧执行 cmd notification allow_listener，返回退出码（0 = 成功）。 */
    public void autoGrantNotificationAccess() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                IUserService s = service;
                if (s == null) {
                    GuardState.note = "Shizuku 用户服务未连接，无法自动授权";
                    return;
                }
                try {
                    String component = app.getPackageName() + "/.EarNoticeListener";
                    int code = s.allowNotificationListener(component, 0);
                    GuardState.note = (code == 0)
                            ? "已通过 Shizuku 授予通知使用权"
                            : ("自动授权失败（退出码 " + code + "），请手动到设置里授予");
                    requestReconcile("授权后重算");
                } catch (Throwable t) {
                    GuardState.note = "自动授权异常：" + t;
                }
            }
        });
    }

    private static boolean checkGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

// ------------------------------------------------------------------ 内部

    private void bindIfPossible() {
        try {
            if (!Shizuku.pingBinder()) {
                GuardState.shizukuReady = false;
            GuardState.shizukuGranted = false;
                return;
            }
            GuardState.shizukuReady = true;
            GuardState.shizukuUid = Shizuku.getUid();
            GuardState.shizukuGranted = checkGranted();
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                GuardState.note = "已检测到 Shizuku，等待授权";
                return;
            }
            if (bound) {
                return;
            }
            if (userServiceArgs == null) {
                userServiceArgs = new Shizuku.UserServiceArgs(
                        new ComponentName(app, PolicyUserService.class))
                        .daemon(false)
                        .processNameSuffix("policy")
                        .debuggable(false)
                        .version(1);
            }
            Shizuku.bindUserService(userServiceArgs, connection);
        } catch (Throwable t) {
            GuardState.note = "绑定 Shizuku 用户服务失败：" + t;
        }
    }

    private void reconcileNow(String reason) {
        if (!GuardState.enabled) {
            return;
        }
        if (service == null) {
            GuardState.mode = "DEGRADED";
            GuardState.note = "防护想开，但 Shizuku 用户服务没连上";
            return;
        }
        Reconciler.Report r = reconciler.reconcile();
        GuardState.mode = r.mode;
        GuardState.note = r.note;
        GuardState.totalCount = r.total;
        GuardState.markedCount = r.marked;
        GuardState.lastRunAt = System.currentTimeMillis();
        GuardState.lastEvent = reason;
    }

    /**
     * 给 Reconciler 造一个稳定的身份摘要。
     * 刻意不用 Parcel.marshall()：Token 里装着 Binder 引用，
     * 对含 Binder 对象的 Parcel 调 marshall() 在多数版本上直接抛异常，
     * 那样所有会话都会被跳过，界面显示降级却一个也没打上。
     */
    private static byte[] keyOf(String pkg, MediaSession.Token token) {
        String s = (pkg == null ? "?" : pkg) + "#" + System.identityHashCode(token);
        return s.getBytes();
    }
}
