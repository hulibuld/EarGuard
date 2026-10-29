package com.earguard;

/**
 * 进程内的极简状态，界面靠读它来刷新。
 * running 表示挡键服务在跑；blocked 表示累计挡掉了多少次耳机按键。
 */
final class GuardState {

    static volatile boolean running = false;
    static volatile long blocked = 0;

    private GuardState() {
    }

    static void reset() {
        running = false;
        blocked = 0;
    }
}
