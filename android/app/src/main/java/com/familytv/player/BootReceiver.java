package com.familytv.player;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public final class BootReceiver extends BroadcastReceiver {
    private static final long LAUNCH_DELAY_MS = 8000;
    private static final int LAUNCH_REQUEST = 1001;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BuildConfig.KIOSK_MODE) {
            return;
        }
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        if (KioskState.isExited(context)) {
            return;
        }
        Intent launch = new Intent(context, PlayerActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent pending = PendingIntent.getActivity(context, LAUNCH_REQUEST, launch,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) {
            context.startActivity(launch);
            return;
        }
        long triggerAt = System.currentTimeMillis() + LAUNCH_DELAY_MS;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending);
            } else {
                alarms.set(AlarmManager.RTC_WAKEUP, triggerAt, pending);
            }
        } catch (SecurityException error) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending);
        }
    }
}
