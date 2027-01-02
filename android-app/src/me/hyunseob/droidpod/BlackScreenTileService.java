package me.hyunseob.droidpod;

import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** Quick Settings tile shortcut for DroidDive AMOLED Black Screen. */
public final class BlackScreenTileService extends TileService {
    private static final int REQ_CODE = 2101;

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
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.black_screen_unavailable, Toast.LENGTH_LONG).show();
            refreshTile();
            return;
        }
        unlockAndRun(() -> {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax != null && ax.blackScreen != null) {
                ax.closeBlackScreen(ax.blackScreen, true);
                refreshTile();
                return;
            }
            if (ax == null || Prefs.isPaused(this)) {
                Toast.makeText(this, R.string.black_screen_unavailable, Toast.LENGTH_LONG).show();
                refreshTile();
                return;
            }
            if (!BridgeState.get().serviceRunning) {
                BridgeService.ensureStarted(this);
            }
            QuickTiles.startActionAndCollapse(this, QuickTileActionActivity.ACTION_START_BLACK_SCREEN, REQ_CODE);
        });
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_black_screen));
        tile.setLabel(getString(R.string.tile_black_screen_label));

        String subtitle;
        if (Build.VERSION.SDK_INT < 33) {
            tile.setState(Tile.STATE_UNAVAILABLE);
            subtitle = getString(R.string.tile_requires_android_13);
        } else {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax == null) {
                tile.setState(Tile.STATE_UNAVAILABLE);
                subtitle = getString(R.string.tile_accessibility_needed);
            } else if (!BridgeState.get().serviceRunning || Prefs.isPaused(this)) {
                tile.setState(Tile.STATE_UNAVAILABLE);
                subtitle = getString(R.string.tile_paused);
            } else if (ax.blackScreen != null) {
                tile.setState(Tile.STATE_ACTIVE);
                subtitle = getString(R.string.tile_state_on);
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                subtitle = getString(R.string.tile_state_off);
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(subtitle);
        }
        tile.updateTile();
    }
}
