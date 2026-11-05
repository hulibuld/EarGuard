package com.earguard.shizuku;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EarGuard v2.0 · Reconciler —— 全量打标版
 *
 * 三条设计约束（依据 HANDOFF 第 5.3 / 7.1 节）：
 *   ① 零例外：所有会话（含自身、电话、导航、SystemUI）一律打 policies = 3；
 *   ② 不打白名单、不造自己的 MediaSession、不放静音脉冲；
 *   ③ 不做光感 / 入耳检测诊断（目标耳机没有这个器件，症状 100% 是 AVRCP 媒体键）。
 *
 * AOSP 依据（main 分支）：
 *   MediaSessionStack.java:196-229   带 IGNORE_BUTTON_SESSION 的候选被跳过；
 *                                    全部标记 → 循环走完无 return，button session 为 null
 *   MediaSessionStack.java:232-241   被标记的正是当前 button session 时立即置 null
 *   MediaSessionService.java:2653    session == null 且 holder == null → 按键被系统丢弃
 *   MediaSessionRecord.java:1174/1214 IGNORE_BUTTON_RECEIVER 只阻止「之后设置」receiver，
 *                                    不清已有 holder → 故保留加固模式开关
 */
public final class Reconciler {

    /** 1<<0 IGNORE_BUTTON_RECEIVER | 1<<1 IGNORE_BUTTON_SESSION = 3。别写成 1 或 2。 */
    public static final int POLICY_ALL = 3;

    /**
     * v2.0 主线 = false：所有会话一律打标，零音频流。
     * 仅当真机自检发现系统仍把按键交给 mLastMediaButtonReceiverHolder 时改为 true：
     *   自己的会话不打标 + setMediaButtonReceiver 指向自己 + 极短静音脉冲，
     *   让 session != null 抢在 holder 分支之前。其余会话仍全部打 3，无白名单。
     */
    public static final boolean OWN_SESSION_MODE = false;

    private static final String OWN_PKG = "com.earguard";
    private static final long PULSE_MS = 150L;
    private static final int MAX_ROUNDS = 3;

    public interface Bridge {
        /** 返回设置后回读到的实际 policies；负数表示调用失败。 */
        int setPolicies(byte[] tokenParcel, int policies);

        /** 无权限校验、无副作用读；负数表示调用失败。 */
        int getPolicies(byte[] tokenParcel);
    }

    public interface Sessions {
        List<SessionInfo> getActiveSessions();
    }

    /** 仅 OWN_SESSION_MODE 需要；v2.0 可传 null。实现不得调用 setVolume(0)。 */
    public interface Pulse {
        void play(long ms);
    }

    /** 可选：探测当前 media button session 是否为空。无法探测时返回 null。 */
    public interface Diagnostics {
        Boolean buttonSessionIsEmpty();
    }

    public static final class SessionInfo {
        public String pkg;
        public byte[] tokenParcel;

        public SessionInfo() {
        }

        public SessionInfo(String pkg, byte[] tokenParcel) {
            this.pkg = pkg;
            this.tokenParcel = tokenParcel;
        }
    }

    public static final class Report {
        /** ACTIVE / DEGRADED / FAILED。 */
        public String mode;
        /** 本次枚举到的会话数。 */
        public int total;
        /** 成功打上 bit1 的会话数。 */
        public int marked;
        /** 调用失败（多为 token 已失效）的会话数。 */
        public int recycled;
        public boolean buttonSessionEmpty;
        public String note;

        @Override
        public String toString() {
            return "mode=" + mode + " total=" + total + " marked=" + marked
                    + " recycled=" + recycled + " buttonSessionEmpty=" + buttonSessionEmpty
                    + (note == null ? "" : " note=" + note);
        }
    }

    private final Bridge bridge;
    private final Sessions sessions;
    private final Pulse pulse;
    private final Diagnostics diag;

    /** 已打标记的 token 快照，用于关闭防护时精确还原（key = token 字节内容摘要）。 */
    private final Map<String, byte[]> markedTokens = new HashMap<String, byte[]>();
    private final Set<String> seenThisRound = new HashSet<String>();

    private Report last;

    public Reconciler(Bridge b, Sessions s, Pulse p, Diagnostics d) {
        bridge = b;
        sessions = s;
        pulse = p;
        diag = d;
    }

    /** 兼容两参构造（v2.0 常用）。 */
    public Reconciler(Bridge b, Sessions s) {
        this(b, s, null, null);
    }

    public Report lastReport() {
        return last;
    }

    /** 事件入口：服务启动 / 会话变化 / 屏幕解锁 / ACL 连接 / Shizuku 重绑 / 低频兜底。 */
    public Report reconcile() {
        Report r = new Report();
        List<SessionInfo> all;
        try {
            all = sessions.getActiveSessions();
        } catch (RuntimeException e) {
            r.mode = "FAILED";
            r.note = "枚举会话失败: " + e;
            return last = r;
        }
        if (all == null || all.isEmpty()) {
            // 没有活跃会话时无需动作；等 OnActiveSessionsChangedListener 回调再补打标。
            r.mode = "DEGRADED";
            r.note = "当前无活跃会话";
            return last = r;
        }
        r.total = all.size();
        seenThisRound.clear();

        // ① 全量打标：零例外。不按包名排除，电话 / 导航 / SystemUI / 自身同样打。
        for (SessionInfo s : all) {
            if (s == null || s.tokenParcel == null || s.tokenParcel.length == 0) {
                r.recycled++;
                continue;
            }
            String key = Arrays.toString(s.tokenParcel);
            if (seenThisRound.add(key)) {
                markedTokens.put(key, s.tokenParcel);
            }

            if (OWN_SESSION_MODE && OWN_PKG.equals(s.pkg)) {
                // 加固模式唯一的例外：自己的会话必须保持未打标，才能当 button session。
                safeSet(s.tokenParcel, 0);
                continue;
            }
            int actual = safeSet(s.tokenParcel, POLICY_ALL);
            if (actual >= 0 && (actual & 2) != 0) {
                r.marked++;
            } else {
                r.recycled++;
            }
        }

        // ② 全量回读校验：除加固模式下的自己，每一个都必须带 bit1。
        int verified = 0;
        for (SessionInfo s : all) {
            if (s == null || s.tokenParcel == null || s.tokenParcel.length == 0) {
                continue;
            }
            if (OWN_SESSION_MODE && OWN_PKG.equals(s.pkg)) {
                continue;
            }
            int v = safeGet(s.tokenParcel);
            if (v >= 0 && (v & 2) != 0) {
                verified++;
            }
        }

        // ③ 加固模式：脉冲把自己 UID 送进真实播放队列，最多重算 3 轮。v2.0 不执行。
        if (OWN_SESSION_MODE && pulse != null) {
            for (int i = 0; i < MAX_ROUNDS; i++) {
                if (!isButtonSessionEmpty()) {
                    break;
                }
                pulse.play(PULSE_MS);
                for (SessionInfo s : all) {
                    if (s == null || s.tokenParcel == null) {
                        continue;
                    }
                    if (OWN_PKG.equals(s.pkg)) {
                        continue;
                    }
                    safeSet(s.tokenParcel, POLICY_ALL);
                }
            }
        }

        // ④ 状态判定
        Boolean empty = (diag == null) ? null : diag.buttonSessionIsEmpty();
        r.buttonSessionEmpty = Boolean.TRUE.equals(empty);
        if (verified == 0) {
            r.mode = "FAILED";
            r.note = "策略回读全部失败：检查 Shizuku / 系统接口 / token 有效性";
        } else if (verified < r.total - (OWN_SESSION_MODE ? 1 : 0)) {
            r.mode = "DEGRADED";
            r.note = "部分会话打标失败（多为 token 已失效，等下次事件重打）";
        } else if (OWN_SESSION_MODE && Boolean.TRUE.equals(empty)) {
            r.mode = "DEGRADED";
            r.note = "加固模式未收敛到自己的会话，检查脉冲与 setMediaButtonReceiver";
        } else if (!OWN_SESSION_MODE && Boolean.FALSE.equals(empty)) {
            r.mode = "ACTIVE";
            r.note = "策略已全部落地，但 button session 非空：真机发键自检，若漏键请启用加固模式";
        } else {
            r.mode = "ACTIVE";
            r.note = (diag == null)
                    ? "策略已全部落地（未探测 button session 归属）"
                    : "策略已全部落地，按键投递目标已清空";
        }
        return last = r;
    }

    /**
     * 关闭防护 / 一键重置：只对「本次会话里确实被本 App 打过标记」的 token 还原，
     * 不去动别的 App 或系统自己设置的策略。策略本身是内存态，重启自动清零。
     */
    public int reset() {
        int ok = 0;
        List<String> dead = new ArrayList<String>();
        for (Map.Entry<String, byte[]> e : markedTokens.entrySet()) {
            int v = safeSet(e.getValue(), 0);
            if (v == 0) {
                ok++;
            } else {
                dead.add(e.getKey());
            }
        }
        // 还原失败的多半是 token 已失效，其会话对象也没了，无需保留。
        for (String k : dead) {
            markedTokens.remove(k);
        }
        markedTokens.clear();
        last = null;
        return ok;
    }

    /** 供诊断页展示：当前已被本 App 标记的会话数。 */
    public int markedCount() {
        return markedTokens.size();
    }

    private boolean isButtonSessionEmpty() {
        if (diag == null) {
            return false;
        }
        return Boolean.TRUE.equals(diag.buttonSessionIsEmpty());
    }

    private int safeSet(byte[] token, int policies) {
        try {
            return bridge.setPolicies(token, policies);
        } catch (RuntimeException e) {
            // setSessionPolicies 实现里 record.getUserId() 在判空之前调用，
            // 传失效 token 会抛异常；必须吞掉并等下次重新枚举，不能让 reconcile 崩掉。
            return -1;
        }
    }

    private int safeGet(byte[] token) {
        try {
            return bridge.getPolicies(token);
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
