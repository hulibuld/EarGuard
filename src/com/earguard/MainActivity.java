package com.earguard;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 界面与授权入口。
 *
 * 两步授权都要在界面上看得见结果：
 *   ① Shizuku 已授权  -> 按钮变绿
 *   ② 通知使用权已授予 -> 两个对应按钮变绿
 * 否则用户只能靠猜，猜不出「到底是哪一步没成」。
 */
public class MainActivity extends Activity {

    private static final int REQ_SHIZUKU = 1001;

    private static final int COLOR_OK = 0xFF2E7D32;     // 绿
    private static final int COLOR_IDLE = 0xFFEEEEEE;   // 灰
    private static final int TEXT_OK = 0xFFFFFFFF;
    private static final int TEXT_IDLE = 0xFF333333;

    private TextView toggle;
    private TextView status;
    private TextView counter;
    private TextView diag;
    private Button btnShizuku;
    private Button btnAuto;
    private Button btnNotice;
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
        btnShizuku = (Button) findViewById(R.id.btn_shizuku);
        btnAuto = (Button) findViewById(R.id.btn_auto);
        btnNotice = (Button) findViewById(R.id.btn_notice);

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

        // 第①步：Shizuku 授权
        if (GuardState.shizukuGranted) {
            btnShizuku.setText(R.string.btn_shizuku_ok);
            paint(btnShizuku, COLOR_OK, TEXT_OK);
        } else {
            btnShizuku.setText(R.string.btn_shizuku);
            paint(btnShizuku, COLOR_IDLE, TEXT_IDLE);
        }

        // 第②步：通知使用权（服务没连上也读系统设置，保证显示真实状态）
        boolean notice = GuardState.noticeGranted || hasNotificationAccess();
        if (notice) {
            btnAuto.setText(R.string.btn_notice_ok);
            paint(btnAuto, COLOR_OK, TEXT_OK);
            btnNotice.setText(R.string.btn_notice_view);
            paint(btnNotice, COLOR_OK, TEXT_OK);
        } else {
            btnAuto.setText(R.string.btn_auto);
            paint(btnAuto, COLOR_IDLE, TEXT_IDLE);
            btnNotice.setText(R.string.btn_notice);
            paint(btnNotice, COLOR_IDLE, TEXT_IDLE);
        }

        status.setText(describeStatus());
        counter.setText(getString(R.string.marked_fmt, GuardState.markedCount, GuardState.totalCount));
        diag.setText(describeDiag(notice));
    }

    private static void paint(Button b, int bg, int fg) {
        b.setBackgroundColor(bg);
        b.setTextColor(fg);
    }

    /** 直接问系统：本应用在不在「通知使用权」名单里。 */
    private boolean hasNotificationAccess() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(),
                    "enabled_notification_listeners");
            return flat != null && flat.contains(getPackageName());
        } catch (Throwable t) {
            return false;
        }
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

    private String describeDiag(boolean notice) {
        StringBuilder sb = new StringBuilder();
        sb.append("Shizuku 服务：");
        if (GuardState.shizukuReady) {
            sb.append("已连接，uid=").append(GuardState.shizukuUid);
        } else {
            sb.append("未连接");
        }
        sb.append('\n').append("Shizuku 授权：")
                .append(GuardState.shizukuGranted ? "已授予" : "未授予");
        sb.append('\n').append("通知使用权：").append(notice ? "已授予" : "未授予");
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
