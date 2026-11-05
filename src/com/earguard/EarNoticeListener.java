package com.earguard;

import android.content.ComponentName;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.List;

/**
 * 通知使用权服务。它在这个 App 里只做两件事：
 *   ① 用通知使用权枚举出所有活跃的 MediaController
 *      （Shell 身份做不到，见 HANDOFF 3.3 节的权限矩阵）；
 *   ② 监听会话变化，一变就叫醒 GuardEngine 给新会话补打标记。
 *
 * 注意 API 形状：MediaSessionManager 给的是 MediaController，不是 MediaSession.Token。
 * 包名从 controller.getPackageName() 取，token 用 controller.getSessionToken()。
 *
 * 隐私：不读任何通知内容。onNotificationPosted / onNotificationRemoved 都是空实现。
 */
public class EarNoticeListener extends NotificationListenerService {

    private static volatile EarNoticeListener sInstance;

    private MediaSessionManager msm;
    private ComponentName component;
    private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;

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
        GuardState.noticeGranted = true;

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
                    // 新会话一出现就得立刻补打标记，否则它会在下一次重算时成为按键接收方。
                    GuardEngine.get(EarNoticeListener.this).requestReconcile("会话变化");
                }
            };
            try {
                msm.addOnActiveSessionsChangedListener(sessionsListener, component);
            } catch (Throwable ignored) {
                // 某些 ROM 在该组件未完全就绪时会抛异常，等下一次 onListenerConnected 再试
            }
        }

        GuardEngine.get(this).requestReconcile("通知使用权已连接");
    }

    @Override
    public void onListenerDisconnected() {
        GuardState.noticeGranted = false;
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
        // 不读通知内容，故意留空。
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 不读通知内容，故意留空。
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
