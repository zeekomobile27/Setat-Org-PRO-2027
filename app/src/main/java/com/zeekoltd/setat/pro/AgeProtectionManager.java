package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.util.Calendar;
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
    enum State { CHECKING, NOT_REQUIRED, ADULT, TEEN, MINOR, UNKNOWN, LOCAL_SCREEN_REQUIRED, STORE_UNAVAILABLE, VERIFICATION_REQUIRED, APPROVAL_RESTRICTED }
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
    // Local, self-declared screening is distinct from Play-provided signals.
    // It is never used after a failed applicability check or for mandatory sharing.
    private static boolean localAdult;
    private static boolean localScreenOffered;
    private static AlertDialog localScreen;
    private static WeakReference<Activity> localScreenOwner = new WeakReference<>(null);


    private AgeProtectionManager() { }

    public static boolean allowsCommercialFeatures() {
        State current = state;
        return current == State.ADULT || current == State.NOT_REQUIRED;
    }
    // Purchases are a separate, user-initiated store operation. The store must
    // still authorize the transaction; a teen signal is not parental consent.
    public static boolean allowsPurchaseRequests() {
        return allowsCommercialFeatures() || state == State.TEEN;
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
        if (state == State.LOCAL_SCREEN_REQUIRED && !localScreenOffered) offerLocalScreen(activity);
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
        if (localScreenOwner.get() == activity && localScreen != null) {
            localScreen.dismiss();
        }
    }

    private static Activity activeActivity() {
        Activity activity = resumedActivity.get();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed() ? activity : null;
    }

    public static void refresh(Activity activity) {
        if (inFlight || localScreen != null || activity.isFinishing() || activity.isDestroyed()) return;
        // Reuse a recent definitive result; do not throttle unresolved checks on a new foreground entry.
        if (lastFinished != 0 && !technicalFailure && state != State.VERIFICATION_REQUIRED
                && SystemClock.elapsedRealtime() - lastFinished < 30_000L) return;
        cancelRetry();
        attempts = 0;
        if (!canReuseNonMandatory()) {
            if (allowsPurchaseRequests()) updateState(State.CHECKING);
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
                        // An empty feature set is not evidence of adulthood. In a mixed audience,
                        // allow the existing ad system only after an independent neutral screen.
                        State next = lastRestriction != null ? (lastRestriction == State.TEEN ? State.MINOR : lastRestriction)
                                : localAdult ? State.NOT_REQUIRED : State.LOCAL_SCREEN_REQUIRED;
                        finish(request, next, activity);
                        Activity screenOwner = activeActivity();
                        if (next == State.LOCAL_SCREEN_REQUIRED && screenOwner != null && !localScreenOffered) {
                            offerLocalScreen(screenOwner);
                        }
                        return;
                    }
                    // An explicit mandatory result immediately cancels the grace period.
                    mandatorySeen = true;
                    localAdult = false;
                    if (localScreen != null) localScreen.dismiss();
                    lastNonMandatoryResult = 0;
                    cancelApplicabilityExpiry();
                    if (allowsPurchaseRequests()) updateState(State.CHECKING);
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
        return !mandatorySeen && localAdult && lastRestriction == null && lastNonMandatoryResult != 0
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
            int code = ((AgeSignalsException) error).getErrorCode();
            android.util.Log.w("AgeProtection", "Age API error code: " + code);
            if (code == AgeSignalsErrorCode.APP_NOT_OWNED) {
                // Installation provenance is not an age signal; never grant access from it.
                lastNonMandatoryResult = 0;
                cancelApplicabilityExpiry();
                if (localScreen != null) localScreen.dismiss();
                finish(request, State.STORE_UNAVAILABLE, activity);
                return;
            }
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
        if (upper != null && upper < 18) return lower >= 13 ? State.TEEN : State.MINOR;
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
        if (next == State.MINOR || next == State.TEEN || next == State.APPROVAL_RESTRICTED || next == State.VERIFICATION_REQUIRED) lastRestriction = next;
        if (next == State.ADULT) lastRestriction = null;
        if ((next == State.UNKNOWN || next == State.STORE_UNAVAILABLE) && lastRestriction != null) {
            // An old teen response must never authorize a fresh purchase after a failed check.
            next = lastRestriction == State.TEEN ? State.MINOR : lastRestriction;
        }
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


    // No preselected age, adult checkbox, or indication that a particular answer
    // unlocks monetization. Do not retain the entered date or share it with SDKs.
    private static void offerLocalScreen(Activity activity) {
        if (state != State.LOCAL_SCREEN_REQUIRED || mandatorySeen || lastRestriction != null
                || inFlight || localScreen != null || activity.isFinishing() || activity.isDestroyed()) return;
        localScreenOffered = true;
        boolean en = "en".equals(activity.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        LinearLayout fields = new LinearLayout(activity);
        fields.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        fields.setPadding(pad, 0, pad, 0);
        EditText day = dateField(activity, en ? "Day" : "اليوم");
        EditText month = dateField(activity, en ? "Month" : "الشهر");
        EditText year = dateField(activity, en ? "Year" : "السنة");
        fields.addView(day); fields.addView(month); fields.addView(year);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(en ? "Age information" : "معلومات العمر")
                .setMessage(en ? "Enter your date of birth. The date is not saved or shared." : "أدخل تاريخ ميلادك. لن يُحفظ التاريخ أو يُشارك.")
                .setView(fields)
                .setNegativeButton(en ? "Later" : "لاحقاً", null)
                .setPositiveButton(en ? "Continue" : "متابعة", null)
                .create();
        localScreen = dialog;
        localScreenOwner = new WeakReference<>(activity);
        dialog.setOnDismissListener(ignored -> {
            day.setText(""); month.setText(""); year.setText("");
            if (localScreen == dialog) { localScreen = null; localScreenOwner.clear(); }
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (state != State.LOCAL_SCREEN_REQUIRED || mandatorySeen || lastRestriction != null || inFlight) {
                dialog.dismiss(); return;
            }
            try {
                int y = Integer.parseInt(year.getText().toString().trim());
                int m = Integer.parseInt(month.getText().toString().trim());
                int d = Integer.parseInt(day.getText().toString().trim());
                int age = ageOnDate(y, m, d, Calendar.getInstance());
                if (age < 0) throw new IllegalArgumentException();
                if (age < 18) {
                    localAdult = false;
                    lastRestriction = State.MINOR;
                    updateState(State.MINOR);
                } else {
                    localAdult = true;
                    // The successful Play applicability response is still required.
                    updateState(State.NOT_REQUIRED);
                    scheduleApplicabilityExpiry();
                }
                dialog.dismiss();
            } catch (IllegalArgumentException error) {
                Toast.makeText(activity, en ? "Enter a valid date." : "أدخل تاريخاً صحيحاً.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static EditText dateField(Activity activity, String hint) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setSaveEnabled(false);
        return input;
    }

    static int ageOnDate(int year, int month, int day, Calendar now) {
        if (year < 1900 || year > now.get(Calendar.YEAR)) return -1;
        Calendar birth = Calendar.getInstance();
        birth.clear();
        birth.setLenient(false);
        birth.set(year, month - 1, day);
        try { birth.getTimeInMillis(); } catch (IllegalArgumentException error) { return -1; }
        if (birth.after(now)) return -1;
        int age = now.get(Calendar.YEAR) - year;
        if (now.get(Calendar.MONTH) + 1 < month ||
                (now.get(Calendar.MONTH) + 1 == month && now.get(Calendar.DAY_OF_MONTH) < day)) age--;
        return age;
    }

    public static void showRestriction(Context context) {
        boolean en = "en".equals(context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        String message;
        if (state == State.VERIFICATION_REQUIRED) message = en ? "Complete age verification in Google Play, then reopen the app." : "أكمل التحقق من العمر في Google Play ثم أعد فتح التطبيق.";
        else if (state == State.STORE_UNAVAILABLE) message = en ? "Google Play could not establish ownership of this installation. Age information is unavailable; use a supported installation to verify eligibility." : "لم يتمكن Google Play من التحقق من ملكية هذه النسخة. معلومات العمر غير متاحة؛ يلزم تثبيت مدعوم للتحقق من الأهلية.";
        else if (state == State.LOCAL_SCREEN_REQUIRED) {
            if (context instanceof Activity && activeActivity() == context && !inFlight) offerLocalScreen((Activity) context);
            else Toast.makeText(context, en ? "Age information is needed to use this feature." : "يلزم تحديد الفئة العمرية لاستخدام هذه الميزة.", Toast.LENGTH_LONG).show();
            return;
        }
        else if (state == State.CHECKING || state == State.UNKNOWN) {
            message = en ? "Age information is unavailable. Please try again shortly." : "معلومات العمر غير متاحة حالياً. حاول مرة أخرى بعد قليل.";
            if (state == State.UNKNOWN && technicalFailure && context instanceof Activity
                    && activeActivity() == context && !inFlight) refresh((Activity) context);
        }
        else if (state == State.TEEN) message = en ? "This feature is not available for your age group." : "هذه الميزة غير متاحة لفئتك العمرية.";
        else message = en ? "This feature is restricted for age protection." : "هذه الميزة مقيّدة لحماية المستخدمين حسب العمر.";
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}
