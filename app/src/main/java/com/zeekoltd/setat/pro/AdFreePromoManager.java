package com.zeekoltd.setat.pro;

import android.content.Context;
import android.content.SharedPreferences;

/** Persistent, deliberately conservative cadence for automatic ad-free offers. */
public final class AdFreePromoManager {
    private static final String PREFS = "ad_free_promo";
    private static final String KEY_SESSIONS = "eligible_sessions";
    private static final String KEY_LAST_SHOWN = "last_auto_shown";
    private static final String KEY_DISMISSED = "consecutive_later";
    private static final String KEY_SHOWN_SESSION = "shown_this_session";
    private static final long COOLDOWN_MS = 48L * 60L * 60L * 1000L;
    private static final long BACKOFF_MS = 7L * 24L * 60L * 60L * 1000L;
    private static boolean enteredSession;
    private static boolean adCloseTriggerPending;

    private AdFreePromoManager() { }
    private static SharedPreferences prefs(Context context) { return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    public static void beginSession(Context context) {
        if (enteredSession) return;
        enteredSession = true;
        SharedPreferences p = prefs(context);
        p.edit().putInt(KEY_SESSIONS, p.getInt(KEY_SESSIONS, 0) + 1)
                .putBoolean(KEY_SHOWN_SESSION, false).apply();
    }

    public static boolean isEligible(Context context) {
        return canAttemptThisSession(context) && SubscriptionManager.getInstance().isStatusResolved();
    }

    /** True when cadence/session rules permit an attempt; the subscription lookup may still be pending. */
    public static boolean canAttemptThisSession(Context context) {
        if (!AgeProtectionManager.allowsCommercialFeatures() || SubscriptionManager.getInstance().isProActive()) return false;
        SharedPreferences p = prefs(context);
        if (p.getInt(KEY_SESSIONS, 0) < 2 || p.getBoolean(KEY_SHOWN_SESSION, false)) return false;
        long cooldown = p.getInt(KEY_DISMISSED, 0) >= 2 ? BACKOFF_MS : COOLDOWN_MS;
        return System.currentTimeMillis() - p.getLong(KEY_LAST_SHOWN, 0L) >= cooldown;
    }

    public static void onFullscreenAdClosed() { adCloseTriggerPending = true; }

    public static boolean consumeFullscreenAdClosedTrigger() {
        boolean pending = adCloseTriggerPending;
        adCloseTriggerPending = false;
        return pending;
    }

    public static void markShown(Context context) {
        prefs(context).edit().putLong(KEY_LAST_SHOWN, System.currentTimeMillis()).putBoolean(KEY_SHOWN_SESSION, true).apply();
    }

    public static void markLater(Context context) {
        SharedPreferences p = prefs(context);
        p.edit().putInt(KEY_DISMISSED, p.getInt(KEY_DISMISSED, 0) + 1).apply();
    }

    public static void markPurchased(Context context) {
        prefs(context).edit().putInt(KEY_DISMISSED, 0).apply();
    }
}
