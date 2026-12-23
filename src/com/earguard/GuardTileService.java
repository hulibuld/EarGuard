package com.earguard;

import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * 下拉状态栏快捷开关磁贴：跑步前无需解锁打开 App，下拉一点即开/关。
 */
public class GuardTileService extends TileService {

    static void requestRefresh(Context context) {
        try {
            requestListeningState(context,
                    new ComponentName(context, GuardTileService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        GuardEngine.get(this).start();
        updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        GuardEngine engine = GuardEngine.get(this);
        engine.start();
        engine.setEnabled(!engine.isEnabled());
        updateTile();
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        boolean on = GuardState.enabled;
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(getString(R.string.app_name));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!on) {
                tile.setSubtitle(GuardState.headsetConnected ? "耳机已连 · 未开启" : "未开启");
            } else {
                String engineTag = ("SHIZUKU".equals(GuardState.mode)
                        || "SHIZUKU_POLICY".equals(GuardState.mode))
                        ? "Shizuku"
                        : "通知通道";
                int n = GuardState.blockedCount;
                tile.setSubtitle(n > 0 ? (engineTag + " · 挡 " + n + " 次") : (engineTag + " 防护中"));
            }
        }
        tile.updateTile();
    }
}
