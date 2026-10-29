package com.earguard;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final int REQ_NOTIFICATIONS = 100;

    private TextView toggle;
    private TextView status;
    private TextView counter;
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

        toggle = findViewById(R.id.toggle);
        status = findViewById(R.id.status);
        counter = findViewById(R.id.counter);

        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (GuardState.running) {
                    stopGuard();
                } else {
                    startGuard();
                }
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        render();
                    }
                }, 150);
            }
        });

        askNotificationPermission();
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
        ui.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresher);
    }

    private void startGuard() {
        askNotificationPermission();
        Intent intent = new Intent(this, GuardService.class).setAction(GuardService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void stopGuard() {
        Intent intent = new Intent(this, GuardService.class).setAction(GuardService.ACTION_STOP);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_NOTIFICATIONS);
            }
        }
    }

    private void render() {
        boolean on = GuardState.running;

        toggle.setText(on ? R.string.btn_on : R.string.btn_off);
        toggle.setBackgroundResource(on ? R.drawable.bg_on : R.drawable.bg_off);
        status.setText(on ? R.string.status_on : R.string.status_off);

        long n = GuardState.blocked;
        if (on && n > 0) {
            counter.setVisibility(View.VISIBLE);
            counter.setText(getString(R.string.counter, n));
        } else {
            counter.setVisibility(View.GONE);
        }
    }
}
