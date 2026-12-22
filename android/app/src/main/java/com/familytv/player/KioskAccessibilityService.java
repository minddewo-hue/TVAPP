package com.familytv.player;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.accessibility.AccessibilityEvent;

public final class KioskAccessibilityService extends AccessibilityService {
    private static final long BOOT_LAUNCH_DELAY_MS = 6000;
    private static final long INITIAL_RELAUNCH_DELAY_MS = 400;
    private static final long RECHECK_INTERVAL_MS = 850;
    private static final int MAX_RELAUNCH_RETRIES = 8;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String activeForeignPackage;
    private int relaunchAttempts;

    private final Runnable bootLaunch = this::launchPlayer;
    private final Runnable relaunchLoop = new Runnable() {
        @Override
        public void run() {
            if (!BuildConfig.KIOSK_MODE || KioskState.isExited(KioskAccessibilityService.this)
                    || PlayerActivity.isSystemFlowAllowed() || activeForeignPackage == null) {
                activeForeignPackage = null;
                relaunchAttempts = 0;
                return;
            }
            launchPlayer();
            relaunchAttempts++;
            if (relaunchAttempts < MAX_RELAUNCH_RETRIES && activeForeignPackage != null) {
                handler.postDelayed(this, RECHECK_INTERVAL_MS);
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (!BuildConfig.KIOSK_MODE || KioskState.isExited(this)) {
            return;
        }
        handler.postDelayed(bootLaunch, BOOT_LAUNCH_DELAY_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!BuildConfig.KIOSK_MODE || KioskState.isExited(this)) {
            cancelRelaunchLoop();
            return;
        }
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence packageName = event.getPackageName();
        if (packageName == null) {
            return;
        }
        String pkg = packageName.toString();
        if (getPackageName().equals(pkg)) {
            // PlayerActivity regained foreground; stop periodic enforcement loop.
            cancelRelaunchLoop();
            return;
        }
        if (isSystemOverlay(pkg) || PlayerActivity.isSystemFlowAllowed()) {
            return;
        }
        activeForeignPackage = pkg;
        relaunchAttempts = 0;
        handler.removeCallbacks(relaunchLoop);
        handler.postDelayed(relaunchLoop, INITIAL_RELAUNCH_DELAY_MS);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        cancelRelaunchLoop();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void cancelRelaunchLoop() {
        activeForeignPackage = null;
        relaunchAttempts = 0;
        handler.removeCallbacks(relaunchLoop);
    }

    private boolean isSystemOverlay(String packageName) {
        return "android".equals(packageName)
            || "com.android.systemui".equals(packageName)
            || packageName.startsWith("com.android.systemui.");
    }

    private void launchPlayer() {
        if (!BuildConfig.KIOSK_MODE || KioskState.isExited(this)) {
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
        } catch (RuntimeException ignored) {
            // The system can refuse a launch while the device is still starting.
        }
    }
}
