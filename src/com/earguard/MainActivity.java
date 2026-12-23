package com.earguard;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * EarGuard v2.5 主界面：
 *  - 事件驱动渲染（通过 GuardState.addListener 实时更新，彻底移除 600ms 轮询）；
 *  - 卡片式“双重保障”实时诊断与一键直达授权；
 *  - 蓝牙耳机连接徽章 + 耳机断开自动关闭防护开关 + 可折叠诊断面板。
 */
public class MainActivity extends Activity {

    private static final int REQ_SHIZUKU = 1001;
    private static final long STATS_SYNC_MS = 2000L;

    private TextView chipHeadset;
    private TextView toggle;
    private TextView status;
    private TextView counter;

    private View dotShizuku;
    private TextView descShizuku;
    private TextView btnShizuku;

    private View dotNotice;
    private TextView descNotice;
    private TextView btnAuto;
    private TextView btnNotice;

    private Switch switchAutoOff;
    private TextView diagHeader;
    private TextView diag;

    private boolean diagExpanded = false;
    private boolean updatingSwitch = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Runnable stateListener = new Runnable() {
        @Override
        public void run() {
            render();
        }
    };

    /** 仅在界面前台且 Shizuku 拦截激活时低频拉取一次远端拦截计数，平时不跑。 */
    private final Runnable statsSyncTask = new Runnable() {
        @Override
        public void run() {
            if (GuardState.enabled && GuardState.shizukuKeyGuardActive) {
                GuardEngine.get(MainActivity.this).syncStatsAsync();
                mainHandler.postDelayed(this, STATS_SYNC_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        chipHeadset = (TextView) findViewById(R.id.chip_headset);
        toggle = (TextView) findViewById(R.id.toggle);
        status = (TextView) findViewById(R.id.status);
        counter = (TextView) findViewById(R.id.counter);

        dotShizuku = findViewById(R.id.dot_shizuku);
        descShizuku = (TextView) findViewById(R.id.desc_shizuku);
        btnShizuku = (TextView) findViewById(R.id.btn_shizuku);

        dotNotice = findViewById(R.id.dot_notice);
        descNotice = (TextView) findViewById(R.id.desc_notice);
        btnAuto = (TextView) findViewById(R.id.btn_auto);
        btnNotice = (TextView) findViewById(R.id.btn_notice);

        switchAutoOff = (Switch) findViewById(R.id.switch_auto_off);
        diagHeader = (TextView) findViewById(R.id.diag_header);
        diag = (TextView) findViewById(R.id.diag);

        GuardEngine.get(this).start();

        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine engine = GuardEngine.get(MainActivity.this);
                engine.setEnabled(!engine.isEnabled());
            }
        });

        btnShizuku.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).requestShizukuPermission(REQ_SHIZUKU);
                Toast.makeText(MainActivity.this, R.string.toast_shizuku, Toast.LENGTH_SHORT).show();
            }
        });

        btnAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).autoGrantNotificationAccess();
                Toast.makeText(MainActivity.this, R.string.toast_auto, Toast.LENGTH_SHORT).show();
            }
        });

        btnNotice.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, R.string.toast_notice_fail,
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        switchAutoOff.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingSwitch) {
                    return;
                }
                GuardEngine.get(MainActivity.this).setAutoOffOnDisconnect(isChecked);
            }
        });

        findViewById(R.id.btn_reset).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).reset();
                Toast.makeText(MainActivity.this, R.string.toast_reset, Toast.LENGTH_SHORT).show();
            }
        });

        diagHeader.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                diagExpanded = !diagExpanded;
                diag.setVisibility(diagExpanded ? View.VISIBLE : View.GONE);
                diagHeader.setText(diagExpanded ? R.string.section_diag_open : R.string.section_diag);
            }
        });

        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        GuardState.addListener(stateListener);
        GuardEngine.get(this).start();
        render();
        scheduleStatsSyncIfNeeded();
    }

    @Override
    protected void onStop() {
        super.onStop();
        GuardState.removeListener(stateListener);
        mainHandler.removeCallbacks(statsSyncTask);
    }

    private void scheduleStatsSyncIfNeeded() {
        mainHandler.removeCallbacks(statsSyncTask);
        if (GuardState.enabled && GuardState.shizukuKeyGuardActive) {
            mainHandler.postDelayed(statsSyncTask, STATS_SYNC_MS);
        }
    }

    private void render() {
        boolean on = GuardState.enabled;
        String mode = (GuardState.mode == null) ? "OFF" : GuardState.mode;
        boolean shizukuActive = "SHIZUKU".equals(mode) || "SHIZUKU_POLICY".equals(mode);

        // 1. 顶部蓝牙耳机胶囊
        if (GuardState.headsetConnected) {
            String label = (GuardState.headsetName != null && GuardState.headsetName.length() > 0)
                    ? GuardState.headsetName
                    : getString(R.string.headset_connected);
            chipHeadset.setText(label);
            chipHeadset.setBackgroundResource(R.drawable.bg_pill_ok);
            chipHeadset.setTextColor(getColor(R.color.pill_ok_text));
        } else {
            chipHeadset.setText(R.string.headset_disconnected);
            chipHeadset.setBackgroundResource(R.drawable.bg_pill_idle);
            chipHeadset.setTextColor(getColor(R.color.pill_idle_text));
        }

        // 2. 主圆形开关与状态说明
        if (!on) {
            toggle.setText(R.string.btn_off);
            toggle.setContentDescription(getString(R.string.btn_off));
            toggle.setBackgroundResource(R.drawable.bg_toggle_off);
            status.setText(R.string.status_off);
            counter.setVisibility(View.GONE);
        } else if (shizukuActive) {
            toggle.setText(R.string.btn_on);
            toggle.setContentDescription(getString(R.string.btn_on));
            toggle.setBackgroundResource(R.drawable.bg_toggle_shizuku);
            status.setText(R.string.status_shizuku);
            renderCounter(true);
        } else {
            toggle.setText(R.string.btn_on);
            toggle.setContentDescription(getString(R.string.btn_on));
            toggle.setBackgroundResource(R.drawable.bg_toggle_fallback);
            status.setText(R.string.status_fallback);
            renderCounter(false);
        }

        // 3. 保障 ①：Shizuku 状态行
        if (GuardState.shizukuReady && GuardState.shizukuGranted) {
            dotShizuku.setBackgroundResource(R.drawable.dot_ok);
            descShizuku.setText(getString(R.string.shizuku_desc_ok, GuardState.shizukuUid));
            btnShizuku.setText(R.string.action_ready);
            btnShizuku.setBackgroundResource(R.drawable.bg_pill_ok);
            btnShizuku.setTextColor(getColor(R.color.pill_ok_text));
        } else if (GuardState.shizukuReady) {
            dotShizuku.setBackgroundResource(R.drawable.dot_warn);
            descShizuku.setText(R.string.shizuku_desc_need_perm);
            btnShizuku.setText(R.string.action_grant);
            btnShizuku.setBackgroundResource(R.drawable.bg_pill_warn);
            btnShizuku.setTextColor(getColor(R.color.pill_warn_text));
        } else {
            dotShizuku.setBackgroundResource(R.drawable.dot_idle);
            descShizuku.setText(R.string.shizuku_desc_offline);
            btnShizuku.setText(R.string.action_open_shizuku);
            btnShizuku.setBackgroundResource(R.drawable.bg_pill_idle);
            btnShizuku.setTextColor(getColor(R.color.pill_idle_text));
        }

        // 4. 保障 ②：通知使用权状态行
        boolean notice = GuardState.noticeGranted
                || GuardEngine.get(this).hasNotificationAccess();
        if (notice) {
            dotNotice.setBackgroundResource(R.drawable.dot_ok);
            descNotice.setText(R.string.notice_desc_ok);
            btnAuto.setVisibility(View.GONE);
            btnNotice.setText(R.string.action_view);
            btnNotice.setBackgroundResource(R.drawable.bg_pill_ok);
            btnNotice.setTextColor(getColor(R.color.pill_ok_text));
        } else {
            dotNotice.setBackgroundResource(R.drawable.dot_idle);
            descNotice.setText(R.string.notice_desc_off);
            boolean canAuto = GuardState.shizukuReady && GuardState.shizukuGranted;
            btnAuto.setVisibility(canAuto ? View.VISIBLE : View.GONE);
            btnAuto.setText(R.string.action_auto_grant);
            btnAuto.setBackgroundResource(R.drawable.bg_pill_warn);
            btnAuto.setTextColor(getColor(R.color.pill_warn_text));
            btnNotice.setText(R.string.action_manual);
            btnNotice.setBackgroundResource(R.drawable.bg_pill_idle);
            btnNotice.setTextColor(getColor(R.color.pill_idle_text));
        }

        // 5. 自动关闭开关
        updatingSwitch = true;
        switchAutoOff.setChecked(GuardState.autoOffOnDisconnect);
        updatingSwitch = false;

        // 6. 诊断详情
        diag.setText(buildDiagText(notice));
        scheduleStatsSyncIfNeeded();
    }

    private void renderCounter(boolean shizukuActive) {
        StringBuilder sb = new StringBuilder();
        sb.append(shizukuActive ? "当前引擎：Shizuku 系统层" : "当前引擎：通知热备通道");
        if (GuardState.blockedCount > 0) {
            sb.append(" · 已挡住 ").append(GuardState.blockedCount).append(" 次误触");
        } else if (GuardState.markedCount > 0) {
            sb.append(" · 已加固 ").append(GuardState.markedCount)
                    .append('/').append(GuardState.totalCount).append(" 个会话");
        }
        counter.setText(sb.toString());
        counter.setVisibility(View.VISIBLE);
    }

    private String buildDiagText(boolean notice) {
        StringBuilder sb = new StringBuilder();
        sb.append("生效通道：").append(GuardState.mode);
        sb.append("\nShizuku：").append(GuardState.shizukuReady
                ? ("已连接 uid=" + GuardState.shizukuUid
                + (GuardState.shizukuGranted ? "（已授权）" : "（未授权）"))
                : "未连接");
        sb.append("\n系统级键监听：").append(GuardState.shizukuKeyGuardActive ? "运行中" : "未激活");
        sb.append("\n通知使用权：").append(notice ? "已授予" : "未授予");
        sb.append("\n兜底热备会话：").append(GuardState.fallbackActive ? "已接管" : "待命");
        sb.append("\n本次拦截次数：").append(GuardState.blockedCount);
        if (GuardState.totalCount > 0) {
            sb.append("\n会话策略标记：").append(GuardState.markedCount)
                    .append('/').append(GuardState.totalCount);
        }
        if (GuardState.lastEvent != null && GuardState.lastEvent.length() > 0) {
            sb.append("\n最近事件：").append(GuardState.lastEvent);
        }
        if (GuardState.note != null && GuardState.note.length() > 0) {
            sb.append("\n说明：").append(GuardState.note);
        }
        return sb.toString();
    }
}
