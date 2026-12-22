package com.familytv.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Manages parental PIN authentication:
 * - Salted SHA-256 PIN hash storage (seamlessly migrating legacy plaintext {@code parent_pin}).
 * - Constant 6-slot masked PIN indicator + explicit confirm button (no PIN length side-channel).
 * - 30-second cooldown after 5 consecutive wrong PIN attempts.
 * - 2-minute unlocked parent session for admin menu actions, cleared when returning to playback/home.
 */
final class ParentPinManager {
    static final String PREF_LEGACY_PIN = "parent_pin";
    static final String PREF_PIN_HASH = "parent_pin_hash";
    static final String PREF_PIN_SALT = "parent_pin_salt";
    static final String DEFAULT_PIN = "1234";
    static final int MAX_FAILED_ATTEMPTS = 5;
    static final long COOLDOWN_MS = 30_000L;
    static final long SESSION_TTL_MS = 2L * 60 * 1000L;
    static final int FIXED_MASK_SLOTS = 6;
    static final int MAX_PIN_LENGTH = 8;

    private final SharedPreferences prefs;
    private final SecureRandom random = new SecureRandom();
    private int failedAttempts;
    private long cooldownUntilElapsed;
    private long unlockedUntilElapsed;

    // Optional attached UI state
    private FrameLayout pinOverlay;
    private FrameLayout blockedLayer;
    private TextView pinTitle;
    private TextView pinDots;
    private TextView pinError;
    private Button pinFirstKey;
    private Handler uiHandler;
    private final StringBuilder pinEntry = new StringBuilder();
    private Runnable pendingAction;
    private final Runnable cooldownTicker = new Runnable() {
        @Override
        public void run() {
            if (!isShowing() || pinError == null) return;
            long rem = cooldownRemainingSeconds(SystemClock.elapsedRealtime());
            if (rem > 0) {
                pinError.setText("密码错误次数过多，请 " + rem + " 秒后再试");
                pinError.setVisibility(View.VISIBLE);
                if (uiHandler != null) {
                    uiHandler.postDelayed(this, 1000);
                }
            } else {
                pinError.setVisibility(View.GONE);
            }
        }
    };

    ParentPinManager(SharedPreferences prefs) {
        this.prefs = prefs;
        ensureMigrated();
    }

    synchronized void ensureMigrated() {
        String hash = prefs.getString(PREF_PIN_HASH, "");
        String salt = prefs.getString(PREF_PIN_SALT, "");
        if (hash != null && !hash.isEmpty() && salt != null && !salt.isEmpty()) {
            if (prefs.contains(PREF_LEGACY_PIN)) {
                prefs.edit().remove(PREF_LEGACY_PIN).apply();
            }
            return;
        }
        String legacy = prefs.getString(PREF_LEGACY_PIN, DEFAULT_PIN);
        if (legacy == null || legacy.trim().isEmpty()) {
            legacy = DEFAULT_PIN;
        }
        saveNewPinInternal(legacy.trim());
    }

    synchronized void saveNewPin(String newPin) {
        if (!isValidNewPinFormat(newPin)) {
            throw new IllegalArgumentException("PIN must be 4-8 digits");
        }
        saveNewPinInternal(newPin.trim());
        failedAttempts = 0;
        cooldownUntilElapsed = 0;
    }

    static boolean isValidNewPinFormat(String pin) {
        return pin != null && pin.trim().matches("\\d{4,8}");
    }

    private void saveNewPinInternal(String cleanPin) {
        byte[] saltBytes = new byte[16];
        random.nextBytes(saltBytes);
        String salt = toHex(saltBytes);
        String hash = hashWithSalt(salt, cleanPin);
        prefs.edit()
            .putString(PREF_PIN_SALT, salt)
            .putString(PREF_PIN_HASH, hash)
            .remove(PREF_LEGACY_PIN)
            .apply();
    }

    synchronized boolean verifyAttempt(String candidate, long nowElapsed) {
        ensureMigrated();
        if (nowElapsed < cooldownUntilElapsed) {
            return false;
        }
        String input = candidate == null ? "" : candidate.trim();
        String salt = prefs.getString(PREF_PIN_SALT, "");
        String expectedHash = prefs.getString(PREF_PIN_HASH, "");
        String actualHash = hashWithSalt(salt == null ? "" : salt, input);
        boolean match = constantTimeEquals(expectedHash, actualHash);
        if (match) {
            failedAttempts = 0;
            cooldownUntilElapsed = 0;
            unlockedUntilElapsed = nowElapsed + SESSION_TTL_MS;
            return true;
        }
        failedAttempts++;
        if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
            failedAttempts = 0;
            cooldownUntilElapsed = nowElapsed + COOLDOWN_MS;
        }
        return false;
    }

    synchronized long cooldownRemainingSeconds(long nowElapsed) {
        if (nowElapsed >= cooldownUntilElapsed) {
            return 0;
        }
        return (cooldownUntilElapsed - nowElapsed + 999L) / 1000L;
    }

    synchronized boolean isSessionUnlocked(long nowElapsed) {
        return unlockedUntilElapsed > 0 && nowElapsed < unlockedUntilElapsed;
    }

    synchronized void clearSession() {
        unlockedUntilElapsed = 0;
    }

    static String formatMaskedEntry(int enteredDigits) {
        int slots = Math.max(FIXED_MASK_SLOTS, Math.min(MAX_PIN_LENGTH, enteredDigits));
        StringBuilder dots = new StringBuilder(slots * 2);
        for (int i = 0; i < slots; i++) {
            if (i > 0) dots.append(' ');
            dots.append(i < enteredDigits ? '●' : '○');
        }
        return dots.toString();
    }

    static String hashWithSalt(String salt, String pin) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest((salt + ":" + pin).getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] left = a.getBytes(StandardCharsets.UTF_8);
        byte[] right = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(left, right);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    // ---- UI Attachment & Overlay Handling ----

    void attachOverlay(Context ctx, FrameLayout root, FrameLayout layerToBlock, Handler handler) {
        this.blockedLayer = layerToBlock;
        this.uiHandler = handler;

        pinOverlay = new FrameLayout(ctx);
        pinOverlay.setBackgroundColor(0xCC0B1210);
        pinOverlay.setClickable(true);
        pinOverlay.setVisibility(View.GONE);
        root.addView(pinOverlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(ctx, 22), dp(ctx, 16), dp(ctx, 22), dp(ctx, 14));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF50B191C);
        cardBg.setCornerRadius(dp(ctx, 20));
        cardBg.setStroke(dp(ctx, 1), 0x33F5F2E8);
        card.setBackground(cardBg);
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
            dp(ctx, 448), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        pinOverlay.addView(card, cardParams);

        pinTitle = new TextView(ctx);
        pinTitle.setText(R.string.parent_settings);
        pinTitle.setTextSize(18);
        pinTitle.setTextColor(0xFFF5F2E8);
        pinTitle.setGravity(Gravity.CENTER);
        card.addView(pinTitle, matchWrap());

        TextView message = new TextView(ctx);
        message.setText("请输入家长密码并按“确定”");
        message.setTextSize(13);
        message.setTextColor(0xFFAFC2BA);
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = matchWrap();
        msgLp.topMargin = dp(ctx, 4);
        card.addView(message, msgLp);

        pinDots = new TextView(ctx);
        pinDots.setTextSize(22);
        pinDots.setTextColor(0xFFF8D583);
        pinDots.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dotsLp = matchWrap();
        dotsLp.topMargin = dp(ctx, 8);
        card.addView(pinDots, dotsLp);

        pinError = new TextView(ctx);
        pinError.setTextSize(13);
        pinError.setTextColor(0xFFF2A6A0);
        pinError.setGravity(Gravity.CENTER);
        pinError.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = matchWrap();
        errLp.topMargin = dp(ctx, 4);
        card.addView(pinError, errLp);

        pinFirstKey = null;
        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "clear", "ok"};
        for (int row = 0; row < 3; row++) {
            LinearLayout keyRow = new LinearLayout(ctx);
            keyRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = matchWrap();
            rowLp.topMargin = dp(ctx, 6);
            card.addView(keyRow, rowLp);
            for (int col = 0; col < 4; col++) {
                String key = keys[row * 4 + col];
                Button button = new Button(ctx);
                button.setAllCaps(false);
                button.setMinWidth(0);
                button.setMinHeight(dp(ctx, 46));
                button.setPadding(0, 0, 0, 0);
                button.setBackground(pinKeyBackground(ctx));
                button.setBackgroundTintList(null);
                button.setTextColor(pinKeyTextColor());
                if ("clear".equals(key)) {
                    button.setText(R.string.pin_clear);
                    button.setTextSize(14);
                    button.setOnClickListener(v -> {
                        pinEntry.setLength(0);
                        renderPinEntry();
                    });
                } else if ("ok".equals(key)) {
                    button.setText(R.string.confirm);
                    button.setTextSize(14);
                    button.setOnClickListener(v -> submitPinEntry());
                } else {
                    button.setText(key);
                    button.setTextSize(18);
                    button.setOnClickListener(v -> appendDigit(key.charAt(0) - '0'));
                    if (pinFirstKey == null) {
                        pinFirstKey = button;
                    }
                }
                LinearLayout.LayoutParams keyLp = new LinearLayout.LayoutParams(0, dp(ctx, 46), 1f);
                keyLp.setMargins(dp(ctx, 3), 0, dp(ctx, 3), 0);
                keyRow.addView(button, keyLp);
            }
        }

        Button cancel = new Button(ctx);
        cancel.setAllCaps(false);
        cancel.setText(R.string.cancel);
        cancel.setTextSize(14);
        cancel.setMinHeight(dp(ctx, 38));
        cancel.setBackground(pinKeyBackground(ctx));
        cancel.setBackgroundTintList(null);
        cancel.setTextColor(pinKeyTextColor());
        cancel.setOnClickListener(v -> hide());
        LinearLayout.LayoutParams cancelLp = matchWrap();
        cancelLp.topMargin = dp(ctx, 8);
        card.addView(cancel, cancelLp);
    }

    boolean isShowing() {
        return pinOverlay != null && pinOverlay.getVisibility() == View.VISIBLE;
    }

    void requirePin(Runnable action) {
        if (isSessionUnlocked(SystemClock.elapsedRealtime())) {
            if (action != null) action.run();
            return;
        }
        promptPin(null, action);
    }

    void forcePromptCurrentPin(String customTitle, Runnable action) {
        promptPin(customTitle, action);
    }

    private void promptPin(String customTitle, Runnable action) {
        if (pinOverlay == null) {
            if (action != null) action.run();
            return;
        }
        pinEntry.setLength(0);
        pendingAction = action;
        if (pinTitle != null) {
            if (customTitle != null && !customTitle.isEmpty()) {
                pinTitle.setText(customTitle);
            } else {
                pinTitle.setText(R.string.parent_settings);
            }
        }
        renderPinEntry();
        long rem = cooldownRemainingSeconds(SystemClock.elapsedRealtime());
        if (rem > 0) {
            pinError.setText("密码错误次数过多，请 " + rem + " 秒后再试");
            pinError.setVisibility(View.VISIBLE);
            if (uiHandler != null) {
                uiHandler.removeCallbacks(cooldownTicker);
                uiHandler.postDelayed(cooldownTicker, 1000);
            }
        } else {
            pinError.setVisibility(View.GONE);
        }
        pinOverlay.setVisibility(View.VISIBLE);
        if (blockedLayer != null) {
            blockedLayer.setDescendantFocusability(FrameLayout.FOCUS_BLOCK_DESCENDANTS);
        }
        if (pinFirstKey != null) {
            pinFirstKey.requestFocus();
        }
    }

    void hide() {
        pinEntry.setLength(0);
        pendingAction = null;
        if (uiHandler != null) {
            uiHandler.removeCallbacks(cooldownTicker);
        }
        if (pinOverlay != null) {
            if (blockedLayer != null) {
                blockedLayer.setDescendantFocusability(FrameLayout.FOCUS_BEFORE_DESCENDANTS);
            }
            pinOverlay.setVisibility(View.GONE);
        }
        if (pinError != null) {
            pinError.setVisibility(View.GONE);
        }
    }

    boolean handleKeyEvent(KeyEvent event) {
        if (!isShowing()) return false;
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                hide();
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            int digit = digitForKey(keyCode);
            if (digit >= 0) {
                appendDigit(digit);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                if (pinEntry.length() > 0) {
                    pinEntry.setLength(pinEntry.length() - 1);
                    renderPinEntry();
                }
                return true;
            }
        }
        return false;
    }

    private void renderPinEntry() {
        if (pinDots != null) {
            pinDots.setText(formatMaskedEntry(pinEntry.length()));
        }
    }

    private void appendDigit(int digit) {
        long now = SystemClock.elapsedRealtime();
        if (cooldownRemainingSeconds(now) > 0) {
            return;
        }
        if (pinEntry.length() >= MAX_PIN_LENGTH) {
            return;
        }
        if (pinError != null) {
            pinError.setVisibility(View.GONE);
        }
        pinEntry.append(digit);
        renderPinEntry();
    }

    private void submitPinEntry() {
        long now = SystemClock.elapsedRealtime();
        long rem = cooldownRemainingSeconds(now);
        if (rem > 0) {
            pinError.setText("密码错误次数过多，请 " + rem + " 秒后再试");
            pinError.setVisibility(View.VISIBLE);
            if (uiHandler != null) {
                uiHandler.removeCallbacks(cooldownTicker);
                uiHandler.postDelayed(cooldownTicker, 1000);
            }
            return;
        }
        if (pinEntry.length() == 0) {
            pinError.setText(R.string.pin_empty);
            pinError.setVisibility(View.VISIBLE);
            return;
        }
        if (!verifyAttempt(pinEntry.toString(), now)) {
            pinEntry.setLength(0);
            renderPinEntry();
            long cooldownRem = cooldownRemainingSeconds(now);
            if (cooldownRem > 0) {
                pinError.setText("密码错误次数过多，请 " + cooldownRem + " 秒后再试");
                if (uiHandler != null) {
                    uiHandler.removeCallbacks(cooldownTicker);
                    uiHandler.postDelayed(cooldownTicker, 1000);
                }
            } else {
                pinError.setText(R.string.parent_pin_wrong);
            }
            pinError.setVisibility(View.VISIBLE);
            return;
        }
        Runnable action = pendingAction;
        hide();
        if (action != null) {
            action.run();
        }
    }

    private static int digitForKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private static StateListDrawable pinKeyBackground(Context ctx) {
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(0xFF16231E);
        normal.setCornerRadius(dp(ctx, 10));
        normal.setStroke(dp(ctx, 1), 0x1AF5F2E8);
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0xFFF8D583);
        focused.setCornerRadius(dp(ctx, 10));
        focused.setStroke(dp(ctx, 2), 0xFFF8D583);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[0], normal);
        return bg;
    }

    private static ColorStateList pinKeyTextColor() {
        int[][] states = {
            {android.R.attr.state_pressed},
            {android.R.attr.state_focused},
            {}
        };
        int[] colors = {0xFF0B191C, 0xFF0B191C, 0xFFF5F2E8};
        return new ColorStateList(states, colors);
    }

    private static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }
}
