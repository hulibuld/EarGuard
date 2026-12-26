package com.earguard.shizuku;

import android.content.Context;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shizuku 用户服务（运行在 UID 2000 shell 进程）：
 *  1. 主拦截通道：反射注册
 *     MediaSessionManager.setOnMediaKeyListener，在系统派发给任何音乐 App
 *     或 mLastMediaButtonReceiverHolder 之前直接吞掉媒体按键，零播控卡片污染；
 *  2. 策略打标加固（保留 v2.0 能力）：给活跃 MediaSession 打 IGNORE_BUTTON_SESSION，
 *     并在销毁或关闭时精确还原；
 *  3. 辅助能力：通过 shell 自动授予通知使用权。
 */
public class PolicyUserService extends IUserService.Stub {

    private static final String LISTENER_CLASS_NAME =
            "android.media.session.MediaSessionManager$OnMediaKeyListener";

    private final Context context;
    private final Object keyGuardLock = new Object();
    private final HandlerThread callbackThread;
    private final Handler callbackHandler;
    private final AtomicInteger blockedCount = new AtomicInteger(0);

    private Object mediaSessionManager;
    private Method setOnMediaKeyListenerMethod;
    private volatile boolean keyGuardEnabled = false;
    private volatile boolean keyGuardRegistered = false;

    /** 本服务打过标记的 token，销毁时精确还原。 */
    private final Map<String, MediaSession.Token> marked =
            new ConcurrentHashMap<String, MediaSession.Token>();

    public PolicyUserService() {
        this(null);
    }

    @SuppressWarnings("unused")
    public PolicyUserService(Context context) {
        this.context = context;
        this.callbackThread = new HandlerThread("earguard-shizuku-key");
        this.callbackThread.start();
        this.callbackHandler = new Handler(this.callbackThread.getLooper());
    }

    @Override
    public void destroy() {
        synchronized (keyGuardLock) {
            keyGuardEnabled = false;
            unregisterMediaKeyListenerLocked();
        }
        try {
            for (MediaSession.Token token : marked.values()) {
                try {
                    PolicyBridge.setPolicies(token, 0);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            marked.clear();
        }
        try {
            callbackThread.quitSafely();
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    @Override
    public boolean setMediaKeyGuardEnabled(boolean enabled) {
        synchronized (keyGuardLock) {
            keyGuardEnabled = enabled;
            if (enabled) {
                if (!keyGuardRegistered) {
                    registerMediaKeyListenerLocked();
                }
                return keyGuardEnabled && keyGuardRegistered;
            } else {
                unregisterMediaKeyListenerLocked();
                blockedCount.set(0);
                return false;
            }
        }
    }

    @Override
    public boolean isMediaKeyGuardActive() {
        return keyGuardEnabled && keyGuardRegistered;
    }

    @Override
    public int getMediaKeyBlockedCount() {
        return blockedCount.get();
    }

    @Override
    public int setPolicies(MediaSession.Token token, int policies) {
        if (token == null) {
            return -1;
        }
        try {
            int actual = PolicyBridge.setPolicies(token, policies);
            if (policies == 0) {
                marked.remove(keyOf(token));
            } else if (actual >= 0
                    && (actual & PolicyBridge.POLICY_IGNORE_BUTTON_SESSION) != 0) {
                marked.put(keyOf(token), token);
            }
            return actual;
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int getPolicies(MediaSession.Token token) {
        if (token == null) {
            return -1;
        }
        try {
            return PolicyBridge.getPolicies(token);
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int allowNotificationListener(String component, int userId) {
        if (component == null || component.length() == 0) {
            return -1;
        }
        try {
            Process p = new ProcessBuilder(
                    "cmd", "notification", "allow_listener", component)
                    .redirectErrorStream(true)
                    .start();
            return p.waitFor();
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public String dumpMediaSessions() {
        try {
            Process p = new ProcessBuilder("dumpsys", "media_session")
                    .redirectErrorStream(true)
                    .start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 4096) {
                sb.append(line).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "dump error: " + t;
        }
    }

    // --------------------------------------------------------- OnMediaKeyListener

    private void registerMediaKeyListenerLocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context == null) {
            keyGuardRegistered = false;
            return;
        }
        try {
            Object manager = obtainMediaSessionManager(context);
            Class<?> listenerClass = Class.forName(LISTENER_CLASS_NAME);
            Object proxy = Proxy.newProxyInstance(
                    PolicyUserService.class.getClassLoader(),
                    new Class<?>[]{listenerClass},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method method, Object[] args) {
                            String name = method.getName();
                            if ("onMediaKey".equals(name)) {
                                KeyEvent event = (args != null && args.length > 0
                                        && args[0] instanceof KeyEvent)
                                        ? (KeyEvent) args[0] : null;
                                return handleMediaKey(event);
                            }
                            if ("toString".equals(name)) {
                                return "EarGuardOnMediaKeyListener";
                            }
                            if ("hashCode".equals(name)) {
                                return System.identityHashCode(p);
                            }
                            if ("equals".equals(name)) {
                                return args != null && args.length == 1 && p == args[0];
                            }
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return false;
                            if (rt == int.class) return 0;
                            return null;
                        }
                    });
            Method setter = manager.getClass().getDeclaredMethod(
                    "setOnMediaKeyListener", listenerClass, Handler.class);
            setter.setAccessible(true);
            setter.invoke(manager, proxy, callbackHandler);
            mediaSessionManager = manager;
            setOnMediaKeyListenerMethod = setter;
            keyGuardRegistered = true;
        } catch (Throwable t) {
            keyGuardRegistered = false;
            mediaSessionManager = null;
            setOnMediaKeyListenerMethod = null;
        }
    }

    private void unregisterMediaKeyListenerLocked() {
        if (keyGuardRegistered && mediaSessionManager != null
                && setOnMediaKeyListenerMethod != null) {
            try {
                setOnMediaKeyListenerMethod.invoke(mediaSessionManager, null, callbackHandler);
            } catch (Throwable ignored) {
            }
        }
        keyGuardRegistered = false;
        mediaSessionManager = null;
        setOnMediaKeyListenerMethod = null;
    }

    private boolean handleMediaKey(KeyEvent event) {
        if (event == null || !keyGuardEnabled) {
            return false;
        }
        if (!isInterceptedKeyCode(event.getKeyCode())) {
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            blockedCount.incrementAndGet();
        }
        return true;
    }

    private static boolean isInterceptedKeyCode(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_VOICE_ASSIST:
                return true;
            default:
                return false;
        }
    }

    private static Object obtainMediaSessionManager(Context ctx) throws Exception {
        initializeMediaFrameworkIfNeeded();
        Object manager = null;
        try {
            manager = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        } catch (RuntimeException ignored) {
        }
        if (manager != null) {
            return manager;
        }
        Constructor<MediaSessionManager> ctor =
                MediaSessionManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        manager = ctor.newInstance(ctx);
        if (manager == null) {
            throw new IllegalStateException("MediaSessionManager unavailable");
        }
        return manager;
    }

    private static void initializeMediaFrameworkIfNeeded() throws Exception {
        final Class<?> initClass;
        try {
            initClass = Class.forName("android.media.MediaFrameworkPlatformInitializer");
        } catch (ClassNotFoundException ignored) {
            return;
        }
        Method getter = initClass.getDeclaredMethod("getMediaServiceManager");
        getter.setAccessible(true);
        if (getter.invoke(null) != null) {
            return;
        }
        Class<?> mgrClass = Class.forName("android.media.MediaServiceManager");
        Constructor<?> mgrCtor = mgrClass.getDeclaredConstructor();
        mgrCtor.setAccessible(true);
        Object serviceManager = mgrCtor.newInstance();
        Method setter = initClass.getDeclaredMethod("setMediaServiceManager", mgrClass);
        setter.setAccessible(true);
        try {
            setter.invoke(null, serviceManager);
        } catch (InvocationTargetException e) {
            if (getter.invoke(null) == null) {
                throw e;
            }
        }
    }

    private static String keyOf(MediaSession.Token token) {
        return String.valueOf(System.identityHashCode(token));
    }
}
