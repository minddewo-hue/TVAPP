package com.familytv.player;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.accessibility.AccessibilityEvent;

public final class KioskAccessibilityService extends AccessibilityService {
    private static final long BOOT_LAUNCH_DELAY_MS = 6000;
    private static final long RELAUNCH_DELAY_MS = 400;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable bootLaunch = this::launchPlayer;
    private final Runnable relaunch = this::launchPlayer;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (KioskState.isExited(this)) {
            return;
        }
        handler.postDelayed(bootLaunch, BOOT_LAUNCH_DELAY_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (KioskState.isExited(this)) {
            return;
        }
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence packageName = event.getPackageName();
        if (packageName == null || getPackageName().contentEquals(packageName)) return;
        if (isSystemOverlay(packageName.toString())) return;
        if (PlayerActivity.isSystemFlowAllowed()) return;
        handler.removeCallbacks(relaunch);
        handler.postDelayed(relaunch, RELAUNCH_DELAY_MS);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private boolean isSystemOverlay(String packageName) {
        return "android".equals(packageName)
            || "com.android.systemui".equals(packageName)
            || packageName.startsWith("com.android.systemui.");
    }

    private void launchPlayer() {
        if (KioskState.isExited(this)) {
            return;
        }
        if (PlayerActivity.isSystemFlowAllowed()) return;
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && !power.isInteractive()) return;
        Intent launch = new Intent(this, PlayerActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            | Intent.FLAG_ACTIVITY_SINGLE_TOP
            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(launch);
        } catch (RuntimeException error) {
            // The system can refuse a launch while the device is still starting.
        }
    }
}
