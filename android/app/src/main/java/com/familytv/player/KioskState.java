package com.familytv.player;

import android.content.Context;
import android.content.SharedPreferences;

/** Shared kiosk state used by the player, accessibility service, and boot receiver. */
final class KioskState {
    static final String PREFS = "family_tv_player";
    static final String EXIT_TO_TV = "exit_to_tv";

    private KioskState() {
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isExited(Context context) {
        return prefs(context).getBoolean(EXIT_TO_TV, false);
    }
}
