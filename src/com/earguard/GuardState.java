package com.earguard;

/**
 * 进程内的极简状态。界面每 600ms 读一次刷新，不做观察者回调，
 * 简单、不会因为回调忘记注销而泄漏。
 *
 * 注意：这里只放「展示用」的状态，真正的判定逻辑在 GuardEngine 里。
 */
final class GuardState {

    /** 用户意图：防护是否打开。持久化在 SharedPreferences。 */
    static volatile boolean enabled = false;

    /** Shizuku binder 是否在位。 */
    static volatile boolean shizukuReady = false;
    /** Shizuku 提供的身份（2000 = shell/ADB，0 = root）。 */
    static volatile int shizukuUid = -1;
    /** Shizuku 权限是否已授予（界面据此变绿）。 */
    static volatile boolean shizukuGranted = false;

    /** 通知使用权是否已授予（枚举媒体会话的前提）。 */
    static volatile boolean noticeGranted = false;

    /** 最近一次 reconcile 的统计。 */
    static volatile int totalCount = 0;
    static volatile int markedCount = 0;

    /** OFF / ACTIVE / DEGRADED / FAILED。 */
    static volatile String mode = "OFF";
    /** 给人看的一句话说明。 */
    static volatile String note = "";
    /** 最近一次触发来源，排障时有用。 */
    static volatile String lastEvent = "";
    static volatile long lastRunAt = 0L;

    private GuardState() {
    }
}
