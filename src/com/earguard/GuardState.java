package com.earguard;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 进程内状态中心（事件驱动通知，彻底取代 600ms 轮询）。
 */
final class GuardState {

    /** 用户意图：防护是否开启。 */
    static volatile boolean enabled = false;
    /** 耳机断开时自动关闭防护。 */
    static volatile boolean autoOffOnDisconnect = true;

    /** 保障一：Shizuku 状态。 */
    static volatile boolean shizukuReady = false;
    static volatile int shizukuUid = -1;
    static volatile boolean shizukuGranted = false;
    static volatile boolean shizukuKeyGuardActive = false;

    /** 保障二：通知使用权与降级热备状态。 */
    static volatile boolean noticeGranted = false;
    static volatile boolean fallbackActive = false;

    /** 蓝牙/有线耳机连接状态（零权限 AudioDeviceCallback）。 */
    static volatile boolean headsetConnected = false;
    static volatile String headsetName = "";

    /** 统计数据。 */
    static volatile int totalCount = 0;
    static volatile int markedCount = 0;
    static volatile int blockedCount = 0;

    /**
     * 当前生效通道：
     * OFF / SHIZUKU / SHIZUKU_POLICY / FALLBACK_NOTICE / FALLBACK_BASIC / DEGRADED
     */
    static volatile String mode = "OFF";
    static volatile String note = "";
    static volatile String lastEvent = "";
    static volatile long lastRunAt = 0L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArraySet<Runnable> LISTENERS =
            new CopyOnWriteArraySet<Runnable>();

    private GuardState() {
    }

    static void addListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.add(listener);
        }
    }

    static void removeListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    static void notifyChanged() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                for (Runnable r : LISTENERS) {
                    try {
                        r.run();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
