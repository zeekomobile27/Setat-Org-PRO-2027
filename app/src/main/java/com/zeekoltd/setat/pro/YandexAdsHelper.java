package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.browser.customtabs.CustomTabsIntent;
import com.yandex.mobile.ads.banner.BannerAdEventListener;
import com.yandex.mobile.ads.banner.BannerAdSize;
import com.yandex.mobile.ads.banner.BannerAdView;
import com.yandex.mobile.ads.common.AdError;
import com.yandex.mobile.ads.common.AdRequest;
import com.yandex.mobile.ads.common.AdRequestError;
import com.yandex.mobile.ads.common.ImpressionData;
import com.yandex.mobile.ads.common.YandexAds;
import com.yandex.mobile.ads.interstitial.InterstitialAd;
import com.yandex.mobile.ads.interstitial.InterstitialAdEventListener;
import com.yandex.mobile.ads.interstitial.InterstitialAdLoader;
import com.yandex.mobile.ads.interstitial.InterstitialAdLoadListener;
import com.yandex.mobile.ads.rewarded.Reward;
import com.yandex.mobile.ads.rewarded.RewardedAd;
import com.yandex.mobile.ads.rewarded.RewardedAdEventListener;
import com.yandex.mobile.ads.rewarded.RewardedAdLoader;
import com.yandex.mobile.ads.rewarded.RewardedAdLoadListener;
import java.lang.ref.WeakReference;
import java.util.ArrayList;

public class YandexAdsHelper {
    private static YandexAdsHelper instance;
    private static volatile boolean sdkInitialized;

    public static YandexAdsHelper getInstance(Activity activity) {
        if (instance == null) instance = new YandexAdsHelper(activity);
        else {
            Activity previous = instance.getActivity();
            if (previous != activity) instance.cancelHostBoundWork();
            instance.activityRef = new WeakReference<>(activity);
            instance.density = activity.getResources().getDisplayMetrics().density;
        }
        return instance;
    }

    public static boolean isInitialized() { return sdkInitialized; }

    public static void destroyInstance() {
        if (instance != null) {
            instance.destroyAll();
            instance = null;
        }
    }

    /** Apply a newly saved choice before any subsequent request or SDK initialization. */
    public static void onConsentChanged(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean accepted = AdsConsentManager.isAccepted(activity);
        if (!accepted) AdsDiagnosticReport.clear();
        YandexAds.setUserConsent(accepted);
        YandexAdsHelper helper = instance;
        if (helper == null) return;
        if (!accepted) {
            helper.pendingInitTasks.clear();
            helper.initGeneration++;
            helper.dismissAdDialog();
            helper.suspendBanner();
            helper.destroyInterstitial();
            helper.destroyRewarded();
            return;
        }
        if (SubscriptionManager.getInstance().isStatusResolved()
                && !SubscriptionManager.getInstance().isProActive()) {
            helper.initialize(null);
            if (helper.getActivity() == activity) helper.resumeBanner();
        }
    }

    // Official Yandex demo placements for testing the Yandex SDK integration.
    // Replace these with the production R-M-... placements supplied by Yandex Easy Monetization.
    public static final String INTERSTITIAL_AD_UNIT_ID = "R-M-20446210-1";
    public static final String REWARDED_AD_UNIT_ID = "R-M-20446210-2";
    public static final String BANNER_AD_UNIT_ID = "R-M-20446210-3";

    private WeakReference<Activity> activityRef;
    private float density;
    private final Handler handler;
    private Application application;
    private volatile boolean isSdkInitialized = sdkInitialized;
    private volatile boolean isInitializing;
    private volatile boolean isSubscriptionGatePending;
    private final ArrayList<Runnable> pendingInitTasks = new ArrayList<>();
    private long initGeneration;
    private final SubscriptionManager.StatusListener subscriptionListener = active -> {
        if (active) {
            AdsDiagnosticReport.clear();
            pendingInitTasks.clear();
            initGeneration++;
            isSubscriptionGatePending = false;
            dismissAdDialog();
            destroyBanner();
            destroyInterstitial();
            destroyRewarded();
        } else if (SubscriptionManager.getInstance().isStatusResolved()
                && !isSdkInitialized && !isInitializing && !isSubscriptionGatePending) {
            initializeSdkAfterSubscriptionCheck();
        }
        if (!active) resumeBanner();
    };
    private static boolean commercialAdsBlocked() {
        Activity activity = instance == null ? null : instance.getActivity();
        return SubscriptionManager.getInstance().isProActive()
                || !SubscriptionManager.getInstance().isStatusResolved()
                || activity == null
                || !AdsConsentManager.isAccepted(activity);
    }
    private String currentLang = "ar";

    private InterstitialAdLoader interstitialAdLoader;
    private InterstitialAd mInterstitialAd;
    private boolean isInterstitialLoaded;
    private boolean isInterstitialLoading;
    private long interstitialRequestGeneration;
    private boolean reloadInterstitialOnResume;
    private RewardedAdLoader rewardedAdLoader;
    private RewardedAd mRewardedAd;
    private boolean isRewardLoaded;
    private boolean isRewardedLoading;
    private boolean waitingForRewardedAd;
    private boolean isShowingRewardedAd;
    private long rewardedRequestGeneration;
    private boolean rewardedActionDispatched;
    private boolean rewardEarnedForCurrentAd;
    private boolean downloadDispatchedForCurrentRequest;
    private String pendingUrlAfterAd = "";
    private boolean isShowingAdDialog;
    private Dialog currentAdDialog;
    private Dialog adErrorDialog;
    private OnRewardEarnedListener pendingRewardListener;
    private Runnable pendingRewardedDelivery;
    private RewardedAd rewardedCompletionAd;
    private boolean rewardedAdDismissed;
    private boolean rewardedHostResumedAfterClose;
    private long rewardedClosedAtMs;
    private Runnable rewardedCompletionRunnable;
    private View rewardedTouchBlocker;
    private BannerAdView mBannerAdView;
    private FrameLayout bannerContainer;
    private ImageView bannerPlaceholder;
    private Runnable bannerRetryRunnable;
    private int bannerRetryCount;
    private long bannerRetryAtMs;
    private boolean bannerHasAd;
    private boolean bannerLoading;
    private static final int MAX_BANNER_RETRIES = 2;
    private boolean isDialogLoading;
    private boolean isDialogTimedOut;
    private Dialog adLoadingDialog;
    private long lastRewardedFailAtMs = 0L;
    private long loadingDialogShownAtMs = 0L;
    private Runnable watchCooldownRunnable;
    private Runnable delayedErrorDialogRunnable;
    private Runnable rewardedLoadTimeoutRunnable;
    private Application.ActivityLifecycleCallbacks rewardedTransitionLifecycleCallbacks;

    public interface OnAdsInitializedListener { void onInitialized(); }
    public interface OnRewardEarnedListener { void onRewardEarned(String pendingUrl); }

    private YandexAdsHelper(Activity activity) {
        activityRef = new WeakReference<>(activity);
        density = activity.getResources().getDisplayMetrics().density;
        handler = new Handler(Looper.getMainLooper());
        registerRewardedTransitionCallbacks(activity.getApplication());
        SubscriptionManager.getInstance().addStatusListener(subscriptionListener);
    }

    private String tr(String arabic, String english) { return "en".equals(currentLang) ? english : arabic; }
    public void setCurrentLanguage(String lang) { if (lang != null) currentLang = lang; }
    public String getCurrentLanguage() { return currentLang; }
    public Activity getActivity() { return activityRef != null ? activityRef.get() : null; }

    public void initialize(OnAdsInitializedListener listener) {
        if (listener != null) addPendingInitTask(listener::onInitialized);
        Activity owner = getActivity();
        if (owner == null || SubscriptionManager.getInstance().isProActive()) {
            pendingInitTasks.clear();
            return;
        }
        if (!AdsConsentManager.isAccepted(owner)) {
            pendingInitTasks.clear();
            return;
        }
        if (!SubscriptionManager.getInstance().isStatusResolved()) {
            if (!isSubscriptionGatePending) {
                isSubscriptionGatePending = true;
                final long generation = ++initGeneration;
                SubscriptionManager.getInstance().checkSubscriptionStatus(isPro -> {
                    isSubscriptionGatePending = false;
                    if (generation != initGeneration || isPro || owner != getActivity()
                            || !isActivityValid() || !AdsConsentManager.isAccepted(getActivity())
                            || !SubscriptionManager.getInstance().isStatusResolved()) {
                        if (isPro || generation != initGeneration || owner != getActivity()) pendingInitTasks.clear();
                        return;
                    }
                    initializeSdkAfterSubscriptionCheck();
                });
            }
            return;
        }
        if (isSdkInitialized || sdkInitialized) {
            isSdkInitialized = true;
            executePendingTasks();
            return;
        }
        initializeSdkAfterSubscriptionCheck();
    }

    private void initializeSdkAfterSubscriptionCheck() {
        Activity activity = getActivity();
        if (activity == null || !isActivityValid()
                || !SubscriptionManager.getInstance().isStatusResolved()) return;
        if (SubscriptionManager.getInstance().isProActive()
                || !AdsConsentManager.isAccepted(activity)) {
            pendingInitTasks.clear();
            return;
        }
        if (isSdkInitialized || sdkInitialized) {
            isSdkInitialized = true;
            executePendingTasks();
            return;
        }
        if (isInitializing) return;
        isInitializing = true;
        ++initGeneration;
        YandexAds.setUserConsent(AdsConsentManager.isAccepted(activity));
        logDiagnostic("INIT", "started after resolved VIP and accepted consent");
        try {
            YandexAds.initialize(activity.getApplicationContext(), () -> {
                handler.post(() -> {
                    sdkInitialized = true;
                    isSdkInitialized = true;
                    isInitializing = false;
                    logDiagnostic("INIT", "initialized");
                    // The SDK init cannot be cancelled once started. The pending queue is
                    // cleared on pause/revocation and contains only work for the current owner.
                    executePendingTasks();
                });
            });
        } catch (RuntimeException error) {
            isInitializing = false;
            pendingInitTasks.clear();
            logDiagnostic("INIT_FAIL", error.getClass().getSimpleName());
        }
    }

    private void addPendingInitTask(Runnable task) {
        String taskType = task.getClass().getName();
        for (int i = pendingInitTasks.size() - 1; i >= 0; i--) {
            if (pendingInitTasks.get(i).getClass().getName().equals(taskType)) {
                pendingInitTasks.remove(i);
            }
        }
        if (pendingInitTasks.size() >= 8) pendingInitTasks.remove(0);
        pendingInitTasks.add(task);
    }

    private void executePendingTasks() {
        Activity activity = getActivity();
        if (!sdkInitialized || !isActivityResumed() || activity == null
                || !AdsConsentManager.isAccepted(activity)
                || !SubscriptionManager.getInstance().isStatusResolved()
                || SubscriptionManager.getInstance().isProActive()) return;
        ArrayList<Runnable> tasks = new ArrayList<>(pendingInitTasks);
        pendingInitTasks.clear();
        for (Runnable task : tasks) {
            if (!isActivityResumed() || !isActivityValid()
                    || !AdsConsentManager.isAccepted(getActivity())
                    || SubscriptionManager.getInstance().isProActive()) break;
            try { task.run(); }
            catch (RuntimeException error) { logDiagnostic("INIT_TASK", error.getClass().getSimpleName()); }
        }
    }

    private static void logDiagnostic(String event, String detail) {
        Activity owner = instance == null ? null : instance.getActivity();
        AdsDiagnosticReport.record(owner, event, detail);
    }

    private static void logImpression(String format, ImpressionData data) {
        Activity owner = instance == null ? null : instance.getActivity();
        AdsDiagnosticReport.impression(owner, format, data);
    }

    static String diagnosticState() {
        YandexAdsHelper h = instance;
        if (h == null) return "Helper: not created";
        return "Helper initialized: " + h.isSdkInitialized
                + " | initializing: " + h.isInitializing
                + " | subscription check pending: " + h.isSubscriptionGatePending
                + "\nInterstitial loaded/loading: " + h.isInterstitialLoaded + "/" + h.isInterstitialLoading
                + "\nRewarded loaded/loading/showing/waiting: " + h.isRewardLoaded + "/" + h.isRewardedLoading + "/" + h.isShowingRewardedAd + "/" + h.waitingForRewardedAd
                + "\nBanner view/loaded/loading/retries: " + (h.mBannerAdView != null) + "/" + h.bannerHasAd + "/" + h.bannerLoading + "/" + h.bannerRetryCount
                + "\nBanner visible: " + (h.mBannerAdView != null && h.mBannerAdView.getVisibility() == View.VISIBLE)
                + " | placeholder visible: " + (h.bannerPlaceholder != null && h.bannerPlaceholder.getVisibility() == View.VISIBLE);
    }

    private static String errorCode(AdRequestError error) {
        // Keep this compatible with the exact SDK surface on the dependency path:
        // some 8.x API docs expose only the description. If getCode() exists, log
        // its raw value; otherwise report that the SDK did not expose one.
        try {
            java.lang.reflect.Method method = error.getClass().getMethod("getCode");
            Object value = method.invoke(error);
            return value == null ? "UNKNOWN" : String.valueOf(value);
        } catch (Exception ignored) { return "UNAVAILABLE"; }
    }

    private static String errorCategory(String code, String description) {
        String normalizedCode = code == null ? "" : code.toUpperCase(java.util.Locale.ROOT)
                .replaceAll("[^A-Z0-9]", "");
        String normalizedDescription = description == null ? "" : description.trim()
                .toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        // Yandex names this explicit no-inventory result NoAdsAvailable. Its public
        // SDK 8.7 docs do not define a stable numeric code, so never guess one.
        // Match only the whole documented symbolic value, not arbitrary failures.
        if (normalizedCode.equals("NOADSAVAILABLE") || normalizedCode.equals("NOADSAVAILABLEERROR")
                || normalizedDescription.equals("NOADSAVAILABLE")
                || normalizedDescription.equals("NOADSAVAILABLEERROR")) return "NO_FILL";
        if (normalizedCode.contains("NETWORK") || normalizedCode.contains("CONNECTION")
                || normalizedDescription.contains("NETWORK") || normalizedDescription.contains("CONNECTION")) {
            return "CONNECTION_FAILURE";
        }
        return "LOAD_FAILURE";
    }

    private static void logLoadError(String event, AdRequestError error) {
        String code = errorCode(error);
        String description = error.getDescription();
        if (description != null && description.length() > 180) description = description.substring(0, 180);
        logDiagnostic(event, "category=" + errorCategory(code, description)
                + ", code=" + code + ", description=" + description);
    }

    private boolean isActivityResumed() {
        Activity activity = getActivity();
        return activity instanceof LifecycleOwner
                && ((LifecycleOwner) activity).getLifecycle().getCurrentState() == Lifecycle.State.RESUMED
                && isActivityValid();
    }

    private void dismissCurrentAdPrompt() {
        if (currentAdDialog != null) {
            safeDismissDialog(currentAdDialog);
            currentAdDialog = null;
        }
        isShowingAdDialog = false;
    }

    public boolean isInterstitialLoading() { return !commercialAdsBlocked() && isInterstitialLoading; }

    public void loadInterstitialAdSilent() {
        if (commercialAdsBlocked()) return;
        if (!isSdkInitialized) { initialize(this::loadInterstitialAdSilent); return; }
        if (isInterstitialLoaded || isInterstitialLoading) return;
        Activity activity = getActivity();
        if (activity == null || !isActivityResumed()) { reloadInterstitialOnResume = true; return; }
        isInterstitialLoading = true;
        reloadInterstitialOnResume = false;
        final long requestGeneration = ++interstitialRequestGeneration;
        if (interstitialAdLoader == null) interstitialAdLoader = new InterstitialAdLoader(activity.getApplicationContext());
        logDiagnostic("INTERSTITIAL_REQUEST", "generation=" + requestGeneration);
        interstitialAdLoader.loadAd(new AdRequest.Builder(INTERSTITIAL_AD_UNIT_ID).build(), new InterstitialAdLoadListener() {
            @Override public void onAdLoaded(@NonNull InterstitialAd ad) {
                handler.post(() -> {
                    if (requestGeneration != interstitialRequestGeneration || commercialAdsBlocked()
                            || !isActivityResumed()) { ad.setAdEventListener(null); return; }
                    mInterstitialAd = ad; isInterstitialLoaded = true; isInterstitialLoading = false;
                    logDiagnostic("INTERSTITIAL_LOADED", "generation=" + requestGeneration);
                });
            }
            @Override public void onAdFailedToLoad(@NonNull AdRequestError error) {
                handler.post(() -> {
                    if (requestGeneration != interstitialRequestGeneration) return;
                    mInterstitialAd = null; isInterstitialLoaded = false; isInterstitialLoading = false;
                    logLoadError("INTERSTITIAL_LOAD", error);
                });
            }
        });
    }

    public void showInterstitialAd(final Runnable onAdClosed) {
        showInterstitialAd(onAdClosed, null);
    }

    /** The second callback fires only after a real fullscreen impression is dismissed. */
    public void showInterstitialAd(final Runnable onAdClosed, @Nullable Runnable onActuallyClosed) {
        if (commercialAdsBlocked()) {
            if (onAdClosed != null) onAdClosed.run();
            return;
        }
        Activity activity = getActivity();
        if (mInterstitialAd == null || !isInterstitialLoaded || activity == null || !isActivityResumed()) {
            if (onAdClosed != null) onAdClosed.run();
            return;
        }
        InterstitialAd ad = mInterstitialAd;
        ad.setAdEventListener(new InterstitialAdEventListener() {
            private boolean finished;
            private void finish(boolean wasDismissed) {
                if (finished) return;
                finished = true;
                ad.setAdEventListener(null);
                if (mInterstitialAd == ad) mInterstitialAd = null;
                isInterstitialLoaded = false;
                if (wasDismissed && onActuallyClosed != null) onActuallyClosed.run();
                if (onAdClosed != null) onAdClosed.run();
            }
            @Override public void onAdShown() { logDiagnostic("INTERSTITIAL_SHOWN", "callback"); mInterstitialAd = null; isInterstitialLoaded = false; }
            @Override public void onAdFailedToShow(@NonNull AdError error) {
                logDiagnostic("INTERSTITIAL_SHOW_FAIL", error.getDescription());
                finish(false);
            }
            @Override public void onAdDismissed() { logDiagnostic("INTERSTITIAL_DISMISSED", "callback"); finish(true); }
            @Override public void onAdClicked() { logDiagnostic("INTERSTITIAL_CLICK", "callback"); }
            @Override public void onAdImpression(@Nullable ImpressionData data) { logImpression("INTERSTITIAL", data); }
        });
        logDiagnostic("INTERSTITIAL_SHOW_REQUEST", "started");
        try {
            ad.show(activity);
        } catch (RuntimeException error) {
            logDiagnostic("INTERSTITIAL_SHOW_FAIL", error.getClass().getSimpleName());
            ad.setAdEventListener(null);
            if (mInterstitialAd == ad) mInterstitialAd = null;
            isInterstitialLoaded = false;
            if (onAdClosed != null) onAdClosed.run();
        }
    }

    public boolean isInterstitialReady() { return !commercialAdsBlocked() && isInterstitialLoaded && mInterstitialAd != null; }

    private void startRewardedAdLoad() {
        if (commercialAdsBlocked()) { handleBlockedRewardedRequest(); return; }
        // Rewarded requests are permitted only while the user is waiting after tapping Watch Ad.
        if (!waitingForRewardedAd) return;
        if (!isSdkInitialized) {
            initialize(this::startRewardedAdLoad);
            return;
        }
        // Reuse one loader across all set and theme screens.
        if (isRewardLoaded || isRewardedLoading) return;
        Activity activity = getActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || !isActivityResumed()) return;
        if (rewardedAdLoader == null) {
            rewardedAdLoader = new RewardedAdLoader(activity.getApplicationContext());
        }
        cancelDelayedErrorDialog();
        isRewardedLoading = true;
        final long requestGeneration = ++rewardedRequestGeneration;
        logDiagnostic("REWARDED_REQUEST", "generation=" + requestGeneration);
        try {
            rewardedAdLoader.loadAd(new AdRequest.Builder(REWARDED_AD_UNIT_ID).build(), new RewardedAdLoadListener() {
            @Override public void onAdLoaded(@NonNull RewardedAd ad) {
                handler.post(() -> {
                    if (commercialAdsBlocked() || !isActivityResumed()) {
                        ad.setAdEventListener(null);
                        if (requestGeneration == rewardedRequestGeneration) isRewardedLoading = false;
                        return;
                    }
                    // A timed-out/cancelled request is invalidated. Never keep or show a late ad.
                    if (requestGeneration != rewardedRequestGeneration || !isRewardedLoading || !waitingForRewardedAd) {
                        ad.setAdEventListener(null);
                        if (requestGeneration == rewardedRequestGeneration) isRewardedLoading = false;
                        return;
                    }
                    mRewardedAd = ad;
                    isRewardLoaded = true;
                    isRewardedLoading = false;
                    logDiagnostic("REWARDED_LOADED", "generation=" + requestGeneration);
                    if (waitingForRewardedAd) presentLoadedRewardedAd();
                });
            }

            @Override public void onAdFailedToLoad(@NonNull AdRequestError error) {
                handler.post(() -> {
                    if (requestGeneration != rewardedRequestGeneration || !isRewardedLoading) return;
                    lastRewardedFailAtMs = System.currentTimeMillis();
                    isRewardedLoading = false;
                    isRewardLoaded = false;
                    mRewardedAd = null;
                    String code = errorCode(error);
                    String category = errorCategory(code, error.getDescription());
                    logDiagnostic("REWARDED_LOAD_FAIL", "category=" + category + ", code=" + code
                            + ", description=" + error.getDescription());
                    // Any SDK load failure authorizes the existing download fallback.
                    // The independent wait timeout still invalidates the request.
                    completeRewardedLoadFailure(requestGeneration);
                });
            }
            });
        } catch (RuntimeException error) {
            if (requestGeneration == rewardedRequestGeneration) {
                lastRewardedFailAtMs = System.currentTimeMillis();
                isRewardedLoading = false;
                isRewardLoaded = false;
                logDiagnostic("REWARDED_REQUEST_FAIL", error.getClass().getSimpleName());
                if (waitingForRewardedAd) {
                    waitingForRewardedAd = false;
                    dismissAdLoadingDialog();
                    // This is not a network no-fill response. Keep the prompt open so the user
                    // can explicitly try again without being shown a misleading no-ad dialog.
                    Toast.makeText(activity, tr("تعذر بدء طلب الإعلان. حاول مرة أخرى.", "Could not start the ad request. Please try again."), Toast.LENGTH_SHORT).show();
                }
            }
        }
    }

    public void showRewardedAd(OnRewardEarnedListener rewardListener) {
        if (commercialAdsBlocked()) {
            pendingRewardListener = rewardListener;
            handleBlockedRewardedRequest();
            return;
        }
        if (isShowingRewardedAd || isDialogLoading) return;
        pendingRewardListener = rewardListener;
        if (isRewardLoaded && mRewardedAd != null) {
            waitingForRewardedAd = true;
            if (!showAdLoadingDialog()) {
                waitingForRewardedAd = false;
                pendingRewardListener = null;
                return;
            }
            presentLoadedRewardedAd();
            return;
        }

        Activity activity = getActivity();
        if (activity == null || !isActivityResumed()) return;
        downloadDispatchedForCurrentRequest = false;
        waitingForRewardedAd = true;
        if (!showAdLoadingDialog()) {
            waitingForRewardedAd = false;
            pendingRewardListener = null;
            return;
        }

        // Request an ad only after the user explicitly taps Watch Ad.
        if (!isRewardedLoading) startRewardedAdLoad();
        scheduleRewardedWaitTimeout();
    }

    private void presentLoadedRewardedAd() {
        if (commercialAdsBlocked()) { handleBlockedRewardedRequest(); return; }
        Activity activity = getActivity();
        RewardedAd ad = mRewardedAd;
        if (activity == null || !isActivityResumed() || ad == null || !isRewardLoaded || isShowingRewardedAd) {
            if (waitingForRewardedAd && (activity == null || !isActivityValid())) {
                waitingForRewardedAd = false;
                dismissAdLoadingDialog();
            }
            return;
        }

        waitingForRewardedAd = false;
        cancelRewardedWaitTimeout();
        // Lock before calling the SDK so a fast second tap cannot call show() twice.
        isShowingRewardedAd = true;
        rewardEarnedForCurrentAd = false;
        rewardedActionDispatched = false;
        rewardedAdDismissed = false;
        rewardedHostResumedAfterClose = false;
        rewardedCompletionAd = ad;
        final long showGeneration = rewardedRequestGeneration;
        ad.setAdEventListener(new RewardedAdEventListener() {
            @Override public void onAdShown() {
                handler.post(() -> {
                    if (showGeneration != rewardedRequestGeneration || !isShowingRewardedAd || rewardedAdDismissed) return;
                    logDiagnostic("REWARDED_SHOWN", "generation=" + showGeneration);
                    isShowingRewardedAd = true;
                    if (mRewardedAd == ad) mRewardedAd = null;
                    isRewardLoaded = false;
                    dismissAdLoadingDialog();
                });
            }

            @Override public void onAdFailedToShow(@NonNull AdError error) {
                handler.post(() -> {
                    if (showGeneration != rewardedRequestGeneration || !isShowingRewardedAd || rewardedAdDismissed) return;
                    lastRewardedFailAtMs = System.currentTimeMillis();
                    logDiagnostic("REWARDED_SHOW_FAIL", error.getDescription());
                    clearRewarded(ad);
                    isShowingRewardedAd = false;
                    waitingForRewardedAd = false;
                    dismissAdLoadingDialog();
                    showAdLoadErrorDialog(false);
                    dismissCurrentAdPrompt();
                });
            }

            @Override public void onAdDismissed() {
                Runnable closed = () -> {
                    if (showGeneration == rewardedRequestGeneration && isShowingRewardedAd) finishRewardedAd(ad);
                };
                if (Looper.myLooper() == Looper.getMainLooper()) closed.run();
                else handler.post(closed);
            }

            @Override public void onAdClicked() { logDiagnostic("REWARDED_CLICK", "callback"); }
            @Override public void onAdImpression(@Nullable ImpressionData data) { logImpression("REWARDED", data); }
            @Override public void onRewarded(@NonNull Reward reward) {
                // Record the real reward immediately on the main thread; either callback may arrive first.
                Runnable earned = () -> {
                    if (showGeneration != rewardedRequestGeneration || !isShowingRewardedAd
                            || rewardedCompletionAd != ad || rewardEarnedForCurrentAd) return;
                    logDiagnostic("REWARDED_EARNED", "generation=" + showGeneration);
                    rewardEarnedForCurrentAd = true;
                    if (rewardedAdDismissed) scheduleEarnedRewardDelivery(ad);
                };
                if (Looper.myLooper() == Looper.getMainLooper()) earned.run();
                else handler.post(earned);
            }
        });

        logDiagnostic("REWARDED_SHOW_REQUEST", "generation=" + showGeneration);
        try {
            ad.show(activity);
        } catch (RuntimeException error) {
            lastRewardedFailAtMs = System.currentTimeMillis();
            logDiagnostic("REWARDED_SHOW_FAIL", error.getClass().getSimpleName());
            clearRewarded(ad);
            isShowingRewardedAd = false;
            dismissAdLoadingDialog();
            showAdLoadErrorDialog(false);
            dismissCurrentAdPrompt();
        }
    }

    private void finishRewardedAd(RewardedAd ad) {
        if (rewardedAdDismissed || rewardedCompletionAd != ad) return;
        rewardedAdDismissed = true;
        logDiagnostic("REWARDED_DISMISSED", "callback");
        rewardedClosedAtMs = android.os.SystemClock.uptimeMillis();
        rewardedHostResumedAfterClose = isActivityResumed();
        final long generation = rewardedRequestGeneration;
        // Dismissal alone does not authorize delivery or a touch blocker.
        dismissAdLoadingDialog();
        dismissCurrentAdPrompt();
        if (rewardEarnedForCurrentAd) {
            scheduleEarnedRewardDelivery(ad);
        } else {
            // Some mediation adapters report the reward after dismissal.
            // Keep the listener alive briefly; dismissal alone is not a reward.
            rewardedCompletionRunnable = () -> {
                if (generation != rewardedRequestGeneration || rewardedCompletionAd != ad
                        || !rewardedAdDismissed || rewardEarnedForCurrentAd) return;
                cancelCurrentRewardedFlow();
            };
            handler.postDelayed(rewardedCompletionRunnable, 3_000L);
        }
    }

    private void scheduleEarnedRewardDelivery(RewardedAd ad) {
        if (!rewardedAdDismissed || !rewardEarnedForCurrentAd || rewardedCompletionAd != ad
                || downloadDispatchedForCurrentRequest || rewardedActionDispatched) return;
        if (rewardedCompletionRunnable != null) handler.removeCallbacks(rewardedCompletionRunnable);
        rewardedActionDispatched = true;
        final Activity owner = getActivity();
        final long generation = rewardedRequestGeneration;
        final long deliverNotBefore = rewardedClosedAtMs + 150L;
        final long resumeDeadline = Math.max(deliverNotBefore, android.os.SystemClock.uptimeMillis()) + 3_000L;
        Runnable delivery = new Runnable() {
            @Override public void run() {
                handler.removeCallbacks(this);
                if (instance != YandexAdsHelper.this || generation != rewardedRequestGeneration
                        || rewardedCompletionAd != ad) return;
                if (owner == null || owner != getActivity() || !isActivityValid()
                        || commercialAdsBlocked() || !rewardedAdDismissed || !rewardEarnedForCurrentAd
                        || downloadDispatchedForCurrentRequest || TextUtils.isEmpty(pendingUrlAfterAd)
                        || pendingUrlAfterAd.trim().isEmpty()) {
                    cancelCurrentRewardedFlow();
                    return;
                }
                if (!isActivityResumed()) {
                    // Never block the host while waiting for it to return to the foreground.
                    unblockRewardedHostTouches();
                    if (android.os.SystemClock.uptimeMillis() >= resumeDeadline) {
                        cancelCurrentRewardedFlow();
                    } else {
                        handler.postDelayed(this, 50L);
                    }
                    return;
                }
                rewardedHostResumedAfterClose = true;
                long remaining = deliverNotBefore - android.os.SystemClock.uptimeMillis();
                if (remaining > 0L) {
                    // Both the reward and dismissal are confirmed. Protect only the
                    // existing 150ms delivery delay, not the late-reward/resume waits.
                    blockRewardedHostTouches(owner);
                    handler.postDelayed(this, remaining);
                    return;
                }
                final OnRewardEarnedListener listener = pendingRewardListener;
                final String url = pendingUrlAfterAd;
                downloadDispatchedForCurrentRequest = true;
                pendingRewardListener = null;
                pendingUrlAfterAd = "";
                isShowingRewardedAd = false;
                // Release the touch blocker in this same main-thread callback;
                // no tap can run between cleanup and the authorized action.
                clearRewarded(ad);
                deliverAuthorizedDownload(listener, url);
            }
        };
        rewardedCompletionRunnable = delivery;
        // onResume may re-enter delivery, but deliverNotBefore is always enforced.
        pendingRewardedDelivery = delivery;
        delivery.run();
    }

    private void blockRewardedHostTouches(Activity owner) {
        if (rewardedTouchBlocker != null || owner == null || owner != getActivity()
                || !isActivityResumed() || !rewardedAdDismissed || !rewardEarnedForCurrentAd
                || !rewardedActionDispatched || downloadDispatchedForCurrentRequest) return;
        View decor = owner.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup)) return;
        ViewGroup root = (ViewGroup) decor;
        View blocker = new View(owner);
        blocker.setClickable(true);
        blocker.setOnTouchListener((v, event) -> true);
        blocker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        blocker.setElevation(10000f);
        root.addView(blocker, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rewardedTouchBlocker = blocker;
    }

    private void clearRewardedCompletion() {
        if (rewardedCompletionRunnable != null) {
            handler.removeCallbacks(rewardedCompletionRunnable);
            rewardedCompletionRunnable = null;
        }
        pendingRewardedDelivery = null;
        if (rewardedCompletionAd != null) {
            RewardedAd completedAd = rewardedCompletionAd;
            rewardedCompletionAd = null;
            try { completedAd.setAdEventListener(null); }
            catch (RuntimeException ignored) { }
        }
        rewardedAdDismissed = false;
        rewardedHostResumedAfterClose = false;
        unblockRewardedHostTouches();
    }

    private void unblockRewardedHostTouches() {
        if (rewardedTouchBlocker != null) {
            View blocker = rewardedTouchBlocker;
            rewardedTouchBlocker = null;
            if (blocker.getParent() instanceof ViewGroup) {
                ((ViewGroup) blocker.getParent()).removeView(blocker);
            }
        }
    }

    /** Opens the pending content once after an SDK rewarded-load failure. */
    private void completeRewardedLoadFailure(long requestGeneration) {
        if (requestGeneration != rewardedRequestGeneration || !waitingForRewardedAd
                || downloadDispatchedForCurrentRequest || !isActivityResumed()) return;
        Activity activity = getActivity();
        if (activity == null || !AdsConsentManager.isAccepted(activity)
                || !SubscriptionManager.getInstance().isStatusResolved()
                || SubscriptionManager.getInstance().isProActive()) {
            cancelCurrentRewardedFlow();
            return;
        }
        final OnRewardEarnedListener listener = pendingRewardListener;
        final String url = pendingUrlAfterAd;
        if (url == null || url.trim().isEmpty()) {
            cancelCurrentRewardedFlow();
            return;
        }
        downloadDispatchedForCurrentRequest = true;
        waitingForRewardedAd = false;
        isRewardedLoading = false;
        isRewardLoaded = false;
        mRewardedAd = null;
        cancelRewardedWaitTimeout();
        cancelDelayedErrorDialog();
        dismissAdLoadingDialog();
        dismissCurrentAdPrompt();
        pendingRewardListener = null;
        pendingUrlAfterAd = "";
        logDiagnostic("REWARDED_LOAD_FAILURE_DOWNLOAD", "SDK load failure; opening requested content once");
        deliverAuthorizedDownload(listener, url);
    }

    // Blocking ads is never a reward. Only the independently verified VIP entitlement
    // can bypass the ad, and only for the currently requested content.
    private void handleBlockedRewardedRequest() {
        OnRewardEarnedListener listener = pendingRewardListener;
        String url = pendingUrlAfterAd;
        boolean vip = SubscriptionManager.getInstance().isProActive();
        dismissAdDialog();
        destroyRewarded();
        if (vip && SubscriptionManager.getInstance().isStatusResolved() && isActivityResumed()) {
            deliverAuthorizedDownload(listener, url);
        }
    }

    private void deliverAuthorizedDownload(OnRewardEarnedListener listener, String url) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            if (listener != null) listener.onRewardEarned(url);
            else openDownloadUrl(url);
        } catch (RuntimeException error) {
            android.util.Log.e("YandexAds", "Rewarded action failed", error);
        }
    }

    private void clearRewarded(RewardedAd ad) {
        if (ad != null && ad != rewardedCompletionAd) ad.setAdEventListener(null);
        clearRewardedCompletion();
        if (mRewardedAd == ad) mRewardedAd = null;
        isRewardLoaded = false;
        isRewardedLoading = false;
        rewardEarnedForCurrentAd = false;
        rewardedActionDispatched = false;
    }

    public boolean isRewardedReady() { return !commercialAdsBlocked() && isRewardLoaded && mRewardedAd != null; }

    public void destroyInterstitial() {
        interstitialRequestGeneration++;
        if (mInterstitialAd != null) mInterstitialAd.setAdEventListener(null);
        mInterstitialAd = null;
        isInterstitialLoaded = false;
        isInterstitialLoading = false;
        reloadInterstitialOnResume = false;
        interstitialAdLoader = null;
    }

    public void destroyRewarded() {
        clearRewardedCompletion();
        cancelWatchCooldown();
        cancelDelayedErrorDialog();
        cancelRewardedWaitTimeout();
        boolean wasLoading = isRewardedLoading;
        rewardedRequestGeneration++;
        isRewardedLoading = false;
        if (wasLoading) cancelRewardedLoaderIfSupported();
        if (mRewardedAd != null) mRewardedAd.setAdEventListener(null);
        mRewardedAd = null; isRewardLoaded = false;
        rewardedAdLoader = null;
        pendingRewardListener = null;
        waitingForRewardedAd = false;
        isShowingRewardedAd = false;
        rewardEarnedForCurrentAd = false;
        rewardedActionDispatched = false;
        dismissAdLoadingDialog();
        isDialogLoading = false;
        isDialogTimedOut = false;
    }

    // Register the original banner slot even if SDK/subscription initialization is pending.
    // The registered slot is retained during a temporary pause, but not across host changes.
    public void loadBannerAd(FrameLayout container, ImageView placeholder) {
        if (container == null || !isActivityValid()) return;
        if (bannerContainer != container) {
            destroyBanner();
            bannerContainer = container;
            bannerPlaceholder = placeholder;
        }
        resumeBanner();
    }

    private void resumeBanner() {
        if (bannerContainer == null || !isActivityResumed()) return;
        Activity activity = getActivity();
        if (activity == null || SubscriptionManager.getInstance().isProActive()
                || !AdsConsentManager.isAccepted(activity)) {
            suspendBanner();
            return;
        }
        if (!SubscriptionManager.getInstance().isStatusResolved()
                || !isSdkInitialized) {
            // Do not request ads until subscription and consent checks and SDK init complete.
            initialize(this::resumeBanner);
            return;
        }
        if (commercialAdsBlocked()) {
            suspendBanner();
            return;
        }
        bannerContainer.setVisibility(View.VISIBLE);
        if (mBannerAdView != null) {
            updateBannerVisibility();
            scheduleBannerRetry();
            return;
        }
        final FrameLayout ownerContainer = bannerContainer;
        final BannerAdView adView = new BannerAdView(activity);
        mBannerAdView = adView;
        bannerHasAd = false;
        bannerLoading = false;
        // Preserve the existing 350x50dp slot and inline ad format.
        adView.setAdSize(BannerAdSize.inline(activity, 350, 50));
        adView.setVisibility(View.INVISIBLE);
        adView.setBannerAdEventListener(new BannerAdEventListener() {
            @Override public void onAdLoaded() {
                if (!isCurrentBanner(activity, ownerContainer, adView)) return;
                if (commercialAdsBlocked()) { suspendBanner(); return; }
                bannerLoading = false;
                bannerHasAd = true;
                bannerRetryCount = 0;
                bannerRetryAtMs = 0L;
                cancelBannerRetry();
                if (isActivityResumed()) updateBannerVisibility();
                logDiagnostic("BANNER_LOADED", "callback (initial or SDK refresh)");
            }
            @Override public void onAdFailedToLoad(@NonNull AdRequestError error) {
                if (!isCurrentBanner(activity, ownerContainer, adView)) return;
                if (commercialAdsBlocked()) { suspendBanner(); return; }
                bannerLoading = false;
                logLoadError("BANNER_LOAD", error);
                // SDK 8.7 can keep displaying the previous creative after a refresh fails.
                // Do not cover a previously loaded ad or force another refresh.
                if (bannerHasAd) return;
                if (isActivityResumed()) updateBannerVisibility();
                if (bannerRetryAtMs == 0L && bannerRetryCount < MAX_BANNER_RETRIES) {
                    long delay = bannerRetryCount == 0 ? 60_000L : 120_000L;
                    bannerRetryAtMs = android.os.SystemClock.elapsedRealtime() + delay;
                }
                scheduleBannerRetry();
            }
            @Override public void onAdClicked() { logDiagnostic("BANNER_CLICK", "callback"); }
            @Override public void onImpression(@Nullable ImpressionData data) {
                if (isCurrentBanner(activity, ownerContainer, adView)) {
                    logImpression("BANNER", data);
                }
            }
        });
        ownerContainer.addView(adView);
        updateBannerVisibility();
        requestBannerAd();
    }

    private boolean isCurrentBanner(Activity owner, FrameLayout container, BannerAdView adView) {
        return owner == getActivity() && isActivityValid()
                && container == bannerContainer && adView == mBannerAdView;
    }

    private void updateBannerVisibility() {
        if (bannerContainer == null || mBannerAdView == null) return;
        if (bannerHasAd) {
            if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.GONE);
            mBannerAdView.setVisibility(View.VISIBLE);
        } else {
            mBannerAdView.setVisibility(View.INVISIBLE);
            if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.VISIBLE);
        }
    }

    private void requestBannerAd() {
        if (!isActivityResumed() || commercialAdsBlocked() || !isSdkInitialized
                || mBannerAdView == null || bannerHasAd || bannerLoading) return;
        bannerLoading = true;
        logDiagnostic("BANNER_REQUEST", "retry=" + bannerRetryCount);
        try {
            mBannerAdView.loadAd(new AdRequest.Builder(BANNER_AD_UNIT_ID).build());
        } catch (RuntimeException error) {
            bannerLoading = false;
            logDiagnostic("BANNER_LOAD", error.getClass().getSimpleName());
            // Keep the placeholder. Do not loop on an unexpected SDK exception.
        }
    }

    private void scheduleBannerRetry() {
        if (bannerRetryRunnable != null || bannerRetryAtMs == 0L
                || bannerRetryCount >= MAX_BANNER_RETRIES || bannerHasAd || bannerLoading
                || !isActivityResumed() || commercialAdsBlocked() || mBannerAdView == null) return;
        final Activity owner = getActivity();
        final FrameLayout container = bannerContainer;
        final BannerAdView adView = mBannerAdView;
        bannerRetryRunnable = new Runnable() {
            @Override public void run() {
                if (bannerRetryRunnable != this) return;
                bannerRetryRunnable = null;
                if (!isCurrentBanner(owner, container, adView) || !isActivityResumed()
                        || commercialAdsBlocked() || bannerHasAd || bannerLoading) return;
                bannerRetryAtMs = 0L;
                bannerRetryCount++;
                requestBannerAd();
            }
        };
        long remaining = Math.max(0L, bannerRetryAtMs - android.os.SystemClock.elapsedRealtime());
        handler.postDelayed(bannerRetryRunnable, remaining);
    }

    // On consent withdrawal, destroy the SDK view and keep only the local slot reference.
    private void suspendBanner() {
        cancelBannerRetry();
        bannerRetryAtMs = 0L;
        bannerRetryCount = 0;
        bannerHasAd = false;
        bannerLoading = false;
        final BannerAdView oldView = mBannerAdView;
        mBannerAdView = null; // Invalidate stale callbacks before destroying the view.
        if (bannerContainer != null) bannerContainer.setVisibility(View.GONE);
        if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.GONE);
        if (oldView != null) {
            oldView.setBannerAdEventListener(null);
            if (bannerContainer != null) bannerContainer.removeView(oldView);
            oldView.destroy();
        }
    }

    public void destroyBanner() {
        suspendBanner();
        bannerContainer = null;
        bannerPlaceholder = null;
    }

    public void destroyBannerForOwner(Activity owner) {
        if (owner == getActivity()) destroyBanner();
    }

    // ============================================================
    // دوال بناء النوافذ الزجاجية الديناميكية (بدون تعديل التصميم)
    // ============================================================
    
    private Dialog createBaseGlassDialog(Activity activity, String title, String description) {
        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.75f);
        }

        View baseView = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null);
        dialog.setContentView(baseView);

        FrameLayout blurCenterWindow = baseView.findViewById(R.id.blurCenterWindow);

        MovingBorderView centerMovingBorder = baseView.findViewById(R.id.centerMovingBorder);
        if (centerMovingBorder != null) {
            centerMovingBorder.setCornerRadius(14f);
            centerMovingBorder.setGlowColor("#00FFFF"); 
            centerMovingBorder.setContinuousMode(true); 
        }

        TextView tvTitle = baseView.findViewById(R.id.tvDialogTitle);
        TextView tvDesc = baseView.findViewById(R.id.tvDialogDescription);

        if (title != null && !title.isEmpty()) {
            if (tvTitle != null) {
                tvTitle.setVisibility(View.VISIBLE);
                tvTitle.setText(title);
            }
        } else {
            if (tvTitle != null) tvTitle.setVisibility(View.GONE);
        }

        if (description != null && !description.isEmpty()) {
            if (tvDesc != null) {
                tvDesc.setVisibility(View.VISIBLE);
                tvDesc.setText(description);
            }
        } else {
            if (tvDesc != null) tvDesc.setVisibility(View.GONE);
        }

        return dialog;
    }

    // ============================================================
    // 4. نافذة طلب الإعلان
    // ============================================================

    public void showAdDialog(final String url, final OnRewardEarnedListener rewardListener) {
        Activity activity = getActivity();
        if (SubscriptionManager.getInstance().isProActive()) {
            if (rewardListener != null) rewardListener.onRewardEarned(url == null ? "" : url);
            else openDownloadUrl(url);
            return;
        }
        if (activity == null || !isActivityResumed()) return;
        if (!AdsConsentManager.isAccepted(activity)) {
            showAdsPrivacyRequiredDialog(url, rewardListener);
            return;
        }
        if (isShowingAdDialog || isShowingRewardedAd || isDialogLoading) return;

        downloadDispatchedForCurrentRequest = false;
        rewardedRequestGeneration++;
        isShowingAdDialog = true;
        pendingUrlAfterAd = url;
        this.pendingRewardListener = rewardListener;
        
        final Dialog adDialog = createBaseGlassDialog(activity, null, 
            tr("للتحميل يجب عليك مشاهدة إعلان قصير.هل تريد الاستمرار والتحميل؟",
               "To download, you must watch a short ad.Do you want to continue and download?"));

        currentAdDialog = adDialog;
        adDialog.setCancelable(false);

        LinearLayout dynamicContainer = adDialog.findViewById(R.id.dialogDynamicContainer);

        // زر المشاهدة، مع احترام مهلة التبريد بعد فشل الإعلان.
        View watchBtnView = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, dynamicContainer, false);
        final TextView tvWatch = watchBtnView.findViewById(R.id.tvButtonText);
        tvWatch.setText(tr("مـشـاهـدة", "Watch Ad"));
        watchBtnView.setEnabled(true);
        watchBtnView.setClickable(true);
        watchBtnView.setAlpha(1.0f);
        dynamicContainer.addView(watchBtnView);

        // زر الإلغاء
        View cancelBtnView = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, dynamicContainer, false);
        TextView tvCancel = cancelBtnView.findViewById(R.id.tvButtonText);
        tvCancel.setText(tr("إلـغـاء", "Cancel"));
        dynamicContainer.addView(cancelBtnView);

        View.OnTouchListener buttonTouchListener = createButtonTouchListener();

        watchBtnView.setOnTouchListener(buttonTouchListener);
        cancelBtnView.setOnTouchListener(buttonTouchListener);

        cancelBtnView.setOnClickListener(v -> {
            // Cancel invalidates the in-flight SDK callback too, so a late
            // NoAdsAvailable result cannot open the URL after user cancellation.
            cancelCurrentRewardedFlow();
        });

        watchBtnView.setOnClickListener(v -> {
            if (getWatchCooldownRemainingMs() > 0L) {
                startWatchCooldown(adDialog, watchBtnView, tvWatch);
                return;
            }
            cancelWatchCooldown();
            tvWatch.setText(tr("مـشـاهـدة", "Watch Ad"));
            watchBtnView.setEnabled(true);
            watchBtnView.setClickable(true);
            watchBtnView.setAlpha(1.0f);
            showRewardedAd(rewardListener);
        });

        adDialog.setOnDismissListener(dialog -> cancelWatchCooldown());

        safeShowDialog(adDialog);
        if (getWatchCooldownRemainingMs() > 0L) {
            startWatchCooldown(adDialog, watchBtnView, tvWatch);
        }
    }

    private void showAdsPrivacyRequiredDialog(String url, OnRewardEarnedListener rewardListener) {
        Activity activity = getActivity();
        if (activity == null || !isActivityValid()) return;
        Dialog dialog = createBaseGlassDialog(activity, null, tr(
                "إعلانات المكافأة غير متاحة بسبب اختيارك لخصوصية الإعلانات. يمكنك مراجعة اختيارك أو استخدام خيارات VIP.",
                "Rewarded ads are unavailable because of your advertising privacy choice. You can review your choice or use VIP options."));
        dialog.setCancelable(true);
        LinearLayout content = dialog.findViewById(R.id.dialogDynamicContainer);
        if (content == null) return;
        addPrivacyActionButton(activity, content, tr("مراجعة خيارات الخصوصية", "Review privacy choices"), () -> {
            safeDismissDialog(dialog);
            AdsConsentManager.showDialog(activity, currentLang, () -> {
                if (AdsConsentManager.isAccepted(activity)) showAdDialog(url, rewardListener);
            });
        });
        addPrivacyActionButton(activity, content, tr("خيارات VIP", "VIP options"), () -> {
            safeDismissDialog(dialog);
            SubscriptionDialogHelper.show(activity, currentLang);
        });
        addPrivacyActionButton(activity, content, tr("إغلاق", "Close"), () -> safeDismissDialog(dialog));
        safeShowDialog(dialog);
    }

    private void addPrivacyActionButton(Activity activity, LinearLayout content, String label, Runnable action) {
        View button = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, content, false);
        TextView text = button.findViewById(R.id.tvButtonText);
        if (text != null) { text.setText(label); text.setSingleLine(false); }
        button.setOnClickListener(v -> action.run());
        content.addView(button, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private View.OnTouchListener createButtonTouchListener() {
        return (v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(100).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
                    break;
            }
            return false;
        };
    }

    private long getWatchCooldownRemainingMs() {
        if (lastRewardedFailAtMs <= 0L) return 0L;
        return Math.max(0L, 5_000L - (System.currentTimeMillis() - lastRewardedFailAtMs));
    }

    private void startWatchCooldown(Dialog adDialog, View watchBtnView, TextView tvWatch) {
        cancelWatchCooldown();
        long remainingMs = getWatchCooldownRemainingMs();
        if (remainingMs <= 0L) {
            tvWatch.setText(tr("مـشـاهـدة", "Watch Ad"));
            watchBtnView.setEnabled(true);
            watchBtnView.setClickable(true);
            watchBtnView.setAlpha(1.0f);
            return;
        }
        watchBtnView.setEnabled(false);
        watchBtnView.setClickable(false);
        watchBtnView.setAlpha(0.55f);
        watchCooldownRunnable = new Runnable() {
            @Override public void run() {
                if (adDialog == null || !adDialog.isShowing()) {
                    watchCooldownRunnable = null;
                    return;
                }
                long leftMs = getWatchCooldownRemainingMs();
                if (leftMs <= 0L) {
                    tvWatch.setText(tr("مـشـاهـدة", "Watch Ad"));
                    watchBtnView.setEnabled(true);
                    watchBtnView.setClickable(true);
                    watchBtnView.setAlpha(1.0f);
                    watchCooldownRunnable = null;
                    return;
                }
                long secondsLeft = (leftMs + 999L) / 1_000L;
                tvWatch.setText("en".equals(currentLang)
                        ? "Watch Ad (" + secondsLeft + "s)"
                        : "انتظر " + secondsLeft + " ثوانٍ...");
                handler.postDelayed(this, Math.min(1_000L, leftMs));
            }
        };
        watchCooldownRunnable.run();
    }

    private void cancelWatchCooldown() {
        if (watchCooldownRunnable != null) {
            handler.removeCallbacks(watchCooldownRunnable);
            watchCooldownRunnable = null;
        }
    }

    // ============================================================
    // 5. نافذة انتظار الإعلان المكافئ
    // ============================================================
    private boolean showAdLoadingDialog() {
        if (commercialAdsBlocked()) return false;
        Activity activity = getActivity();
        if (activity == null || !isActivityResumed()) return false;
        if (adLoadingDialog != null && adLoadingDialog.isShowing()) return true;

        adLoadingDialog = createBaseGlassDialog(activity, null,
                tr("جاري تـحـميل الإعـــلان...", "Loading ad..."));
        adLoadingDialog.setCancelable(false);
        adLoadingDialog.setCanceledOnTouchOutside(false);

        LinearLayout dynamicContainer = adLoadingDialog.findViewById(R.id.dialogDynamicContainer);
        if (dynamicContainer == null) {
            android.util.Log.e("YandexAds", "Rewarded loading dialog is missing dialogDynamicContainer; request was not started");
            safeDismissDialog(adLoadingDialog);
            adLoadingDialog = null;
            isDialogLoading = false;
            return false;
        }
        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleLarge);
        LinearLayout.LayoutParams pbParams = new LinearLayout.LayoutParams((int) (50 * density), (int) (50 * density));
        pbParams.topMargin = (int) (10 * density);
        progressBar.setLayoutParams(pbParams);
        progressBar.setIndeterminate(true);
        if (progressBar.getIndeterminateDrawable() != null) {
            progressBar.getIndeterminateDrawable().setColorFilter(Color.parseColor("#00FFFF"), android.graphics.PorterDuff.Mode.SRC_IN);
        }
        dynamicContainer.addView(progressBar);

        safeShowDialog(adLoadingDialog);
        isDialogTimedOut = false;
        isDialogLoading = adLoadingDialog.isShowing();
        if (isDialogLoading) loadingDialogShownAtMs = System.currentTimeMillis();
        return isDialogLoading;
    }

    private void scheduleRewardedLoadError(long requestGeneration) {
        long elapsed = Math.max(0L, System.currentTimeMillis() - loadingDialogShownAtMs);
        long delayMs = elapsed < 1_200L ? 1_200L - elapsed : 0L;
        cancelDelayedErrorDialog();
        Runnable showError = () -> {
            delayedErrorDialogRunnable = null;
            if (!waitingForRewardedAd
                    || requestGeneration != rewardedRequestGeneration
                    || !isActivityValid()
                    || commercialAdsBlocked()) return;
            waitingForRewardedAd = false;
            dismissAdLoadingDialog();
            showAdLoadErrorDialog(false);
        };
        if (delayMs > 0L) {
            delayedErrorDialogRunnable = showError;
            handler.postDelayed(showError, delayMs);
        } else {
            showError.run();
        }
    }

    private void cancelDelayedErrorDialog() {
        if (delayedErrorDialogRunnable != null) {
            handler.removeCallbacks(delayedErrorDialogRunnable);
            delayedErrorDialogRunnable = null;
        }
    }

    /** Best-effort support for SDK builds exposing cancellation on the loader. */
    private void cancelRewardedLoaderIfSupported() {
        RewardedAdLoader loader = rewardedAdLoader;
        if (loader == null) return;
        try {
            java.lang.reflect.Method cancelMethod = loader.getClass().getMethod("cancelLoading");
            cancelMethod.invoke(loader);
        } catch (NoSuchMethodException ignored) {
            // The callback-based native loader in some Yandex SDK versions has no cancel API.
        } catch (Exception error) {
            android.util.Log.w("YandexAds", "Could not cancel rewarded loading", error);
        }
    }

    private void scheduleRewardedWaitTimeout() {
        if (commercialAdsBlocked()) return;
        cancelRewardedWaitTimeout();
        rewardedLoadTimeoutRunnable = () -> {
            if (!waitingForRewardedAd || !isDialogLoading) return;
            lastRewardedFailAtMs = System.currentTimeMillis();
            isDialogTimedOut = true;
            logDiagnostic("REWARDED_TIMEOUT", "30-second load wait expired; no download fallback");
            waitingForRewardedAd = false;
            // The callback API has no cancellation handle. Invalidate this request so any
            // response arriving later is discarded and can never be shown or cached.
            rewardedRequestGeneration++;
            isRewardedLoading = false;
            isRewardLoaded = false;
            mRewardedAd = null;
            cancelRewardedLoaderIfSupported();
            dismissAdLoadingDialog();
            showAdLoadErrorDialog(true);
        };
        handler.postDelayed(rewardedLoadTimeoutRunnable, 30_000L);
    }

    private void cancelRewardedWaitTimeout() {
        if (rewardedLoadTimeoutRunnable != null) {
            handler.removeCallbacks(rewardedLoadTimeoutRunnable);
            rewardedLoadTimeoutRunnable = null;
        }
    }

    private void dismissAdLoadingDialog() {
        cancelRewardedWaitTimeout();
        if (adLoadingDialog != null) {
            safeDismissDialog(adLoadingDialog);
            adLoadingDialog = null;
        }
        isDialogLoading = false;
    }

    // ============================================================
    // 6. نافذة خطأ تحميل الإعلان
    // ============================================================
    private void showAdLoadErrorDialog(boolean timedOut) {
        if (commercialAdsBlocked()) return;
        Activity activity = getActivity();
        if (activity == null || !isActivityResumed()) return;
        isDialogLoading = false;
        if (adErrorDialog != null && adErrorDialog.isShowing()) return;

        final String messageAr = timedOut
                ? "الإنترنت الخاص بك ضعيف جداً، فشل تحميل الإعلان."
                : "لا يتوفر إعلان حالياً، حاول مرة أخرى.";
        final String messageEn = timedOut
                ? "Your internet connection is very weak. The ad failed to load."
                : "No ad is available right now. Please try again.";
        final Dialog errorDialog = createBaseGlassDialog(activity, null, tr(messageAr, messageEn));
        adErrorDialog = errorDialog;
        errorDialog.setCancelable(false);
        errorDialog.setCanceledOnTouchOutside(false);

        LinearLayout dynamicContainer = errorDialog.findViewById(R.id.dialogDynamicContainer);
        if (dynamicContainer == null) {
            cleanupAfterErrorDialog(errorDialog);
            return;
        }

        View okBtnView = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, dynamicContainer, false);
        TextView tvOk = okBtnView.findViewById(R.id.tvButtonText);
        tvOk.setText(tr("موافق", "OK"));
        LinearLayout.LayoutParams okParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        okParams.bottomMargin = (int) (8 * density);
        okBtnView.setLayoutParams(okParams);
        okBtnView.setOnTouchListener(createButtonTouchListener());
        dynamicContainer.addView(okBtnView);

        okBtnView.setOnClickListener(v -> cleanupAfterErrorDialog(errorDialog));

        View vipBtnView = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, dynamicContainer, false);
        TextView tvVip = vipBtnView.findViewById(R.id.tvButtonText);
        tvVip.setText(tr("إزالة الإعلانات والتحميل فوراً 👑", "Remove Ads & Download Now 👑"));
        tvVip.setTextColor(Color.parseColor("#FFD700"));
        tvVip.setTextSize(13f);
        tvVip.setSingleLine(true);
        tvVip.setEllipsize(TextUtils.TruncateAt.END);
        View vipButtonCapsule = vipBtnView.findViewById(R.id.blurButtonContainer);
        if (vipButtonCapsule != null) {
            ViewGroup.LayoutParams capsuleParams = vipButtonCapsule.getLayoutParams();
            capsuleParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
            vipButtonCapsule.setLayoutParams(capsuleParams);
        }
        vipBtnView.setOnTouchListener(createButtonTouchListener());
        dynamicContainer.addView(vipBtnView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        vipBtnView.setOnClickListener(v -> {
            cleanupAfterErrorDialog(errorDialog);
            if (isActivityValid()) SubscriptionDialogHelper.show(activity, currentLang);
        });

        safeShowDialog(errorDialog);
    }

    private void cleanupAfterErrorDialog(Dialog errorDialog) {
        clearRewardedCompletion();
        if (errorDialog != null) safeDismissDialog(errorDialog);
        if (currentAdDialog != null) safeDismissDialog(currentAdDialog);
        dismissAdLoadingDialog();
        cancelWatchCooldown();
        cancelDelayedErrorDialog();
        cancelRewardedWaitTimeout();
        boolean wasLoading = isRewardedLoading;
        rewardedRequestGeneration++;
        isRewardedLoading = false;
        if (wasLoading) cancelRewardedLoaderIfSupported();
        isRewardLoaded = false;
        mRewardedAd = null;
        adErrorDialog = null;
        currentAdDialog = null;
        isShowingAdDialog = false;
        isShowingRewardedAd = false;
        waitingForRewardedAd = false;
        pendingUrlAfterAd = "";
        pendingRewardListener = null;
        isDialogTimedOut = false;
        isDialogLoading = false;
    }

    // Retained as no-op compatibility methods for existing Activity call sites.
    // Rewarded-ad completion and URL dispatch are governed by onAdDismissed().
    public void markRewardedExternalLaunchStarted() { }
    public void onRewardedInternalActionStarted() { }
    public void onRewardedExternalLaunchFailed() { }

    private void registerRewardedTransitionCallbacks(Application application) {
        this.application = application;
        rewardedTransitionLifecycleCallbacks = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity activity, android.os.Bundle state) { }
            @Override public void onActivityStarted(Activity activity) { }
            @Override public void onActivityResumed(Activity activity) {
                if (activity == getActivity()) onResume();
            }
            @Override public void onActivityPaused(Activity activity) {
                if (activity != getActivity()) return;
                pendingInitTasks.clear();
                initGeneration++;
                isSubscriptionGatePending = false;
                if (!isShowingRewardedAd || (rewardedAdDismissed && rewardedHostResumedAfterClose)) {
                    cancelCurrentRewardedFlow();
                }
                invalidateInterstitialLoad();
                cancelBannerRetry();
            }
            @Override public void onActivityStopped(Activity activity) { }
            @Override public void onActivitySaveInstanceState(Activity activity, android.os.Bundle state) { }
            @Override public void onActivityDestroyed(Activity activity) {
                if (activity == getActivity()) {
                    handler.post(() -> {
                        if (activity != getActivity()) return;
                        cancelHostBoundWork();
                        activityRef = new WeakReference<>(null);
                    });
                }
            }
        };
        application.registerActivityLifecycleCallbacks(rewardedTransitionLifecycleCallbacks);
    }

    public void openDownloadUrl(String url) {
        // Opening a user-requested download URL remains valid for Pro users; no ad is involved.
        Activity activity = getActivity();
        if (activity == null || !isActivityResumed() || url == null || url.trim().isEmpty()) {
            onRewardedExternalLaunchFailed();
            return;
        }
        markRewardedExternalLaunchStarted();
        try {
            CustomTabsIntent.Builder builder = new CustomTabsIntent.Builder();
            builder.setToolbarColor(Color.parseColor("#012638"));
            builder.setSecondaryToolbarColor(Color.parseColor("#03330C"));
            builder.setStartAnimations(activity, android.R.anim.fade_in, android.R.anim.fade_out);
            builder.setExitAnimations(activity, android.R.anim.fade_in, android.R.anim.fade_out);
            CustomTabsIntent customTabsIntent = builder.build();
            customTabsIntent.launchUrl(activity, Uri.parse(url));
        } catch (Exception e) {
            try {
                Intent downloadIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                activity.startActivity(downloadIntent);
            } catch (Exception ex) {
                onRewardedExternalLaunchFailed();
                Toast.makeText(activity, tr("خطأ في فتح رابط التحميل", "Error opening download link"), Toast.LENGTH_SHORT).show();
            }
        }
    }

    public boolean isShowingAdDialog() {
        return isShowingAdDialog;
    }

    public void dismissAdDialog() {
        boolean wasCompletingReward = rewardedCompletionAd != null;
        clearRewardedCompletion();
        if (wasCompletingReward) isShowingRewardedAd = false;
        cancelWatchCooldown();
        cancelDelayedErrorDialog();
        boolean wasLoading = isRewardedLoading;
        if (wasLoading) {
            rewardedRequestGeneration++;
            isRewardedLoading = false;
            cancelRewardedLoaderIfSupported();
        }
        dismissCurrentAdPrompt();
        waitingForRewardedAd = false;
        rewardEarnedForCurrentAd = false;
        rewardedActionDispatched = false;
        dismissAdLoadingDialog();
        if (adErrorDialog != null) safeDismissDialog(adErrorDialog);
        adErrorDialog = null;
        pendingUrlAfterAd = "";
        pendingRewardListener = null;
        pendingRewardedDelivery = null;
        isDialogTimedOut = false;
    }

    // ============================================================
    // 8. التنظيف والموت
    // ============================================================
    public void onResume() {
        if (!isActivityResumed()) return;
        if (rewardedAdDismissed) rewardedHostResumedAfterClose = true;
        if (pendingRewardedDelivery != null) {
            Runnable delivery = pendingRewardedDelivery;
            delivery.run();
        }
        executePendingTasks();
        if (reloadInterstitialOnResume && !commercialAdsBlocked()) loadInterstitialAdSilent();
        resumeBanner();
    }

    private void invalidateInterstitialLoad() {
        if (!isInterstitialLoading) return;
        interstitialRequestGeneration++;
        isInterstitialLoading = false;
        reloadInterstitialOnResume = true;
    }

    private void cancelBannerRetry() {
        if (bannerRetryRunnable != null) {
            handler.removeCallbacks(bannerRetryRunnable);
            bannerRetryRunnable = null;
        }
    }

    private void cancelCurrentRewardedFlow() {
        clearRewardedCompletion();
        cancelWatchCooldown();
        cancelDelayedErrorDialog();
        cancelRewardedWaitTimeout();
        boolean wasLoading = isRewardedLoading;
        rewardedRequestGeneration++;
        isRewardedLoading = false;
        if (wasLoading) cancelRewardedLoaderIfSupported();
        if (mRewardedAd != null) mRewardedAd.setAdEventListener(null);
        mRewardedAd = null;
        isRewardLoaded = false;
        pendingRewardListener = null;
        pendingUrlAfterAd = "";
        waitingForRewardedAd = false;
        isShowingRewardedAd = false;
        rewardEarnedForCurrentAd = false;
        isShowingAdDialog = false;
        dismissCurrentAdPrompt();
        dismissAdLoadingDialog();
        if (adErrorDialog != null) safeDismissDialog(adErrorDialog);
        adErrorDialog = null;
        pendingRewardedDelivery = null;
        logDiagnostic("REWARDED", "request invalidated on pause or screen change");
    }

    private void cancelHostBoundWork() {
        pendingInitTasks.clear();
        pendingRewardedDelivery = null;
        initGeneration++;
        isSubscriptionGatePending = false;
        cancelCurrentRewardedFlow();
        invalidateInterstitialLoad();
        cancelBannerRetry();
        destroyBanner();
    }
    public void onDestroy() {
        Activity activity = getActivity();
        dismissAdDialog();
    }

    private void destroyAll() {
        destroyBanner();
        destroyInterstitial();
        destroyRewarded();
        isDialogLoading = false;
        isDialogTimedOut = false;
        handler.removeCallbacksAndMessages(null);
        dismissAdDialog();
        SubscriptionManager.getInstance().removeStatusListener(subscriptionListener);
        if (application != null && rewardedTransitionLifecycleCallbacks != null) {
            application.unregisterActivityLifecycleCallbacks(rewardedTransitionLifecycleCallbacks);
            rewardedTransitionLifecycleCallbacks = null;
        }
        isSdkInitialized = false;
        isInitializing = false;
        isSubscriptionGatePending = false;
        pendingInitTasks.clear();
        pendingRewardedDelivery = null;
    }

    // ============================================================
    // 9. حماية الانهيارات
    // ============================================================
    private boolean isActivityValid() {
        Activity activity = getActivity();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void safeShowDialog(Dialog dialog) {
        try {
            if (isActivityResumed() && dialog != null && !dialog.isShowing()) {
                dialog.show();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void safeDismissDialog(Dialog dialog) {
        try {
            if (isActivityValid() && dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
