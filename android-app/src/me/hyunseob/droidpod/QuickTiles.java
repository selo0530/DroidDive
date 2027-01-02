package me.hyunseob.droidpod;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.TileService;

/** Shared helpers for DroidDive Quick Settings tiles. */
final class QuickTiles {
    private QuickTiles() {}

    static void requestUpdate(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        requestTile(app, BlackScreenTileService.class);
        requestTile(app, Phase3TileService.class);
    }

    private static void requestTile(Context app, Class<? extends TileService> cls) {
        try {
            TileService.requestListeningState(app, new ComponentName(app, cls));
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    static void startActionAndCollapse(TileService tile, String action, int requestCode) {
        Intent intent = new Intent(tile, QuickTileActionActivity.class);
        intent.setAction(action);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    tile,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            tile.startActivityAndCollapse(pi);
        } else {
            tile.startActivityAndCollapse(intent);
        }
    }
}
