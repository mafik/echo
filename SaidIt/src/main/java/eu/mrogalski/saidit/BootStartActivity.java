package eu.mrogalski.saidit;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.util.Log;

import androidx.core.content.ContextCompat;

/**
 * Translucent trampoline Activity launched from {@link BroadcastReceiver} when
 * {@code SYSTEM_ALERT_WINDOW} is granted. Briefly brings the app to the foreground so
 * {@link SaidItService} can start with while-in-use {@code RECORD_AUDIO} access on Android 11+,
 * then finishes immediately once foreground startup completes.
 */
public class BootStartActivity extends Activity {
    private static final String TAG = BootStartActivity.class.getSimpleName();
    private static final long FINISH_TIMEOUT_MS = 8000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean serviceStartRequested = false;
    private final Runnable finishTimeout = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing()) {
                Log.w(TAG, "Timed out waiting for SaidItService startup, finishing trampoline");
                finishSilently();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (serviceStartRequested) {
            return;
        }
        serviceStartRequested = true;

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted, aborting boot start");
            finishSilently();
            return;
        }

        mainHandler.postDelayed(finishTimeout, FINISH_TIMEOUT_MS);

        ResultReceiver resultReceiver = new ResultReceiver(mainHandler) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                mainHandler.removeCallbacks(finishTimeout);
                if (resultCode != Activity.RESULT_OK) {
                    BroadcastReceiver.showBootResumeNotification(BootStartActivity.this);
                }
                finishSilently();
            }
        };

        Intent serviceIntent = new Intent(this, SaidItService.class);
        serviceIntent.putExtra(SaidItService.EXTRA_RESULT_RECEIVER, resultReceiver);
        try {
            startForegroundService(serviceIntent);
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to start SaidItService from BootStartActivity", e);
            mainHandler.removeCallbacks(finishTimeout);
            BroadcastReceiver.showBootResumeNotification(this);
            finishSilently();
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(finishTimeout);
        super.onDestroy();
    }

    private void finishSilently() {
        if (!isFinishing()) {
            finish();
            overridePendingTransition(0, 0);
        }
    }
}
