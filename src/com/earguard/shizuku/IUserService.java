package com.earguard.shizuku;

import android.media.session.MediaSession;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * EarGuard 用户服务接口（手写标准 Binder 协议，兼容无 Gradle 手工构建）。
 *
 * 约定：
 *  - 方法交易码从 IBinder.FIRST_CALL_TRANSACTION(1) 起依次递增；
 *  - destroy() 用 16777114（Shizuku UserService 保留销毁码）。
 */
public interface IUserService extends IInterface {

    String DESCRIPTOR = "com.earguard.shizuku.IUserService";

    /** Shizuku 用来销毁用户服务的固定交易码。 */
    int TRANSACTION_destroy = 16777114;
    int TRANSACTION_setPolicies = IBinder.FIRST_CALL_TRANSACTION;                    // 1
    int TRANSACTION_getPolicies = IBinder.FIRST_CALL_TRANSACTION + 1;                // 2
    int TRANSACTION_allowNotificationListener = IBinder.FIRST_CALL_TRANSACTION + 2;  // 3
    int TRANSACTION_dumpMediaSessions = IBinder.FIRST_CALL_TRANSACTION + 3;          // 4
    int TRANSACTION_setMediaKeyGuardEnabled = IBinder.FIRST_CALL_TRANSACTION + 4;    // 5
    int TRANSACTION_isMediaKeyGuardActive = IBinder.FIRST_CALL_TRANSACTION + 5;      // 6
    int TRANSACTION_getMediaKeyBlockedCount = IBinder.FIRST_CALL_TRANSACTION + 6;    // 7

    /** 停止用户服务（Shizuku 在版本变化或解绑时调用）。 */
    void destroy() throws RemoteException;

    /** 给一个会话打策略；返回设置后回读到的实际 policies，负数表示失败。 */
    int setPolicies(MediaSession.Token token, int policies) throws RemoteException;

    /** 只读回读策略；负数表示失败。无权限校验、无副作用。 */
    int getPolicies(MediaSession.Token token) throws RemoteException;

    /** 让 shell 侧执行 cmd notification allow_listener；返回进程退出码。 */
    int allowNotificationListener(String component, int userId) throws RemoteException;

    /** 诊断用：返回 dumpsys media_session 的文本（截断）。 */
    String dumpMediaSessions() throws RemoteException;

    /** 通过 MediaSessionManager.setOnMediaKeyListener 直接拦截系统级媒体键。 */
    boolean setMediaKeyGuardEnabled(boolean enabled) throws RemoteException;

    /** 查询系统级媒体键拦截监听器是否处于激活状态。 */
    boolean isMediaKeyGuardActive() throws RemoteException;

    /** 获取本次开启以来 Shizuku 侧已拦截的媒体键次数。 */
    int getMediaKeyBlockedCount() throws RemoteException;

    /** Binder 桩：运行在 shell 侧的用户服务进程里。 */
    abstract class Stub extends Binder implements IUserService {

        public Stub() {
            this.attachInterface(this, DESCRIPTOR);
        }

        public static IUserService asInterface(IBinder obj) {
            if (obj == null) {
                return null;
            }
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin instanceof IUserService) {
                return (IUserService) iin;
            }
            return new Proxy(obj);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            switch (code) {
                case TRANSACTION_destroy: {
                    data.enforceInterface(DESCRIPTOR);
                    destroy();
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
                case TRANSACTION_setPolicies: {
                    data.enforceInterface(DESCRIPTOR);
                    MediaSession.Token token = readToken(data);
                    int policies = data.readInt();
                    int result = setPolicies(token, policies);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result);
                    }
                    return true;
                }
                case TRANSACTION_getPolicies: {
                    data.enforceInterface(DESCRIPTOR);
                    MediaSession.Token token = readToken(data);
                    int result = getPolicies(token);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result);
                    }
                    return true;
                }
                case TRANSACTION_allowNotificationListener: {
                    data.enforceInterface(DESCRIPTOR);
                    String component = data.readString();
                    int userId = data.readInt();
                    int result = allowNotificationListener(component, userId);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result);
                    }
                    return true;
                }
                case TRANSACTION_dumpMediaSessions: {
                    data.enforceInterface(DESCRIPTOR);
                    String result = dumpMediaSessions();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeString(result);
                    }
                    return true;
                }
                case TRANSACTION_setMediaKeyGuardEnabled: {
                    data.enforceInterface(DESCRIPTOR);
                    boolean enabled = data.readInt() != 0;
                    boolean result = setMediaKeyGuardEnabled(enabled);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result ? 1 : 0);
                    }
                    return true;
                }
                case TRANSACTION_isMediaKeyGuardActive: {
                    data.enforceInterface(DESCRIPTOR);
                    boolean result = isMediaKeyGuardActive();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result ? 1 : 0);
                    }
                    return true;
                }
                case TRANSACTION_getMediaKeyBlockedCount: {
                    data.enforceInterface(DESCRIPTOR);
                    int result = getMediaKeyBlockedCount();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(result);
                    }
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }

        private static MediaSession.Token readToken(Parcel data) {
            if (data.readInt() != 0) {
                return MediaSession.Token.CREATOR.createFromParcel(data);
            }
            return null;
        }

        private static void writeToken(Parcel data, MediaSession.Token token) {
            if (token != null) {
                data.writeInt(1);
                token.writeToParcel(data, 0);
            } else {
                data.writeInt(0);
            }
        }

        /** Binder 代理：运行在 App 侧，把调用转成 transact。 */
        private static final class Proxy implements IUserService {

            private final IBinder mRemote;

            Proxy(IBinder remote) {
                mRemote = remote;
            }

            @Override
            public IBinder asBinder() {
                return mRemote;
            }

            @Override
            public void destroy() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    mRemote.transact(TRANSACTION_destroy, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int setPolicies(MediaSession.Token token, int policies) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    writeToken(data, token);
                    data.writeInt(policies);
                    mRemote.transact(TRANSACTION_setPolicies, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int getPolicies(MediaSession.Token token) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    writeToken(data, token);
                    mRemote.transact(TRANSACTION_getPolicies, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int allowNotificationListener(String component, int userId)
                    throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(component);
                    data.writeInt(userId);
                    mRemote.transact(TRANSACTION_allowNotificationListener, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String dumpMediaSessions() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    mRemote.transact(TRANSACTION_dumpMediaSessions, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean setMediaKeyGuardEnabled(boolean enabled) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(enabled ? 1 : 0);
                    mRemote.transact(TRANSACTION_setMediaKeyGuardEnabled, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean isMediaKeyGuardActive() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    mRemote.transact(TRANSACTION_isMediaKeyGuardActive, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int getMediaKeyBlockedCount() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    mRemote.transact(TRANSACTION_getMediaKeyBlockedCount, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}
