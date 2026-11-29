package eu.mrogalski.saidit;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.ContextCompat;

public class BroadcastReceiver extends android.content.BroadcastReceiver {
    private static final String TAG = BroadcastReceiver.class.getSimpleName();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }

        SharedPreferences preferences = context.getSharedPreferences(SaidIt.PACKAGE_NAME, Context.MODE_PRIVATE);
        boolean autoStart = preferences.getBoolean(SaidIt.AUTO_START_ON_BOOT_KEY, false);
        boolean memoryEnabled = preferences.getBoolean(SaidIt.AUDIO_MEMORY_ENABLED_KEY, true);
        boolean hasRecordAudio = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean canDrawOverlays = Settings.canDrawOverlays(context);
        Log.i(TAG, "BOOT_COMPLETED received: autoStart=" + autoStart
                + ", memoryEnabled=" + memoryEnabled
                + ", hasRecordAudio=" + hasRecordAudio
                + ", canDrawOverlays=" + canDrawOverlays);

        if (!autoStart || !memoryEnabled || !hasRecordAudio) {
            return;
        }

        if (canDrawOverlays) {
            Intent trampoline = new Intent(context, BootStartActivity.class);
            trampoline.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try {
                Log.i(TAG, "Launching BootStartActivity on boot");
                context.startActivity(trampoline);
                return;
            } catch (RuntimeException e) {
                Log.e(TAG, "Failed to launch BootStartActivity on boot", e);
            }
        } else {
            Log.i(TAG, "Overlay permission unavailable on boot, skipping autostart");
        }
    }
}

