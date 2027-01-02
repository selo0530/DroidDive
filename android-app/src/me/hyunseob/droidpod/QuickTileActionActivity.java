package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * Transparent trampoline activity launched by Quick Settings tiles so the shade
 * collapses cleanly before starting Black Screen or prompting for Phase 3
 * MediaProjection consent without bringing MainActivity to the front.
 */
public final class QuickTileActionActivity extends Activity {
    static final String ACTION_START_BLACK_SCREEN = "com.droiddive.action.QS_BLACK_SCREEN";
    static final String ACTION_ENABLE_PHASE3 = "com.droiddive.action.QS_ENABLE_PHASE3";
    private static final int REQ_LIVE_VISION = 2003;

    private boolean awaitingConsent;
    private boolean consentHandled;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String action = getIntent() != null ? getIntent().getAction() : null;
        if (ACTION_START_BLACK_SCREEN.equals(action)) {
            handleBlackScreen();
            return;
        }
        if (ACTION_ENABLE_PHASE3.equals(action)) {
            handleEnablePhase3();
            return;
        }
        finishSilently();
    }

    private void handleBlackScreen() {
        final Context app = getApplicationContext();
        finishSilently();
        // Wait briefly for the Quick Settings shade to finish collapsing before covering the display.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax != null && ax.blackScreen != null) {
                ax.closeBlackScreen(ax.blackScreen, true);
            } else if (ax == null || !ax.startBlackScreen()) {
                Toast.makeText(app, R.string.black_screen_unavailable, Toast.LENGTH_LONG).show();
            }
            QuickTiles.requestUpdate(app);
        }, 280L);
    }

    private void handleEnablePhase3() {
        if (LiveVisionCapture.isActive()) {
            LiveVisionCapture.stop(this);
            Toast.makeText(this, R.string.toast_live_vision_stopped, Toast.LENGTH_SHORT).show();
            QuickTiles.requestUpdate(this);
            finishSilently();
            return;
        }
        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mgr == null) {
            Toast.makeText(this, R.string.toast_live_vision_off, Toast.LENGTH_LONG).show();
            finishSilently();
            return;
        }
        awaitingConsent = true;
        LiveVisionCapture.markConsentPending(true);
        PhoneAccessibilityService.hideOverlayNow();
        QuickTiles.requestUpdate(this);
        try {
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_LIVE_VISION);
        } catch (Exception e) {
            awaitingConsent = false;
            LiveVisionCapture.markConsentPending(false);
            QuickTiles.requestUpdate(this);
            Toast.makeText(this, R.string.toast_live_vision_off, Toast.LENGTH_LONG).show();
            finishSilently();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_LIVE_VISION) {
            finishSilently();
            return;
        }
        consentHandled = true;
        awaitingConsent = false;
        final Context app = getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean ok = LiveVisionCapture.startFromConsent(app, resultCode, data);
            main.post(() -> {
                Toast.makeText(app, ok ? R.string.toast_live_vision_on
                        : R.string.toast_live_vision_off, Toast.LENGTH_LONG).show();
                QuickTiles.requestUpdate(app);
            });
        }, "droiddive-qs-vision-consent").start();
        finishSilently();
    }

    @Override
    protected void onDestroy() {
        if (awaitingConsent && !consentHandled) {
            LiveVisionCapture.markConsentPending(false);
            QuickTiles.requestUpdate(getApplicationContext());
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void finishSilently() {
        finish();
        overridePendingTransition(0, 0);
    }
}
