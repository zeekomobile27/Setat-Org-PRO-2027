package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.content.res.Configuration;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.view.ViewGroup;
import android.widget.ScrollView;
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

/** Age protection. Only a local age category may be saved; never Play signals or birth dates. All writes on main. */
public final class AgeProtectionManager {
    enum State { CHECKING, NOT_REQUIRED, ADULT, TEEN, MINOR, UNKNOWN, AGE_NOT_SHARED, LOCAL_SCREEN_REQUIRED, LOCAL_SCREEN_CANCELLED, STORE_UNAVAILABLE, VERIFICATION_REQUIRED, APPROVAL_RESTRICTED }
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
    // refresh failure. No persistent Play age cache and no fallback to ADULT.
    private static final long APPLICABILITY_GRACE_MS = 120_000L;
    private static long lastNonMandatoryResult;
    private static boolean mandatorySeen;
    // Local, self-declared screening is distinct from Play-provided signals.
    // It is never used after a failed applicability check or for mandatory sharing.
    private static final String LOCAL_PREFS = "local_age_screen_v1";
    private static final String LOCAL_CATEGORY = "category";
    private static final String LOCAL_ADULT = "adult";
    private static final String LOCAL_PROTECTED = "protected";
    private static boolean localAdult;
    private static boolean localProtected;
    private static boolean localModeAvailable;
    private static boolean optionalAccessDeclined;
    private static boolean userDeclinedAccess;
    private static boolean officialResultActive;
    private static Dialog localScreen;
    private static WeakReference<Activity> localScreenOwner = new WeakReference<>(null);
    private static boolean localScreenRequested;


    private AgeProtectionManager() { }

    public static boolean allowsCommercialFeatures() {
        return stateAllowsCommercialFeatures(state);
    }
    static boolean stateAllowsCommercialFeatures(State candidate) {
        return candidate == State.ADULT || candidate == State.NOT_REQUIRED;
    }
    static boolean shouldOpenLocalScreen(State candidate, boolean localEvaluationAllowed) {
        return candidate == State.LOCAL_SCREEN_REQUIRED && localEvaluationAllowed;
    }
    public static boolean allowsAds() { return allowsCommercialFeatures(); }
    public static boolean allowsExclusiveContent() { return allowsCommercialFeatures(); }
    public static boolean allowsPurchaseRequests() { return allowsCommercialFeatures(); }
    public static boolean allowsChats() { return allowsCommercialFeatures(); }
    public static boolean allowsAnalytics() { return allowsCommercialFeatures(); }
    public static State getState() { return state; }
    public static boolean isChecking() { return state == State.CHECKING; }
    /** Starts a fresh official check only in response to a user action. */
    public static void requestEligibilityCheck(Activity activity) { refresh(activity, true); }
    public static void addListener(Runnable listener) { listeners.add(listener); }
    public static void removeListener(Runnable listener) { listeners.remove(listener); }
    public static void whenSettled(Runnable action) {
        if (isChecking()) settled.add(action); else action.run();
    }

    // Do not request age access or render a dialog over onboarding. The first
    // eligible screen must start the check even if Application consumed the
    // foreground event on the language / connection screen.
    private static boolean isAgeUiReady(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || activity instanceof SplashsctivityActivity
                || activity instanceof LanguageActivity
                || activity instanceof MainactivityActivity) return false;
        SharedPreferences prefs = activity.getSharedPreferences("app_prefs", Context.MODE_PRIVATE);
        return prefs.getBoolean("language_selected", false)
                && prefs.getBoolean("privacy_accepted", false);
    }

    public static void onActivityResumed(Activity activity, boolean foregroundEntry) {
        if (!isAgeUiReady(activity)) return;
        resumedActivity = new WeakReference<>(activity);
        localProtected = LOCAL_PROTECTED.equals(activity.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                .getString(LOCAL_CATEGORY, ""));
        if (foregroundEntry || (lastFinished == 0 && !inFlight && retry == null)) {
            recoveryBatchUsed = false;
            refresh(activity);
        } else if (technicalFailure && !inFlight && retry == null
                && lastFinished != 0 && SystemClock.elapsedRealtime() - lastFinished >= RECOVERY_DELAY_MS) {
            scheduleRecovery();
        }
        // A local age screen is user initiated. Recreate it after configuration
        // changes, but never start it automatically at app launch.
        if (localScreenRequested && state == State.LOCAL_SCREEN_REQUIRED && canEditLocal())
            showLocalScreen(activity, false);
    }

    public static void onActivityPaused(Activity activity) {
        if (resumedActivity.get() == activity) resumedActivity.clear();
        if (localScreenOwner.get() == activity && localScreen != null) {
            localScreen.dismiss();
        }
    }

    private static Activity activeActivity() {
        Activity activity = resumedActivity.get();
        return isAgeUiReady(activity) ? activity : null;
    }

    public static void refresh(Activity activity) { refresh(activity, false); }

    private static void refresh(Activity activity, boolean userInitiated) {
        if (inFlight || localScreen != null || !isAgeUiReady(activity)) return;
        if (userDeclinedAccess && !userInitiated) return;
        // Reuse a recent definitive result; do not throttle unresolved checks on a new foreground entry.
        if (!userInitiated && lastFinished != 0 && !technicalFailure && state != State.VERIFICATION_REQUIRED
                && SystemClock.elapsedRealtime() - lastFinished < 30_000L) return;
        cancelRetry();
        if (userInitiated) {
            optionalAccessDeclined = false;
            recoveryBatchUsed = false;
        }
        attempts = 0;
        updateState(State.CHECKING);
        startAttempt(activity);
    }

    private static void startAttempt(Activity activity) {
        if (!isAgeUiReady(activity)) return;
        inFlight = true;
        attempts++;
        mandatorySeen = false;
        lastNonMandatoryResult = 0L;
        final int request = ++generation;
        timeout = () -> handleFailure(request, null, activity);
        MAIN.postDelayed(timeout, ATTEMPT_TIMEOUT_MS);
        try {
            AgeSignalsManager manager = AgeSignalsManagerFactory.create(activity.getApplicationContext());
            manager.getApplicableAgeFeatures(ApplicableAgeFeaturesRequest.builder().build())
                .addOnSuccessListener(result -> {
                    if (!current(request)) return;
                    if (result.features() == null) { handleFailure(request, null, activity); return; }
                    boolean mandatory = result.features().contains(ApplicableAgeFeature.MANDATORY_SHARING);
                    if (!mandatory) {
                        mandatorySeen = false;
                        lastNonMandatoryResult = SystemClock.elapsedRealtime();
                        // An empty set says only that sharing is not mandatory. It is not an
                        // age signal or permission to use a local DOB declaration as a bypass.
                    } else {
                        mandatorySeen = true;
                        localModeAvailable = false;
                        if (localScreen != null) localScreen.dismiss();
                        lastNonMandatoryResult = 0;
                        if (state != State.CHECKING) updateState(State.CHECKING);
                    }
                    Activity owner = activeActivity();
                    if (owner == null) { handleFailure(request, null, activity); return; }
                    requestOfficialAge(manager, request, owner);
                })
                .addOnFailureListener(error -> handleFailure(request, error, activity));
        } catch (RuntimeException error) { handleFailure(request, error, activity); }
    }

    private static void requestOfficialAge(AgeSignalsManager manager, int request, Activity owner) {
        localModeAvailable = false;
        // A previously accepted local declaration does not override a new official response.
        try {
            restartTimeout(request, owner, 60_000L);
            manager.requestAgeSignalsAccess(AgeSignalsAccessRequest.builder().setActivity(owner).build())
                    .addOnSuccessListener(access -> {
                        if (!current(request)) return;
                        Integer status = access.ageSignalsStatus();
                        if (status == null) { handleFailure(request, null, owner); return; }
                        State accessState = classifyAccessStatus(status);
                        if (accessState == State.VERIFICATION_REQUIRED) {
                            finishOfficial(request, State.VERIFICATION_REQUIRED, owner); return;
                        }
                        if (accessState == State.AGE_NOT_SHARED) {
                            optionalAccessDeclined = true;
                            userDeclinedAccess = true;
                            finish(request, State.AGE_NOT_SHARED, owner);
                            return;
                        }
                        if (accessState != State.CHECKING) {
                            finish(request, State.UNKNOWN, owner); return;
                        }
                        optionalAccessDeclined = false;
                        userDeclinedAccess = false;
                        officialResultActive = true;
                        try {
                            restartTimeout(request, owner, ATTEMPT_TIMEOUT_MS);
                            manager.checkAgeSignals(AgeSignalsRequest.builder().build())
                                    .addOnSuccessListener(signal -> {
                                        if (!current(request)) return;
                                        Integer approval = signal.significantChangeStatus();
                                        if (approval != null && requiresParentalApproval(approval)) {
                                            finishOfficial(request, State.APPROVAL_RESTRICTED, owner); return;
                                        }
                                        finishOfficial(request, classify(signal.ageLower(), signal.ageUpper()), owner);
                                    })
                                    .addOnFailureListener(error -> handleFailure(request, error, owner));
                        } catch (RuntimeException error) { handleFailure(request, error, owner); }
                    })
                    .addOnFailureListener(error -> handleFailure(request, error, owner));
        } catch (RuntimeException error) { handleFailure(request, error, owner); }
    }

    private static void finishOfficial(int request, State next, Activity activity) {
        if (!current(request)) return;
        officialResultActive = true;
        localModeAvailable = false;
        if (next == State.MINOR || next == State.TEEN || next == State.APPROVAL_RESTRICTED
                || next == State.VERIFICATION_REQUIRED) lastRestriction = next;
        if (next == State.ADULT) lastRestriction = null;
        lastFailureCode = null;
        finish(request, next, activity);
    }

    private static void finishLocal(int request, Activity activity) {
        if (!current(request) || mandatorySeen || officialResultActive || lastRestriction != null) return;
        SharedPreferences prefs = activity.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE);
        String category = prefs.getString(LOCAL_CATEGORY, "");
        localAdult = LOCAL_ADULT.equals(category);
        localProtected = LOCAL_PROTECTED.equals(category);
        localModeAvailable = true;
        State next = localProtected ? State.MINOR : localAdult ? State.NOT_REQUIRED : State.LOCAL_SCREEN_REQUIRED;
        finish(request, next, activity);
        // No automatic local date prompt at startup. An unresolved age stays
        // protected until a user requests a gated feature or uses the profile button.
    }

    private static void restartTimeout(int request, Activity owner, long delay) {
        clearTimeout();
        timeout = () -> handleFailure(request, null, owner);
        MAIN.postDelayed(timeout, delay);
    }

    static boolean isRetryable(Throwable error) {
        if (error == null) return true; // Timeout or missing technical response.
        if (!(error instanceof AgeSignalsException)) return false;
        int code = ((AgeSignalsException) error).getErrorCode();
        return code == AgeSignalsErrorCode.NETWORK_ERROR
                || code == AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE
                || code == AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR
                || code == AgeSignalsErrorCode.INTERNAL_ERROR;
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
    private static Integer lastFailureCode;

    private static void handleFailure(int request, Throwable error, Activity activity) {
        if (!current(request)) return;
        lastFailureCode = error instanceof AgeSignalsException
                ? ((AgeSignalsException) error).getErrorCode() : null;
        boolean retryable = isRetryable(error);
        if (retryable && attempts < 2 && activeActivity() != null) {
            clearTimeout();
            // Invalidate the failed attempt before retrying, so late callbacks cannot change policy.
            ++generation;
            long delay = RETRY_DELAY_MS * (1L << Math.min(2, Math.max(0, attempts - 1)));
            retry = () -> {
                retry = null;
                Activity owner = activeActivity();
                if (owner == null) {
                    finish(generation, State.UNKNOWN, activity);
                    technicalFailure = true;
                    scheduleRecovery();
                    return;
                }
                startAttempt(owner);
            };
            MAIN.postDelayed(retry, delay);
            return;
        }
        // Record the concrete failure for the user-facing retry guidance below.
        if (error instanceof AgeSignalsException) {
            int code = ((AgeSignalsException) error).getErrorCode();
            android.util.Log.w("AgeProtection", "Age API error code: " + code);
            if (code == AgeSignalsErrorCode.APP_NOT_OWNED) {
                // Installation provenance is not an age signal; never grant access from it.
                lastNonMandatoryResult = 0;
                if (localScreen != null) localScreen.dismiss();
                finish(request, State.STORE_UNAVAILABLE, activity);
                return;
            }
            android.util.Log.w("AgeProtection", "Age API failure: " + errorMessage(code));
        } else {
            android.util.Log.w("AgeProtection", "Age API request did not complete");
        }
        // A local age screen is an independent fallback only after Play successfully
        // confirmed that sharing is not mandatory and before it returned any user or
        // parental decision. It is never used for NOT_SHARED, mandatory sharing,
        // verification-required, an earlier official restriction, or APP_NOT_OWNED.
        boolean appNotOwned = error instanceof AgeSignalsException
                && ((AgeSignalsException) error).getErrorCode() == AgeSignalsErrorCode.APP_NOT_OWNED;
        if (canUseLocalAgeFallback(mandatorySeen, userDeclinedAccess, officialResultActive,
                lastRestriction, lastNonMandatoryResult, SystemClock.elapsedRealtime(), appNotOwned)) {
            finishLocal(request, activity);
            return;
        }
        finish(request, State.UNKNOWN, activity);
        technicalFailure = retryable;
        if (retryable) {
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
        if (lower == null || lower < 0 || (upper != null && (upper < lower || upper < 0))) return State.UNKNOWN;
        if (lower >= 18) return State.ADULT;
        if (upper != null && upper < 18) return lower >= 13 ? State.TEEN : State.MINOR;
        return State.UNKNOWN; // A range crossing 18 is never treated as adult.
    }

    static State classifyAccessStatus(Integer status) {
        if (status == null) return State.UNKNOWN;
        if (status == AgeSignalsStatus.SHARED) return State.CHECKING;
        if (status == AgeSignalsStatus.NOT_SHARED) return State.AGE_NOT_SHARED;
        if (status == AgeSignalsStatus.VERIFICATION_REQUIRED) return State.VERIFICATION_REQUIRED;
        return State.UNKNOWN;
    }

    static boolean requiresParentalApproval(int status) {
        return status == SignificantChangeStatus.PENDING || status == SignificantChangeStatus.DECLINED;
    }

    static boolean canUseLocalAgeFallback(boolean mandatory, boolean userDeclined,
                                          boolean officialResult, State priorRestriction,
                                          long applicableAt, long now, boolean appNotOwned) {
        return !mandatory && !userDeclined && !officialResult && priorRestriction == null
                && applicableAt > 0L && now >= applicableAt
                && now - applicableAt < APPLICABILITY_GRACE_MS && !appNotOwned;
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
        if (next == State.VERIFICATION_REQUIRED && !verificationNoticeShown && isAgeUiReady(activity)) {
            verificationNoticeShown = true;
            showRestriction(activity);
        }
    }


    // Both automatic and profile entry use the app's real shared dialog factory.
    private static boolean canEditLocal() {
        return localModeAvailable && !mandatorySeen && !officialResultActive
                && lastRestriction == null && !inFlight && !technicalFailure
                && lastNonMandatoryResult > 0L
                && SystemClock.elapsedRealtime() >= lastNonMandatoryResult
                && SystemClock.elapsedRealtime() - lastNonMandatoryResult < APPLICABILITY_GRACE_MS
                && (state == State.LOCAL_SCREEN_REQUIRED || state == State.NOT_REQUIRED || state == State.MINOR);
    }

    private static void offerLocalScreen(Activity activity) {
        if (isAgeUiReady(activity) && shouldOpenLocalScreen(state, canEditLocal())) {
            localScreenRequested = true;
            showLocalScreen(activity, false);
        }
    }

    /** Separate profile action. Manual declarations never override a Play restriction. */
    public static void showManualAgeDialog(Activity activity) {
        if (!isAgeUiReady(activity) || localScreen != null) return;
        if (canEditLocal()) {
            localScreenRequested = true;
            showLocalScreen(activity, true);
            return;
        }
        boolean en = isEnglish(activity);
        LinearLayout content = verticalContainer(activity);
        View retryButton = dialogButton(activity, content, en ? "Check again" : "إعادة التحقق");
        View closeButton = dialogButton(activity, content, en ? "Close" : "إغلاق");
        String message;
        if (state == State.AGE_NOT_SHARED) message = en
                ? "Google Play has not shared an age range. This does not mean you are underage. Checking again may return the same result. You can still use the basic musical features."
                : "لم يشارك Google Play الفئة العمرية. هذا لا يعني أنك قاصر. قد تعيد المحاولة النتيجة نفسها. يمكنك متابعة استخدام وظائف العزف الأساسية.";
        else if (state == State.VERIFICATION_REQUIRED) message = en
                ? "Google Play requires age verification. Complete it in Google Play, then return and check again."
                : "يتطلب Google Play التحقق من العمر. أكمله في Google Play ثم عُد وأعد التحقق.";
        else if (state == State.STORE_UNAVAILABLE) message = en
                ? "Google Play could not verify this installation. Open the Play-installed version and retry."
                : "تعذر على Google Play التحقق من هذا التثبيت. افتح النسخة المثبتة من Play ثم أعد المحاولة.";
        else if (state == State.UNKNOWN) message = failureMessage(en);
        else message = en
                ? "Google Play age information takes priority. Manual entry cannot replace official verification."
                : "تُعتمد معلومات العمر من Google Play أولاً. لا يحل الإدخال اليدوي محل التحقق الرسمي.";
        Dialog dialog = createAgeDialog(activity, content,
                en ? "Age information" : "معلومات العمر", message);
        trackDialog(activity, dialog);
        retryButton.setOnClickListener(v -> {
            dialog.dismiss();
            clearTrackedDialog(dialog);
            retryWithFeedback(activity);
        });
        closeButton.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    // A Play access request does not necessarily show UI. Report its outcome
    // without changing eligibility, sharing choices or parental decisions.
    private static void retryWithFeedback(Activity activity) {
        if (!isAgeUiReady(activity)) return;
        final boolean en = isEnglish(activity);
        final Context app = activity.getApplicationContext();
        Toast.makeText(app, en ? "Checking age information…" : "جارٍ إعادة التحقق من معلومات العمر…",
                Toast.LENGTH_SHORT).show();
        refresh(activity, true);
        whenSettled(() -> MAIN.post(() -> {
            if (activeActivity() == null) return;
            State result = state;
            String message;
            if (result == State.ADULT) {
                message = en ? "Age information confirmed." : "تم تأكيد الفئة العمرية.";
            } else if (result == State.AGE_NOT_SHARED) {
                message = en ? "Google Play still has not shared an age range."
                        : "لم يشارك Google Play الفئة العمرية حتى الآن.";
            } else if (result == State.VERIFICATION_REQUIRED) {
                message = en ? "Google Play requires further verification."
                        : "يتطلب Google Play استكمال التحقق الرسمي.";
            } else if (result == State.CHECKING) {
                message = en ? "Age check is not complete yet." : "لم يكتمل التحقق من العمر بعد.";
            } else if (result == State.UNKNOWN || result == State.STORE_UNAVAILABLE) {
                message = failureMessage(en);
            } else if (result == State.LOCAL_SCREEN_REQUIRED) {
                message = en ? "Additional age information is required."
                        : "يلزم استكمال معلومات العمر.";
            } else if (result == State.NOT_REQUIRED) {
                message = en ? "Age screening completed." : "اكتمل تقييم العمر.";
            } else {
                message = en ? "Age protection remains active." : "لا تزال الحماية العمرية سارية.";
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show();
        }));
    }

    private static void showLocalScreen(Activity activity, boolean manual) {
        if (!canEditLocal() || localScreen != null || !isAgeUiReady(activity)) return;
        localScreenRequested = true;
        boolean en = isEnglish(activity);
        LinearLayout container = verticalContainer(activity);
        LinearLayout fields = new LinearLayout(activity);
        fields.setOrientation(LinearLayout.HORIZONTAL);
        fields.setBaselineAligned(false);
        fields.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        fields.setGravity(Gravity.CENTER);
        fields.setClipChildren(false);
        fields.setClipToPadding(false);
        int margin = dp(activity, 4);
        EditText day = dateField(activity, en ? "Day" : "اليوم", 2);
        EditText month = dateField(activity, en ? "Month" : "الشهر", 2);
        EditText year = dateField(activity, en ? "Year" : "السنة", 4);
        for (EditText field : new EditText[]{day, month, year}) {
            // Draw the shared input background on a separate fixed-height frame.
            // EditText scroll / baseline clipping cannot cut the rounded stroke.
            FrameLayout frame = new FrameLayout(activity);
            frame.setBackgroundResource(R.drawable.bg_input_field);
            frame.setClipChildren(false);
            frame.setClipToPadding(false);
            frame.addView(field, new FrameLayout.LayoutParams(-1, -1));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(activity, 52), 1f);
            params.setMargins(margin, dp(activity, 4), margin, dp(activity, 12));
            fields.addView(frame, params);
        }
        container.addView(fields, new LinearLayout.LayoutParams(-1, -2));
        View save = dialogButton(activity, container, manual ? (en ? "Save" : "حفظ") : (en ? "Continue" : "متابعة"));
        View close = dialogButton(activity, container, manual ? (en ? "Cancel" : "إلغاء") : (en ? "Later" : "لاحقاً"));
        Dialog dialog = createAgeDialog(activity, container,
                en ? "Age information" : "معلومات العمر",
                en ? "Enter your date of birth. Only the age category is saved on this device."
                        : "أدخل تاريخ ميلادك. تُحفظ الفئة العمرية فقط على هذا الجهاز.");
        trackDialog(activity, dialog);
        dialog.setOnDismissListener(ignored -> {
            day.setText(""); month.setText(""); year.setText("");
            clearTrackedDialog(dialog);
        });
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        close.setOnClickListener(v -> {
            localScreenRequested = false;
            localModeAvailable = false;
            updateState(State.LOCAL_SCREEN_CANCELLED);
            dialog.dismiss();
        });
        dialog.setOnCancelListener(ignored -> {
            localScreenRequested = false;
            localModeAvailable = false;
            updateState(State.LOCAL_SCREEN_CANCELLED);
        });
        save.setOnClickListener(v -> {
            if (!canEditLocal()) { dialog.dismiss(); return; }
            try {
                int y = Integer.parseInt(year.getText().toString().trim());
                int m = Integer.parseInt(month.getText().toString().trim());
                int d = Integer.parseInt(day.getText().toString().trim());
                int age = ageOnDate(y, m, d, Calendar.getInstance());
                if (age < 0) throw new IllegalArgumentException();
                // Once a user has declared a protected age, manual re-entry cannot remove
                // that protection. Corrections that reduce protection require independent verification.
                if (!allowsLocalCorrection(localProtected, age)) {
                    Toast.makeText(activity, en ? "This correction requires independent age verification."
                            : "يتطلب هذا التصحيح تحققاً مستقلاً من العمر.", Toast.LENGTH_LONG).show();
                    dialog.dismiss();
                    clearTrackedDialog(dialog);
                    refresh(activity, true);
                    return;
                }
                localAdult = age >= 18;
                localProtected = !localAdult;
                activity.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                        .putString(LOCAL_CATEGORY, localAdult ? LOCAL_ADULT : LOCAL_PROTECTED).apply();
                updateState(localAdult ? State.NOT_REQUIRED : State.MINOR);
                localScreenRequested = false;
                dialog.dismiss();
            } catch (IllegalArgumentException error) {
                Toast.makeText(activity, en ? "Enter a valid date." : "أدخل تاريخاً صحيحاً.", Toast.LENGTH_SHORT).show();
            }
        });
        container.setFocusableInTouchMode(true);
        container.requestFocus();
        dialog.show();
    }

    private static boolean isEnglish(Context context) {
        return "en".equals(context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                .getString("app_language", "ar"));
    }
    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
    private static LinearLayout verticalContainer(Activity activity) {
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER_HORIZONTAL);
        container.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return container;
    }
    // Reuse the real shared dialog, including its title, description, background,
    // moving border and buttons. Limit the *whole* age content to the visible
    // viewport; unlike a controls-only ScrollView this also works in landscape
    // and with the numeric keyboard open. No other dialogs are modified.
    private static Dialog createAgeDialog(Activity activity, LinearLayout content,
                                          String title, String description) {
        Dialog dialog = DialogHelper.createBaseGlassDialog(activity, content, title, description);
        View root = dialog.findViewById(R.id.dialogRootView);
        LinearLayout wrapper = dialog.findViewById(R.id.mainContentWrapper);
        View backdrop = dialog.findViewById(R.id.blurCenterWindow);
        View border = dialog.findViewById(R.id.centerMovingBorder);
        if (root == null || wrapper == null || backdrop == null || border == null) return dialog;

        TextView titleView = wrapper.findViewById(R.id.tvDialogTitle);
        TextView descView = wrapper.findViewById(R.id.tvDialogDescription);
        LinearLayout dynamic = wrapper.findViewById(R.id.dialogDynamicContainer);
        if (titleView == null || descView == null || dynamic == null
                || titleView.getParent() != wrapper || descView.getParent() != wrapper
                || dynamic.getParent() != wrapper) return dialog;

        // Keep the original shared title/description and controls, but give the
        // header and the body their own non-overlapping, wrap-content rows.
        // Fresh layout params prevent old margins/weights from affecting the rows.
        wrapper.removeView(titleView);
        wrapper.removeView(descView);
        wrapper.removeView(dynamic);
        LinearLayout inner = verticalContainer(activity);
        LinearLayout header = verticalContainer(activity);
        header.setBaselineAligned(false);
        header.addView(titleView, new LinearLayout.LayoutParams(-1, -2));
        header.addView(descView, new LinearLayout.LayoutParams(-1, -2));
        inner.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(-1, -2);
        inner.addView(dynamic, bodyParams);

        AgeScrollView scroll = new AgeScrollView(activity);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setClipToPadding(true);
        scroll.addView(inner, new ScrollView.LayoutParams(-1, -2));
        wrapper.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        Runnable resize = () -> {
            Configuration config = activity.getResources().getConfiguration();
            boolean compact = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
            int screenWidth = root.getWidth() > 0 ? root.getWidth()
                    : dp(activity, Math.max(1, config.screenWidthDp));
            int screenHeight = root.getHeight() > 0 ? root.getHeight()
                    : dp(activity, Math.max(1, config.screenHeightDp));
            Rect visible = new Rect();
            root.getWindowVisibleDisplayFrame(visible);
            if (visible.height() > 0) screenHeight = Math.min(screenHeight, visible.height());
            int width = Math.max(1, Math.min(dp(activity, compact ? 380 : 320),
                    screenWidth - dp(activity, 24)));
            setAgeWidth(wrapper, width);
            setAgeWidth(backdrop, width);
            setAgeWidth(border, width);
            int top = dp(activity, compact ? 12 : 24);
            int bottom = dp(activity, compact ? 8 : 15);
            int sides = dp(activity, 20);
            if (wrapper.getPaddingTop() != top || wrapper.getPaddingBottom() != bottom
                    || wrapper.getPaddingLeft() != sides || wrapper.getPaddingRight() != sides) {
                wrapper.setPadding(sides, top, sides, bottom);
            }
            setAgeBottomMargin(titleView, dp(activity, compact ? 8 : 15));
            // A measured gap after the whole header (including its text shadow)
            // keeps it clear of the first input row even with wrapped Arabic text.
            setAgeBottomMargin(header, dp(activity, compact ? 16 : 24));
            scroll.setHeightLimit(Math.max(1, screenHeight - top - bottom - dp(activity, 24)));
        };
        resize.run();
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> resize.run());
        root.getViewTreeObserver().addOnGlobalLayoutListener(resize::run);
        return dialog;
    }

    private static void setAgeWidth(View view, int width) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params.width != width) { params.width = width; view.setLayoutParams(params); }
    }

    private static void setAgeBottomMargin(View view, int margin) {
        if (view == null || !(view.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) view.getLayoutParams();
        if (params.bottomMargin != margin) { params.bottomMargin = margin; view.setLayoutParams(params); }
    }

    private static final class AgeScrollView extends ScrollView {
        private int heightLimit = Integer.MAX_VALUE;
        AgeScrollView(Context context) { super(context); }
        void setHeightLimit(int limit) {
            if (heightLimit != limit) { heightLimit = limit; requestLayout(); }
        }
        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int mode = View.MeasureSpec.getMode(heightSpec);
            int size = mode == View.MeasureSpec.UNSPECIFIED ? heightLimit
                    : Math.min(heightLimit, View.MeasureSpec.getSize(heightSpec));
            super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.AT_MOST));
        }
    }
    static boolean allowsLocalCorrection(boolean previouslyProtected, int age) {
        return age >= 0 && (!previouslyProtected || age < 18);
    }
    private static View dialogButton(Activity activity, LinearLayout container, String label) {
        View button = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, container, false);
        TextView text = button.findViewById(R.id.tvButtonText);
        text.setText(label);
        button.setClickable(true);
        button.setFocusable(true);
        container.addView(button);
        return button;
    }
    private static void trackDialog(Activity activity, Dialog dialog) {
        localScreen = dialog;
        localScreenOwner = new WeakReference<>(activity);
        dialog.setOnDismissListener(ignored -> clearTrackedDialog(dialog));
    }
    private static void clearTrackedDialog(Dialog dialog) {
        if (localScreen == dialog) { localScreen = null; localScreenOwner.clear(); }
    }
    private static EditText dateField(Activity activity, String hint, int length) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setContentDescription(hint);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setSaveEnabled(false);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(length)});
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xBBFFFFFF);
        input.setTextSize(14);
        input.setGravity(Gravity.CENTER);
        input.setBackground(null);
        input.setIncludeFontPadding(true);
        input.setPadding(dp(activity, 6), dp(activity, 5), dp(activity, 6), dp(activity, 5));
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
        if (context instanceof Activity && isAgeUiReady((Activity) context)
                && shouldOpenLocalScreen(state, canEditLocal())) {
            localScreenRequested = true;
            showLocalScreen((Activity) context, false);
            return;
        }
        if (context instanceof Activity && isAgeUiReady((Activity) context) && state != State.CHECKING
                && (state == State.UNKNOWN || state == State.STORE_UNAVAILABLE
                || state == State.VERIFICATION_REQUIRED || state == State.AGE_NOT_SHARED
                || state == State.LOCAL_SCREEN_CANCELLED)
                && localScreen == null) {
            showManualAgeDialog((Activity) context);
            return;
        }
        boolean en = "en".equals(context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        String message;
        if (state == State.VERIFICATION_REQUIRED) message = en ? "Complete age verification in Google Play, then reopen the app." : "أكمل التحقق من العمر في Google Play ثم أعد فتح التطبيق.";
        else if (state == State.STORE_UNAVAILABLE) message = en ? "Google Play could not establish ownership of this installation. Age information is unavailable; use a supported installation to verify eligibility." : "لم يتمكن Google Play من التحقق من ملكية هذه النسخة. معلومات العمر غير متاحة؛ يلزم تثبيت مدعوم للتحقق من الأهلية.";
        else if (state == State.AGE_NOT_SHARED) message = en
                ? "Age information was not shared in Google Play. Restricted features remain unavailable; review the age-sharing choice in Google Play."
                : "لم تتم مشاركة معلومات العمر عبر Google Play. تبقى الميزات المقيّدة غير متاحة؛ راجع خيار مشاركة العمر في Google Play.";
        else if (state == State.LOCAL_SCREEN_REQUIRED) message = en
                ? "Official age information is needed for this feature."
                : "يلزم توفر معلومات عمر رسمية لاستخدام هذه الميزة.";
        else if (state == State.LOCAL_SCREEN_CANCELLED) message = en
                ? "Age screening was cancelled. Retry when you are ready."
                : "تم إلغاء التحقق العمري. أعد المحاولة عندما تكون مستعداً.";
        else if (state == State.CHECKING) message = en
                ? "Age verification is in progress. Restricted features will remain unavailable until the result is confirmed."
                : "التحقق العمري جارٍ. تبقى الميزات المقيّدة غير متاحة حتى تأكيد النتيجة.";
        else if (state == State.UNKNOWN) {
            message = failureMessage(en);
        }
        else if (state == State.TEEN) message = en ? "This feature is not available for your age group." : "هذه الميزة غير متاحة لفئتك العمرية.";
        else message = en ? "This feature is restricted for age protection." : "هذه الميزة مقيّدة لحماية المستخدمين حسب العمر.";
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }

    private static String errorMessage(int code) {
        if (code == AgeSignalsErrorCode.API_NOT_AVAILABLE) return "API_NOT_AVAILABLE";
        if (code == AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND) return "PLAY_STORE_NOT_FOUND";
        if (code == AgeSignalsErrorCode.NETWORK_ERROR) return "NETWORK_ERROR";
        if (code == AgeSignalsErrorCode.PLAY_SERVICES_NOT_FOUND) return "PLAY_SERVICES_NOT_FOUND";
        if (code == AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE) return "CANNOT_BIND_TO_SERVICE";
        if (code == AgeSignalsErrorCode.PLAY_STORE_VERSION_OUTDATED) return "PLAY_STORE_VERSION_OUTDATED";
        if (code == AgeSignalsErrorCode.PLAY_SERVICES_VERSION_OUTDATED) return "PLAY_SERVICES_VERSION_OUTDATED";
        if (code == AgeSignalsErrorCode.SDK_VERSION_OUTDATED) return "SDK_VERSION_OUTDATED";
        if (code == AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR) return "CLIENT_TRANSIENT_ERROR";
        if (code == AgeSignalsErrorCode.APP_NOT_OWNED) return "APP_NOT_OWNED";
        if (code == AgeSignalsErrorCode.DEVICE_NOT_SUPPORTED) return "DEVICE_NOT_SUPPORTED";
        if (code == AgeSignalsErrorCode.INTERNAL_ERROR) return "INTERNAL_ERROR";
        return "AGE_SIGNALS_ERROR_" + code;
    }

    private static String failureMessage(boolean en) {
        Integer code = lastFailureCode;
        if (code == null) return en
                ? "Age verification could not be completed. Please retry. No age category has been inferred."
                : "تعذر إكمال التحقق العمري. يرجى إعادة المحاولة. لم يتم استنتاج أي فئة عمرية.";
        if (code == AgeSignalsErrorCode.API_NOT_AVAILABLE) return en
                ? "Google Play age verification is not available for this app or device. Update Google Play and retry."
                : "التحقق العمري من Google Play غير متاح لهذا التطبيق أو الجهاز. حدّث Google Play ثم أعد المحاولة.";
        if (code == AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND) return en
                ? "Google Play Store is not available on this device. Age eligibility cannot be confirmed here."
                : "متجر Google Play غير متاح على هذا الجهاز. لا يمكن تأكيد الأهلية العمرية هنا.";
        if (code == AgeSignalsErrorCode.NETWORK_ERROR) return en
                ? "A network connection is needed to verify age. Reconnect and retry."
                : "يلزم اتصال بالشبكة للتحقق من العمر. أعد الاتصال ثم حاول مجدداً.";
        if (code == AgeSignalsErrorCode.PLAY_SERVICES_NOT_FOUND) return en
                ? "Google Play services are unavailable. Update or enable them, then retry."
                : "خدمات Google Play غير متاحة. حدّثها أو فعّلها ثم أعد المحاولة.";
        if (code == AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE) return en
                ? "Google Play could not start the age check. Retry in a moment."
                : "تعذر بدء التحقق عبر Google Play. أعد المحاولة بعد قليل.";
        if (code == AgeSignalsErrorCode.PLAY_STORE_VERSION_OUTDATED) return en
                ? "Update Google Play Store, then retry the age check."
                : "حدّث متجر Google Play ثم أعد التحقق من العمر.";
        if (code == AgeSignalsErrorCode.PLAY_SERVICES_VERSION_OUTDATED) return en
                ? "Update Google Play services, then retry the age check."
                : "حدّث خدمات Google Play ثم أعد التحقق من العمر.";
        if (code == AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR || code == AgeSignalsErrorCode.INTERNAL_ERROR) return en
                ? "Google Play had a temporary age-check problem. Retry shortly."
                : "حدثت مشكلة مؤقتة في التحقق عبر Google Play. أعد المحاولة بعد قليل.";
        if (code == AgeSignalsErrorCode.DEVICE_NOT_SUPPORTED) return en
                ? "This device is not supported for Google Play age verification. Restricted features stay unavailable."
                : "هذا الجهاز غير مدعوم للتحقق العمري من Google Play. تبقى الميزات المقيّدة غير متاحة.";
        if (code == AgeSignalsErrorCode.SDK_VERSION_OUTDATED) return en
                ? "The app's age-verification component is outdated. Update the app to continue."
                : "مكوّن التحقق العمري في التطبيق قديم. حدّث التطبيق للمتابعة.";
        return en
                ? "Google Play could not confirm age eligibility. Restricted features stay unavailable."
                : "تعذر على Google Play تأكيد الأهلية العمرية. تبقى الميزات المقيّدة غير متاحة.";
    }
}
