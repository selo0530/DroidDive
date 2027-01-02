package me.hyunseob.droidpod;

import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** Quick Settings tile shortcut to enable/stop DroidDive Phase 3 Live Vision. */
public final class Phase3TileService extends TileService {
    private static final int REQ_CODE = 2102;

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        refreshTile();
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (LiveVisionCapture.isActive()) {
            LiveVisionCapture.stop(this);
            Toast.makeText(this, R.string.toast_live_vision_stopped, Toast.LENGTH_SHORT).show();
            refreshTile();
            return;
        }
        if (Prefs.isPaused(this)) {
            Toast.makeText(this, R.string.tile_paused_toast, Toast.LENGTH_SHORT).show();
            refreshTile();
            return;
        }
        unlockAndRun(() -> {
            if (!BridgeState.get().serviceRunning) {
                BridgeService.ensureStarted(this);
            }
            QuickTiles.startActionAndCollapse(this, QuickTileActionActivity.ACTION_ENABLE_PHASE3, REQ_CODE);
        });
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_phase3));
        tile.setLabel(getString(R.string.tile_phase3_label));

        String subtitle;
        if (LiveVisionCapture.isActive()) {
            tile.setState(Tile.STATE_ACTIVE);
            subtitle = getString(R.string.tile_state_on);
        } else if (LiveVisionCapture.isConsentPending()) {
            tile.setState(Tile.STATE_INACTIVE);
            subtitle = getString(R.string.tile_state_waiting);
        } else if (Prefs.isPaused(this)) {
            tile.setState(Tile.STATE_UNAVAILABLE);
            subtitle = getString(R.string.tile_paused);
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            subtitle = getString(R.string.tile_state_off);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(subtitle);
        }
        tile.updateTile();
    }
}
