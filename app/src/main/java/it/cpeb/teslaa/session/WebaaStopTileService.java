package it.cpeb.teslaa.session;

import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import it.cpeb.teslaa.R;

/**
 * A stop-only Quick Settings tile. The SessionRuntime controller remains the
 * single source of truth; no polling, second session manager, or wake lock.
 */
public final class WebaaStopTileService extends TileService {
    public static void requestRefresh(Context context) {
        // The manifest opts into active-tile mode. The system binds only when needed.
        try {
            TileService.requestListeningState(context.getApplicationContext(),
                new ComponentName(context, WebaaStopTileService.class));
        } catch (RuntimeException unavailable) {
            android.util.Log.w("WebAA-QuickStop", "Unable to refresh Quick Settings tile", unavailable);
        }
    }

    static boolean canStop(SessionController.Snapshot snapshot) {
        return snapshot.state == SessionController.State.STARTING
            || snapshot.state == SessionController.State.RUNNING;
    }

    @Override public void onTileAdded() {
        super.onTileAdded();
        updateFromSession();
    }

    @Override public void onStartListening() {
        super.onStartListening();
        updateFromSession();
    }

    @Override public void onClick() {
        super.onClick();
        if (canStop(SessionRuntime.controller().snapshot())) {
            SessionRuntime.stopFromUser(this);
        }
        updateFromSession();
    }

    private void updateFromSession() {
        Tile tile = getQsTile();
        if (tile == null) return; // The system may bind onTileAdded before the tile is available.
        boolean running = canStop(SessionRuntime.controller().snapshot());
        tile.setState(running ? Tile.STATE_ACTIVE : Tile.STATE_UNAVAILABLE);
        tile.setLabel(SessionLanguage.context(this).getString(R.string.ui_quick_stop));
        String description = SessionLanguage.context(this).getString(running ? R.string.ui_quick_stop_active
            : R.string.ui_quick_stop_inactive);
        tile.setContentDescription(description);
        if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(description);
        tile.updateTile();
    }
}
