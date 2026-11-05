package com.earguard.shizuku;

import android.media.session.MediaSession;
import android.os.IBinder;

import java.lang.reflect.Method;

/**
 * shell 侧的策略桥：拿 media_session 系统服务的 ISessionManager，
 * 调 setSessionPolicies / getSessionPolicies。
 *
 * 为什么可行（依据见 HANDOFF 第 3.3 / 6.5 节）：
 *  - ISessionManager.aidl 里 setSessionPolicies 没有 @EnforcePermission，
 *    MediaSessionService 实现里只有 Binder.clearCallingIdentity()，无任何校验；
 *  - Shizuku 官方文档明确「There are no restrictions on non-SDK APIs in the
 *    user service process」，所以用户服务进程里用反射拿隐藏类不需要额外绕过。
 *
 * 交易码由系统生成的 Proxy 负责（路径 A），不硬编码 —— 硬编码会随 AOSP 版本变化。
 */
public final class PolicyBridge {

    /** MediaSessionPolicyProvider.SESSION_POLICY_IGNORE_BUTTON_RECEIVER = 1 << 0。 */
    public static final int POLICY_IGNORE_BUTTON_RECEIVER = 1 << 0;  // 1
    /** MediaSessionPolicyProvider.SESSION_POLICY_IGNORE_BUTTON_SESSION = 1 << 1。关键，不是 1。 */
    public static final int POLICY_IGNORE_BUTTON_SESSION = 1 << 1;   // 2
    /** 两份都打。 */
    public static final int POLICY_ALL = 3;

    private static final String SERVICE_NAME = "media_session";

    private static Object sProxy;

    private PolicyBridge() {
    }

    /** 从 ServiceManager 取 media_session 的 IBinder（隐藏 API，shell 进程可用）。 */
    private static IBinder serviceBinder() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Object b = sm.getMethod("getService", String.class).invoke(null, SERVICE_NAME);
        if (!(b instanceof IBinder)) {
            return null;
        }
        return (IBinder) b;
    }

    private static synchronized Object proxy() throws Exception {
        if (sProxy == null) {
            IBinder binder = serviceBinder();
            if (binder == null) {
                throw new IllegalStateException("拿不到 media_session 系统服务");
            }
            Class<?> stub = Class.forName("android.media.session.ISessionManager$Stub");
            Object created = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (created == null) {
                throw new IllegalStateException("ISessionManager.asInterface 返回 null");
            }
            sProxy = created;
        }
        return sProxy;
    }

    /** binder 重建后必须清掉缓存，否则会拿着已死的代理继续调。 */
    public static synchronized void resetProxy() {
        sProxy = null;
    }

    /**
     * 打策略并立即回读，返回回读值（负数表示失败）。
     * 回读是必须的：setSessionPolicies 是异步生效于 system_server 内存态，
     * 不回读就不知道到底落到没有。
     */
    public static int setPolicies(MediaSession.Token token, int policies) throws Exception {
        Object p = proxy();
        Method m = p.getClass().getMethod(
                "setSessionPolicies", MediaSession.Token.class, int.class);
        m.invoke(p, token, Integer.valueOf(policies));
        return getPolicies(token);
    }

    /** 无副作用读，可作交易码探测的探针，也用于回读校验。 */
    public static int getPolicies(MediaSession.Token token) throws Exception {
        Object p = proxy();
        Method m = p.getClass().getMethod("getSessionPolicies", MediaSession.Token.class);
        Object r = m.invoke(p, token);
        if (r instanceof Integer) {
            return ((Integer) r).intValue();
        }
        return -1;
    }
}
