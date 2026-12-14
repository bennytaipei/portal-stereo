package app.portal.stereo;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Open-box status & control UI (optional — service runs silently in background).
 * Allows swapping Left/Right and running a standalone L/R/Center sync test chime
 * directly from either Portal with zero setup and Mac Studio OFF.
 */
public final class MainActivity extends Activity {
    private TextView tv;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (tv != null) {
                tv.setText("Portal Stereo Speaker\n\n" + StereoService.statusLine
                        + "\n\nSelect 'Portal Stereo' in AirPlay (Apple TV / iPhone / Mac)"
                        + "\nor use BlackHole 2ch on Mac Studio."
                        + "\nRunning in background — safe to switch to any other app.");
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent svc = new Intent(this, StereoService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#11161d"));
        root.setPadding(48, 48, 48, 48);

        tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(20f);
        tv.setGravity(Gravity.CENTER);
        root.addView(tv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);
        btnRow.setPadding(0, 32, 0, 0);

        Button swapBtn = new Button(this);
        swapBtn.setText("Swap Left / Right");
        swapBtn.setOnClickListener(v -> {
            StereoService s = StereoService.instance;
            if (s != null && s.getPeerRelay() != null) {
                s.getPeerRelay().toggleSwapLeftRight();
            }
        });
        btnRow.addView(swapBtn);

        Button chimeBtn = new Button(this);
        chimeBtn.setText("Test L / R / Center Chime");
        chimeBtn.setOnClickListener(v -> {
            StereoService s = StereoService.instance;
            if (s != null && s.getPeerRelay() != null) {
                s.getPeerRelay().playStandaloneTestChime();
            }
        });
        btnRow.addView(chimeBtn);

        root.addView(btnRow);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}
