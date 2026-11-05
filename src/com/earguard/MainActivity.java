package com.earguard;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 界面与授权入口。只做三件事：
 *   ① 显示状态（Shizuku 是否连上、通知使用权是否给了、标了多少个会话）；
 *   ② 提供授权与重置按钮；
 *   ③ 开启/关闭防护的总开关。
 *
 * 状态读取沿用 v1 的做法：每 600ms 轮询一次进程内静态状态，不用观察者回调。
 * 这是 UI 侧的轮询，不涉及系统调用，不耗电。
 */
public class MainActivity extends Activity {

    private static final int REQ_SHIZUKU = 1001;

    private TextView toggle;
    private TextView status;
    private TextView counter;
    private TextView diag;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            render();
            ui.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        toggle = (TextView) findViewById(R.id.toggle);
        status = (TextView) findViewById(R.id.status);
        counter = (TextView) findViewById(R.id.counter);
        diag = (TextView) findViewById(R.id.diag);

        GuardEngine.get(this).start();

        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine engine = GuardEngine.get(MainActivity.this);
                engine.setEnabled(!engine.isEnabled());
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        render();
                    }
                }, 200);
            }
        });

        findViewById(R.id.btn_shizuku).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).requestShizukuPermission(REQ_SHIZUKU);
                Toast.makeText(MainActivity.this, R.string.toast_shizuku, Toast.LENGTH_SHORT).show();
            }
        });

        findViewById(R.id.btn_auto).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).autoGrantNotificationAccess();
                Toast.makeText(MainActivity.this, R.string.toast_auto, Toast.LENGTH_SHORT).show();
            }
        });

        findViewById(R.id.btn_notice).setOnClickListener(new View.OnClickListener() {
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

        findViewById(R.id.btn_reset).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GuardEngine.get(MainActivity.this).reset();
                Toast.makeText(MainActivity.this, R.string.toast_reset, Toast.LENGTH_SHORT).show();
            }
        });

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        GuardEngine.get(this).start();
        render();
        ui.removeCallbacks(refresher);
        ui.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresher);
    }

    private void render() {
        boolean on = GuardState.enabled;
        toggle.setText(on ? R.string.btn_on : R.string.btn_off);
        toggle.setBackgroundResource(on ? R.drawable.bg_on : R.drawable.bg_off);
        status.setText(describeStatus());
        counter.setText(getString(R.string.marked_fmt, GuardState.markedCount, GuardState.totalCount));
        diag.setText(describeDiag());
    }

    private String describeStatus() {
        if (!GuardState.enabled) {
            return getString(R.string.status_off);
        }
        String mode = (GuardState.mode == null) ? "" : GuardState.mode;
        if ("ACTIVE".equals(mode)) {
            return getString(R.string.status_on);
        }
        if ("DEGRADED".equals(mode)) {
            return "降级运行：" + safeNote();
        }
        if ("FAILED".equals(mode)) {
            return "没有生效：" + safeNote();
        }
        return "等待中：" + safeNote();
    }

    private String safeNote() {
        String n = GuardState.note;
        return (n == null || n.length() == 0) ? "（暂无说明）" : n;
    }

    private String describeDiag() {
        StringBuilder sb = new StringBuilder();
        sb.append("Shizuku：");
        if (GuardState.shizukuReady) {
            sb.append("已连接，uid=").append(GuardState.shizukuUid);
        } else {
            sb.append("未连接");
        }
        sb.append('\n').append("通知使用权：")
                .append(GuardState.noticeGranted ? "已授予" : "未授予");
        sb.append('\n').append("模式：")
                .append(GuardState.mode == null ? "OFF" : GuardState.mode);
        if (GuardState.lastEvent != null && GuardState.lastEvent.length() > 0) {
            sb.append('\n').append("最近触发：").append(GuardState.lastEvent);
        }
        if (GuardState.note != null && GuardState.note.length() > 0) {
            sb.append('\n').append("说明：").append(GuardState.note);
        }
        return sb.toString();
    }
}
