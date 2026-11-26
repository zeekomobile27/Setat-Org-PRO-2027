package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import com.google.android.play.agesignals.AgeSignalsManager;
import com.google.android.play.agesignals.AgeSignalsException;
import com.google.android.play.agesignals.model.AgeSignalsErrorCode;
import com.google.android.play.agesignals.AgeSignalsManagerFactory;
import com.google.android.play.agesignals.AgeSignalsAccessRequest;
import com.google.android.play.agesignals.AgeSignalsRequest;
import com.google.android.play.agesignals.ApplicableAgeFeaturesRequest;
import com.google.android.play.agesignals.model.ApplicableAgeFeature;
import com.google.android.play.agesignals.model.AgeSignalsStatus;
import com.google.android.play.agesignals.model.SignificantChangeStatus;

import java.util.ArrayList;
import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArraySet;

/** Process-local safety policy. Never persist or transmit Play age data. All writes on main. */
public final class AgeProtectionManager {
    enum State { CHECKING, NOT_REQUIRED, ADULT, MINOR, UNKNOWN, VERIFICATION_REQUIRED, APPROVAL_RESTRICTED }
    private static volatile State state = State.CHECKING;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private static final ArrayList<Runnable> settled = new ArrayList<>();
    private static boolean inFlight;
    private static int generation;
    private static long lastFinished;
    private static Runnable timeout;
    private static boolean verificationNoticeShown;
    private static State lastRestriction;
    private static WeakReference<Activity> resumedActivity = new WeakReference<>(null);
    private static Runnable retry;
    private static int attempts;
    private static boolean recoveryBatchUsed;
    private static final long ATTEMPT_TIMEOUT_MS = 5_000L;
    private static final long RETRY_DELAY_MS = 1_000L;
    private static final long RECOVERY_DELAY_MS = 30_000L;
    // Only an already-confirmed non-mandatory result may survive a short technical
    // refresh failure. No persistent age cache and no fallback to ADULT.
    private static final long APPLICABILITY_GRACE_MS = 120_000L;
    private static long lastNonMandatoryResult;
    private static boolean mandatorySeen;
    private static Runnable applicabilityExpiry;

    private AgeProtectionManager() { }

    public static boolean allowsCommercialFeatures() {
        State current = state;
        return current == State.ADULT || current == State.NOT_REQUIRED;
    }
    public static boolean isChecking() { return state == State.CHECKING; }
    public static void addListener(Runnable listener) { listeners.add(listener); }
    public static void removeListener(Runnable listener) { listeners.remove(listener); }
    public static void whenSettled(Runnable action) {
        if (isChecking()) settled.add(action); else action.run();
    }

    // Track the current screen, without starting a new query on each internal transition.
    public static void onActivityResumed(Activity activity, boolean foregroundEntry) {
        resumedActivity = new WeakReference<>(activity);
        if (foregroundEntry) {
            recoveryBatchUsed = false;
            refresh(activity);
        } else if (technicalFailure && !inFlight && retry == null
                && lastFinished != 0 && SystemClock.elapsedRealtime() - lastFinished >= RECOVERY_DELAY_MS) {
            scheduleRecovery();
        }
    }

    public static void onActivityPaused(Activity activity) {
        if (resumedActivity.get() == activity) resumedActivity.clear();
    }

    private static Activity activeActivity() {
        Activity activity = resumedActivity.get();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed() ? activity : null;
    }

    public static void refresh(Activity activity) {
        if (inFlight || activity.isFinishing() || activity.isDestroyed()) return;
        // Reuse a recent definitive result; do not throttle unresolved checks on a new foreground entry.
        if (lastFinished != 0 && !technicalFailure && state != State.VERIFICATION_REQUIRED
                && SystemClock.elapsedRealtime() - lastFinished < 30_000L) return;
        cancelRetry();
        attempts = 0;
        if (!canReuseNonMandatory()) {
            if (allowsCommercialFeatures()) updateState(State.CHECKING);
        } else {
            scheduleApplicabilityExpiry();
        }
        startAttempt(activity);
    }

    private static void startAttempt(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        inFlight = true;
        attempts++;
        final int request = ++generation;
        timeout = () -> handleFailure(request, null, activity);
        MAIN.postDelayed(timeout, ATTEMPT_TIMEOUT_MS);
        try {
            AgeSignalsManager manager = AgeSignalsManagerFactory.create(activity.getApplicationContext());
            manager.getApplicableAgeFeatures(ApplicableAgeFeaturesRequest.builder().build())
                .addOnSuccessListener(result -> {
                    if (!current(request)) return;
                    if (result.features() == null) { handleFailure(request, null, activity); return; }
                    if (!result.features().contains(ApplicableAgeFeature.MANDATORY_SHARING)) {
                        mandatorySeen = false;
                        lastNonMandatoryResult = SystemClock.elapsedRealtime();
                        scheduleApplicabilityExpiry();
                        // No mandatory sharing is not proof of adulthood. Never override a known restriction.
                        finish(request, lastRestriction != null ? lastRestriction : State.NOT_REQUIRED, activity);
                        return;
                    }
                    // An explicit mandatory result immediately cancels the grace period.
                    mandatorySeen = true;
                    lastNonMandatoryResult = 0;
                    cancelApplicabilityExpiry();
                    if (allowsCommercialFeatures()) updateState(State.CHECKING);
                    Activity owner = activeActivity();
                    if (owner == null) { handleFailure(request, null, activity); return; }
                    try {
                        restartTimeout(request, owner, 60_000L);
                        manager.requestAgeSignalsAccess(AgeSignalsAccessRequest.builder().setActivity(owner).build())
                            .addOnSuccessListener(access -> {
                                if (!current(request)) return;
                                Integer status = access.ageSignalsStatus();
                                if (status == null) { handleFailure(request, null, owner); return; }
                                if (status == AgeSignalsStatus.VERIFICATION_REQUIRED) {
                                    finish(request, State.VERIFICATION_REQUIRED, owner); return;
                                }
                                if (status != AgeSignalsStatus.SHARED) {
                                    // A refusal or unspecified status is not a transport error. Do not prompt again automatically.
                                    finish(request, State.UNKNOWN, owner); return;
                                }
                                try {
                                    restartTimeout(request, owner, ATTEMPT_TIMEOUT_MS);
                                    manager.checkAgeSignals(AgeSignalsRequest.builder().build())
                                        .addOnSuccessListener(signal -> {
                                            if (!current(request)) return;
                                            Integer approval = signal.significantChangeStatus();
                                            if (approval != null && (approval == SignificantChangeStatus.PENDING
                                                    || approval == SignificantChangeStatus.DECLINED)) {
                                                finish(request, State.APPROVAL_RESTRICTED, owner); return;
                                            }
                                            finish(request, classify(signal.ageLower(), signal.ageUpper()), owner);
                                        })
                                        .addOnFailureListener(error -> handleFailure(request, error, owner));
                                } catch (RuntimeException error) { handleFailure(request, error, owner); }
                            })
                            .addOnFailureListener(error -> handleFailure(request, error, owner));
                    } catch (RuntimeException error) { handleFailure(request, error, owner); }
                })
                .addOnFailureListener(error -> handleFailure(request, error, activity));
        } catch (RuntimeException error) { handleFailure(request, error, activity); }
    }

    private static void restartTimeout(int request, Activity owner, long delay) {
        clearTimeout();
        timeout = () -> handleFailure(request, null, owner);
        MAIN.postDelayed(timeout, delay);
    }

    private static boolean canReuseNonMandatory() {
        return !mandatorySeen && lastRestriction == null && lastNonMandatoryResult != 0
                && SystemClock.elapsedRealtime() - lastNonMandatoryResult < APPLICABILITY_GRACE_MS;
    }

    private static void cancelApplicabilityExpiry() {
        if (applicabilityExpiry != null) MAIN.removeCallbacks(applicabilityExpiry);
        applicabilityExpiry = null;
    }

    private static void scheduleApplicabilityExpiry() {
        cancelApplicabilityExpiry();
        if (!canReuseNonMandatory()) return;
        // A normal confirmed result does not expire mid-session. If a refresh failed,
        // the short grace ends even when no further lifecycle event occurs.
        applicabilityExpiry = () -> {
            applicabilityExpiry = null;
            if ((technicalFailure || inFlight) && state == State.NOT_REQUIRED
                    && !canReuseNonMandatory()) updateState(State.UNKNOWN);
        };
        MAIN.postDelayed(applicabilityExpiry, Math.max(1L, APPLICABILITY_GRACE_MS
                - (SystemClock.elapsedRealtime() - lastNonMandatoryResult)));
    }

    static boolean isRetryable(Throwable error) {
        if (error == null) return true; // Timeout or missing technical response.
        if (!(error instanceof AgeSignalsException)) return false;
        int code = ((AgeSignalsException) error).getErrorCode();
        return code == AgeSignalsErrorCode.NETWORK_ERROR
                || code == AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE
                || code == AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR
                || code == AgeSignalsErrorCode.API_NOT_AVAILABLE;
    }

    private static void clearTimeout() {
        if (timeout != null) MAIN.removeCallbacks(timeout);
        timeout = null;
    }

    private static void cancelRetry() {
        if (retry != null) MAIN.removeCallbacks(retry);
        retry = null;
    }

    private static boolean technicalFailure;

    private static void handleFailure(int request, Throwable error, Activity activity) {
        if (!current(request)) return;
        boolean retryable = isRetryable(error);
        if (retryable && attempts < 2 && activeActivity() != null) {
            clearTimeout();
            // Invalidate the failed attempt before retrying, so late callbacks cannot change policy.
            ++generation;
            retry = () -> {
                retry = null;
                Activity owner = activeActivity();
                if (owner == null) {
                    finish(generation, canReuseNonMandatory() ? State.NOT_REQUIRED : State.UNKNOWN, activity);
                    technicalFailure = true;
                    scheduleApplicabilityExpiry();
                    scheduleRecovery();
                    return;
                }
                startAttempt(owner);
            };
            MAIN.postDelayed(retry, RETRY_DELAY_MS);
            return;
        }
        // Do not infer adulthood or non-mandatory sharing from an error. Preserve
        // only a recent successful non-mandatory result during a transient error.
        if (error instanceof AgeSignalsException) {
            android.util.Log.w("AgeProtection", "Age API error code: " + ((AgeSignalsException) error).getErrorCode());
        } else {
            android.util.Log.w("AgeProtection", "Age API request did not complete");
        }
        finish(request, retryable && canReuseNonMandatory() ? State.NOT_REQUIRED : State.UNKNOWN, activity);
        technicalFailure = retryable;
        if (retryable) {
            scheduleApplicabilityExpiry();
            scheduleRecovery();
        }
    }

    // One bounded recovery batch while the app stays open. A new foreground entry can retry again.
    private static void scheduleRecovery() {
        if (!technicalFailure || recoveryBatchUsed || retry != null || inFlight) return;
        recoveryBatchUsed = true;
        retry = () -> {
            retry = null;
            Activity owner = activeActivity();
            if (owner == null) { recoveryBatchUsed = false; return; }
            attempts = 0;
            startAttempt(owner);
        };
        MAIN.postDelayed(retry, RECOVERY_DELAY_MS);
    }

    static State classify(Integer lower, Integer upper) {
        if (lower == null || lower < 0 || lower > 18 || (upper != null && (upper < lower || upper > 18))) return State.UNKNOWN;
        if (lower >= 18) return State.ADULT;
        if (upper != null && upper < 18) return State.MINOR;
        return State.UNKNOWN; // Custom ranges may cross the adult boundary.
    }

    private static boolean current(int request) { return inFlight && request == generation; }
    private static void updateState(State next) {
        State old = state;
        state = next;
        if (old != next) for (Runnable listener : listeners) {
            try { listener.run(); } catch (RuntimeException error) {
                android.util.Log.w("AgeProtection", "Protection callback failed", error);
            }
        }
    }

    private static void finish(int request, State next, Activity activity) {
        if (!current(request)) return;
        inFlight = false;
        clearTimeout();
        cancelRetry();
        technicalFailure = false;
        lastFinished = SystemClock.elapsedRealtime();
        if (next == State.MINOR || next == State.APPROVAL_RESTRICTED || next == State.VERIFICATION_REQUIRED) lastRestriction = next;
        if (next == State.ADULT) lastRestriction = null;
        if (next == State.UNKNOWN && lastRestriction != null) next = lastRestriction;
        updateState(next);
        ArrayList<Runnable> actions = new ArrayList<>(settled);
        settled.clear();
        for (Runnable action : actions) {
            try { action.run(); } catch (RuntimeException error) {
                android.util.Log.w("AgeProtection", "Deferred action failed", error);
            }
        }
        if (next == State.VERIFICATION_REQUIRED && !verificationNoticeShown && !activity.isFinishing() && !activity.isDestroyed()) {
            verificationNoticeShown = true;
            showRestriction(activity);
        }
    }

    public static void showRestriction(Context context) {
        boolean en = "en".equals(context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        String message;
        if (state == State.VERIFICATION_REQUIRED) message = en ? "Complete age verification in Google Play, then reopen the app." : "أكمل التحقق من العمر في Google Play ثم أعد فتح التطبيق.";
        else if (state == State.CHECKING || state == State.UNKNOWN) message = en ? "Age information is unavailable. This feature is temporarily restricted." : "معلومات العمر غير متاحة. هذه الميزة مقيّدة مؤقتاً.";
        else message = en ? "This feature is restricted for age protection." : "هذه الميزة مقيّدة لحماية المستخدمين حسب العمر.";
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}
