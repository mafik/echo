package eu.mrogalski.saidit;

import android.Manifest;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

public class BroadcastReceiver extends android.content.BroadcastReceiver {
    private static final String TAG = BroadcastReceiver.class.getSimpleName();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }

        SharedPreferences preferences = context.getSharedPreferences(SaidIt.PACKAGE_NAME, Context.MODE_PRIVATE);
        if (!preferences.getBoolean(SaidIt.AUTO_START_ON_BOOT_KEY, false)) {
            return;
        }
        if (!preferences.getBoolean(SaidIt.AUDIO_MEMORY_ENABLED_KEY, true)) {
            return;
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        if (Settings.canDrawOverlays(context)) {
            Intent trampoline = new Intent(context, BootStartActivity.class);
            trampoline.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try {
                context.startActivity(trampoline);
                return;
            } catch (RuntimeException e) {
                Log.e(TAG, "Failed to launch BootStartActivity on boot, falling back to notification", e);
            }
        }

        showBootResumeNotification(context);
    }

    static void showBootResumeNotification(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        SaidItService.ensureNotificationChannel(context);

        Intent resumeIntent = new Intent(context, SaidItService.class);
        PendingIntent pendingIntent = PendingIntent.getForegroundService(
                context,
                0,
                resumeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification notification = new NotificationCompat.Builder(context, SaidItService.YOUR_NOTIFICATION_CHANNEL_ID)
                .setContentTitle(context.getString(R.string.boot_resume_notification_title))
                .setContentText(context.getString(R.string.boot_resume_notification_text))
                .setSmallIcon(R.drawable.ic_stat_notify_recording)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build();

        NotificationManagerCompat.from(context).notify(SaidItService.BOOT_NOTIFICATION_ID, notification);
    }
}

