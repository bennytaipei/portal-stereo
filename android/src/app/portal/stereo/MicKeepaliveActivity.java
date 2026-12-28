package app.portal.stereo;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.WindowManager;

/**
 * Invisible, non-touchable, non-focusable translucent Activity that moves its task to
 * the back after 150 ms. Keeping a live (non-finished) Activity task alongside StereoService
 * prevents Meta Portal OS (Android 10) from marking app.portal.stereo IDLE and silencing
 * its background microphone capture, while leaving Hearthtown (or any other app) RESUMED,
 * visible, and interactive in front.
 */
public final class MicKeepaliveActivity extends Activity {
    private static final String TAG = "PortalStereoKeepalive";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable sendToBack = () -> {
        try {
            moveTaskToBack(true);
            overridePendingTransition(0, 0);
            Log.i(TAG, "MicKeepaliveActivity moved task to back");
        } catch (Throwable t) {
            Log.w(TAG, "moveTaskToBack warning: " + t.getMessage());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(sendToBack);
        handler.postDelayed(sendToBack, 150);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(sendToBack);
        super.onPause();
    }
}
