package com.earguard;

import android.content.ComponentName;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.List;

/**
 * 通知使用权服务（双重保障的“通知通道”基石）：
 *   ① 枚举所有活跃 MediaController，供 Shizuku 侧进行会话策略打标加固；
 *   ② 监听 OnActiveSessionsChangedListener，一旦有外部播放器抢占队首，
 *      毫秒级唤醒 GuardEngine（既触发 Shizuku 补打标，也在降级模式下触发
 *      FallbackMediaGuard 立即重夺队首）。
 *
 * 隐私：不读任何通知内容，onNotificationPosted / onNotificationRemoved 均留空。
 */
public class EarNoticeListener extends NotificationListenerService {

    private static volatile EarNoticeListener sInstance;

    private MediaSessionManager msm;
    private ComponentName component;
    private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private boolean sawFirstCallback = false;

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        component = new ComponentName(this, EarNoticeListener.class);
    }

    @Override
    public void onDestroy() {
        if (msm != null && sessionsListener != null) {
            try {
                msm.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Throwable ignored) {
            }
        }
        sessionsListener = null;
        msm = null;
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sInstance = this;
        sawFirstCallback = false;
        GuardState.noticeGranted = true;
        GuardState.notifyChanged();

        if (component == null) {
            component = new ComponentName(this, EarNoticeListener.class);
        }
        if (msm == null) {
            msm = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
        }
        if (msm != null && sessionsListener == null) {
            sessionsListener = new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    if (!sawFirstCallback) {
                        sawFirstCallback = true;
                        return;
                    }
                    boolean foreignOnTop = false;
                    if (controllers != null && !controllers.isEmpty()) {
                        try {
                            String topPkg = controllers.get(0).getPackageName();
                            foreignOnTop = topPkg != null && !getPackageName().equals(topPkg);
                        } catch (Throwable ignored) {
                        }
                    }
                    GuardEngine.get(EarNoticeListener.this).onActiveSessionsChanged(foreignOnTop);
                }
            };
            try {
                msm.addOnActiveSessionsChangedListener(sessionsListener, component);
            } catch (Throwable ignored) {
            }
        }

        GuardEngine.get(this).requestReconcile("通知使用权已连接");
    }

    @Override
    public void onListenerDisconnected() {
        GuardState.noticeGranted = false;
        GuardState.notifyChanged();
        if (msm != null && sessionsListener != null) {
            try {
                msm.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Throwable ignored) {
            }
            sessionsListener = null;
        }
        super.onListenerDisconnected();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // 不读取任何通知内容。
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 不读取任何通知内容。
    }

    /** 供 GuardEngine 取当前所有活跃会话控制器；未连接时返回空表。 */
    static List<MediaController> activeControllers() {
        EarNoticeListener inst = sInstance;
        if (inst == null || inst.msm == null || inst.component == null) {
            return new ArrayList<MediaController>();
        }
        try {
            List<MediaController> list = inst.msm.getActiveSessions(inst.component);
            return (list == null) ? new ArrayList<MediaController>() : list;
        } catch (Throwable t) {
            return new ArrayList<MediaController>();
        }
    }
}
