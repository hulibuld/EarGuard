package com.earguard.shizuku;

import android.content.Context;
import android.media.session.MediaSession;

/**
 * Shizuku 用户服务：由 Shizuku 以 shell 身份（UID 2000）在独立进程里实例化，
 * 通过 IUserService 的 Binder 与 App 通信。
 *
 * 注意：
 *  - 这个进程不是正常的 Android 应用进程，Context 里的 registerReceiver /
 *    getContentResolver 之类多半不可用；本类只做 Binder 调用与 exec，不依赖 Context。
 *  - Shizuku v13 会优先尝试带 Context 的构造器，找不到再退回无参构造器，所以两个都提供。
 *  - token 由 App 侧作为真正的 MediaSession.Token 参数传进来（走 Binder 事务，
 *    内核会正确翻译里面的 Binder 引用），这里不解析任何 byte[]。
 */
public class PolicyUserService extends IUserService.Stub {

    /** 本服务打过标记的 token，销毁时精确还原。 */
    private final java.util.Map<String, MediaSession.Token> marked =
            new java.util.concurrent.ConcurrentHashMap<String, MediaSession.Token>();

    public PolicyUserService() {
    }

    @SuppressWarnings("unused")
    public PolicyUserService(Context context) {
        // Context 在这个进程里基本不可用，仅用于满足 Shizuku v13 的构造器探测。
    }

    @Override
    public void destroy() {
        try {
            for (MediaSession.Token token : marked.values()) {
                try {
                    PolicyBridge.setPolicies(token, 0);
                } catch (Throwable ignored) {
                    // 失效 token 报错属正常，对应会话对象可能已经没了
                }
            }
        } catch (Throwable ignored) {
        } finally {
            marked.clear();
        }
        System.exit(0);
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
            // 不静默吞掉语义：返回 -1，让 App 侧据此判定降级并记录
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
        return runSystemBin("cmd", "notification", "allow_listener", component,
                String.valueOf(userId));
    }

    @Override
    public String dumpMediaSessions() {
        return captureSystemBin("dumpsys", "media_session");
    }

    // ---------------------------------------------------------------- 工具方法

    private static String keyOf(MediaSession.Token token) {
        return Integer.toString(System.identityHashCode(token));
    }

    private static String resolveBin(String bin) {
        java.io.File f = new java.io.File("/system/bin/" + bin);
        return f.exists() ? f.getAbsolutePath() : bin;
    }

    private static int runSystemBin(String bin, String... args) {
        String[] full = new String[args.length + 1];
        full[0] = resolveBin(bin);
        System.arraycopy(args, 0, full, 1, args.length);
        try {
            Process process = new ProcessBuilder(full).redirectErrorStream(true).start();
            byte[] buf = new byte[2048];
            java.io.InputStream in = process.getInputStream();
            while (in.read(buf) != -1) {
                // 丢弃输出，避免管道写满把子进程卡住
            }
            return process.waitFor();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String captureSystemBin(String bin, String... args) {
        String[] full = new String[args.length + 1];
        full[0] = resolveBin(bin);
        System.arraycopy(args, 0, full, 1, args.length);
        try {
            Process process = new ProcessBuilder(full).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            java.io.InputStream in = process.getInputStream();
            while ((n = in.read(buf)) != -1) {
                if (bos.size() < 64 * 1024) {
                    bos.write(buf, 0, n);
                }
            }
            process.waitFor();
            return bos.toString("UTF-8");
        } catch (Throwable t) {
            return "capture failed: " + t;
        }
    }
}
