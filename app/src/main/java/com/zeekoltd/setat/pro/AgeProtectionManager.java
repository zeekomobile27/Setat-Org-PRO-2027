package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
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

/** Age protection. Only the independently declared local category is saved; never Play signals or birth dates. All writes on main. */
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
    // refresh failure. No persistent Play age cache and no fallback to ADULT.
    private static final long APPLICABILITY_GRACE_MS = 120_000L;
    private static long lastNonMandatoryResult;
    private static boolean mandatorySeen;
    private static Runnable applicabilityExpiry;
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
    private static boolean officialResultActive;
    private static boolean localScreenOffered;
    private static Dialog localScreen;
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
        localProtected = LOCAL_PROTECTED.equals(activity.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                .getString(LOCAL_CATEGORY, ""));
        if (state == State.LOCAL_SCREEN_REQUIRED && !localScreenOffered && !foregroundEntry) offerLocalScreen(activity);
        if (foregroundEntry) {
            recoveryBatchUsed = false;
            refresh(activity);
            if (state == State.LOCAL_SCREEN_REQUIRED && !localScreenOffered && !inFlight) offerLocalScreen(activity);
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

    public static void refresh(Activity activity) { refresh(activity, false); }

    private static void refresh(Activity activity, boolean userInitiated) {
        if (inFlight || localScreen != null || activity.isFinishing() || activity.isDestroyed()) return;
        // Reuse a recent definitive result; do not throttle unresolved checks on a new foreground entry.
        if (!userInitiated && lastFinished != 0 && !technicalFailure && state != State.VERIFICATION_REQUIRED
                && SystemClock.elapsedRealtime() - lastFinished < 30_000L) return;
        cancelRetry();
        if (userInitiated) {
            optionalAccessDeclined = false;
            recoveryBatchUsed = false;
        }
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
                    boolean mandatory = result.features().contains(ApplicableAgeFeature.MANDATORY_SHARING);
                    if (!mandatory) {
                        mandatorySeen = false;
                        lastNonMandatoryResult = SystemClock.elapsedRealtime();
                        // An empty set says nothing about age. Prefer Google Play's consented
                        // range. Only use an independent local screen when sharing is unavailable
                        // by choice and the successful applicability check says it is not mandatory.
                        if (optionalAccessDeclined && !officialResultActive && lastRestriction == null) {
                            finishLocal(request, activity);
                            return;
                        }
                    } else {
                        mandatorySeen = true;
                        localModeAvailable = false;
                        if (localScreen != null) localScreen.dismiss();
                        lastNonMandatoryResult = 0;
                        cancelApplicabilityExpiry();
                        if (allowsPurchaseRequests()) updateState(State.CHECKING);
                    }
                    Activity owner = activeActivity();
                    if (owner == null) { handleFailure(request, null, activity); return; }
                    requestOfficialAge(manager, request, owner, mandatory);
                })
                .addOnFailureListener(error -> handleFailure(request, error, activity));
        } catch (RuntimeException error) { handleFailure(request, error, activity); }
    }

    private static void requestOfficialAge(AgeSignalsManager manager, int request,
                                           Activity owner, boolean mandatory) {
        localModeAvailable = false;
        // A previously accepted local declaration does not override a new official response.
        try {
            restartTimeout(request, owner, 60_000L);
            manager.requestAgeSignalsAccess(AgeSignalsAccessRequest.builder().setActivity(owner).build())
                    .addOnSuccessListener(access -> {
                        if (!current(request)) return;
                        Integer status = access.ageSignalsStatus();
                        if (status == null) { handleFailure(request, null, owner); return; }
                        if (status == AgeSignalsStatus.VERIFICATION_REQUIRED) {
                            finishOfficial(request, State.VERIFICATION_REQUIRED, owner); return;
                        }
                        if (status == AgeSignalsStatus.NOT_SHARED && !mandatory) {
                            optionalAccessDeclined = true;
                            if (!officialResultActive && lastRestriction == null) finishLocal(request, owner);
                            else finish(request, State.UNKNOWN, owner);
                            return;
                        }
                        if (status != AgeSignalsStatus.SHARED) {
                            finish(request, State.UNKNOWN, owner); return;
                        }
                        optionalAccessDeclined = false;
                        officialResultActive = true;
                        try {
                            restartTimeout(request, owner, ATTEMPT_TIMEOUT_MS);
                            manager.checkAgeSignals(AgeSignalsRequest.builder().build())
                                    .addOnSuccessListener(signal -> {
                                        if (!current(request)) return;
                                        Integer approval = signal.significantChangeStatus();
                                        if (approval != null && (approval == SignificantChangeStatus.PENDING
                                                || approval == SignificantChangeStatus.DECLINED)) {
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
        scheduleApplicabilityExpiry();
        Activity owner = activeActivity();
        if (next == State.LOCAL_SCREEN_REQUIRED && owner != null && !localScreenOffered) offerLocalScreen(owner);
    }

    private static void restartTimeout(int request, Activity owner, long delay) {
        clearTimeout();
        timeout = () -> handleFailure(request, null, owner);
        MAIN.postDelayed(timeout, delay);
    }

    private static boolean canReuseNonMandatory() {
        return !mandatorySeen && !officialResultActive && optionalAccessDeclined && localAdult && !localProtected && lastRestriction == null && lastNonMandatoryResult != 0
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


    // Both automatic and profile entry use the app's real shared dialog factory.
    private static boolean canEditLocal() {
        return localModeAvailable && !mandatorySeen && !officialResultActive
                && lastRestriction == null && !inFlight && !technicalFailure
                && (state == State.LOCAL_SCREEN_REQUIRED || state == State.NOT_REQUIRED || state == State.MINOR);
    }

    private static void offerLocalScreen(Activity activity) {
        if (state == State.LOCAL_SCREEN_REQUIRED && canEditLocal()) showLocalScreen(activity, false);
    }

    /** Separate profile action. Manual declarations never override a Play restriction. */
    public static void showManualAgeDialog(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed() || localScreen != null) return;
        if (canEditLocal()) {
            showLocalScreen(activity, true);
            return;
        }
        boolean en = isEnglish(activity);
        LinearLayout content = verticalContainer(activity);
        View retryButton = dialogButton(activity, content, en ? "Check with Google Play" : "التحقق عبر Google Play");
        View closeButton = dialogButton(activity, content, en ? "Close" : "إغلاق");
        String message = en
                ? "Google Play age information takes priority. Manual entry cannot replace official verification."
                : "تُعتمد معلومات العمر من Google Play أولاً. لا يحل الإدخال اليدوي محل التحقق الرسمي.";
        Dialog dialog = DialogHelper.createBaseGlassDialog(activity, fitDialogContent(activity, content),
                en ? "Age information" : "معلومات العمر", message);
        trackDialog(activity, dialog);
        retryButton.setOnClickListener(v -> { dialog.dismiss(); clearTrackedDialog(dialog); refresh(activity, true); });
        closeButton.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private static void showLocalScreen(Activity activity, boolean manual) {
        if (!canEditLocal() || localScreen != null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!manual) localScreenOffered = true;
        boolean en = isEnglish(activity);
        LinearLayout container = verticalContainer(activity);
        LinearLayout fields = new LinearLayout(activity);
        fields.setOrientation(LinearLayout.HORIZONTAL);
        fields.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        fields.setGravity(Gravity.CENTER);
        int margin = dp(activity, 4);
        EditText day = dateField(activity, en ? "Day" : "اليوم", 2);
        EditText month = dateField(activity, en ? "Month" : "الشهر", 2);
        EditText year = dateField(activity, en ? "Year" : "السنة", 4);
        for (EditText field : new EditText[]{day, month, year}) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(activity, 40), 1f);
            params.setMargins(margin, 0, margin, dp(activity, 12));
            fields.addView(field, params);
        }
        container.addView(fields, new LinearLayout.LayoutParams(-1, -2));
        View save = dialogButton(activity, container, manual ? (en ? "Save" : "حفظ") : (en ? "Continue" : "متابعة"));
        View close = dialogButton(activity, container, manual ? (en ? "Cancel" : "إلغاء") : (en ? "Later" : "لاحقاً"));
        Dialog dialog = DialogHelper.createBaseGlassDialog(activity, fitDialogContent(activity, container),
                en ? "Age information" : "معلومات العمر",
                en ? "Enter your date of birth. Only the age category is saved on this device."
                        : "أدخل تاريخ ميلادك. تُحفظ الفئة العمرية فقط على هذا الجهاز.");
        trackDialog(activity, dialog);
        dialog.setOnDismissListener(ignored -> {
            day.setText(""); month.setText(""); year.setText("");
            clearTrackedDialog(dialog);
        });
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        close.setOnClickListener(v -> dialog.dismiss());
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
                scheduleApplicabilityExpiry();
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
    // Keep the shared window and buttons unchanged. On short displays, scroll only
    // the age-specific controls so the confirm and cancel actions remain reachable.
    private static View fitDialogContent(Activity activity, LinearLayout content) {
        int screenHeight = activity.getResources().getConfiguration().screenHeightDp;
        if (screenHeight <= 0 || screenHeight >= 410) return content;
        ScrollView scroll = new ScrollView(activity);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(activity, Math.max(82, screenHeight - 175))));
        scroll.setFillViewport(false);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        return scroll;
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
        input.setBackgroundResource(R.drawable.bg_input_field);
        input.setPadding(dp(activity, 6), 0, dp(activity, 6), 0);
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
