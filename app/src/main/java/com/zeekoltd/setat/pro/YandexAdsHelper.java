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
            if (instance.pendingAgeDownload != null && previous != null
                    && previous.isChangingConfigurations() && previous.getClass() == activity.getClass()) {
                instance.pendingAgeDownload.owner = new WeakReference<>(activity);
            }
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
    private final SubscriptionManager.StatusListener subscriptionListener = active -> {
        if (active) {
            dismissAdDialog();
            destroyBanner();
            destroyInterstitial();
            destroyRewarded();
        } else if (SubscriptionManager.getInstance().isStatusResolved()
                && !isSdkInitialized && !isInitializing && !isSubscriptionGatePending) {
            initializeSdkAfterSubscriptionCheck();
        }
    };
    private final Runnable ageListener = () -> {
        AgeProtectionManager.State ageState = AgeProtectionManager.getState();
        // CHECKING blocks new requests, but is not a restrictive result. Keep a
        // running ad and the user's queued action until Play returns fresh data.
        if (ageState == AgeProtectionManager.State.CHECKING) return;
        if (ageState == AgeProtectionManager.State.TEEN || ageState == AgeProtectionManager.State.MINOR
                || ageState == AgeProtectionManager.State.AGE_NOT_SHARED
                || ageState == AgeProtectionManager.State.APPROVAL_RESTRICTED
                || ageState == AgeProtectionManager.State.LOCAL_SCREEN_CANCELLED) cancelPendingAgeDownload();
        else resumePendingAgeDownloadIfReady();
        if (ageState == AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED && this.pendingAgeDownload != null
                && this.pendingAgeOwnerResumed && isActivityValid()) {
            AgeProtectionManager.showRestriction(getActivity());
        }
        if (!AgeProtectionManager.allowsAds()) {
            dismissAdDialog();
            destroyBanner();
            destroyInterstitial();
            destroyRewarded();
        } else if (!SubscriptionManager.getInstance().isProActive() && isActivityValid()) {
            Activity owner = getActivity();
            if (owner instanceof MainActivity) {
                loadInterstitialAdSilent();
            } else if (owner instanceof OrgPianoActivity) {
                // Recover the existing banner slot when the age check resolves after a temporary failure.
                initialize(() -> {
                    if (instance != this || getActivity() != owner || !isActivityValid()
                            || commercialAdsBlocked() || this.mBannerAdView != null) return;
                    FrameLayout container = owner.findViewById(R.id.adBannerContainer);
                    if (container != null && container.getChildCount() > 0
                            && container.getChildAt(0) instanceof ImageView) {
                        loadBannerAd(container, (ImageView) container.getChildAt(0));
                    }
                });
            }
        }
    };
    private static boolean commercialAdsBlocked() {
        return SubscriptionManager.getInstance().isProActive() || !AgeProtectionManager.allowsAds();
    }
    private String currentLang = "ar";

    private InterstitialAdLoader interstitialAdLoader;
    private InterstitialAd mInterstitialAd;
    private boolean isInterstitialLoaded;
    private boolean isInterstitialLoading;
    private RewardedAdLoader rewardedAdLoader;
    private RewardedAd mRewardedAd;
    private boolean isRewardLoaded;
    private boolean isRewardedLoading;
    private boolean waitingForRewardedAd;
    private boolean isShowingRewardedAd;
    private long rewardedRequestGeneration;
    private boolean rewardedActionDispatched;
    private boolean rewardEarnedForCurrentAd;
    private String pendingUrlAfterAd = "";
    private boolean isShowingAdDialog;
    private static final class PendingAgeDownload {
        final String url;
        final OnRewardEarnedListener listener;
        final AgeDeferredActionGate gate = new AgeDeferredActionGate();
        WeakReference<Activity> owner;
        final boolean rewardAlreadyEarned;
        boolean dispatchScheduled;
        boolean dispatched;
        PendingAgeDownload(String url, OnRewardEarnedListener listener, Activity owner,
                           boolean rewardAlreadyEarned) {
            this.url = url;
            this.listener = listener;
            this.owner = new WeakReference<>(owner);
            this.rewardAlreadyEarned = rewardAlreadyEarned;
        }
    }
    private PendingAgeDownload pendingAgeDownload;
    private boolean pendingAgeOwnerResumed;
    private Dialog currentAdDialog;
    private Dialog adErrorDialog;
    private OnRewardEarnedListener pendingRewardListener;
    private BannerAdView mBannerAdView;
    private FrameLayout bannerContainer;
    private Runnable bannerRetryRunnable;
    private int bannerRetryCount;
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
        AgeProtectionManager.addListener(ageListener);
    }

    private String tr(String arabic, String english) { return "en".equals(currentLang) ? english : arabic; }
    public void setCurrentLanguage(String lang) { if (lang != null) currentLang = lang; }
    public String getCurrentLanguage() { return currentLang; }
    public Activity getActivity() { return activityRef != null ? activityRef.get() : null; }

    public void initialize(OnAdsInitializedListener listener) {
        if (AgeProtectionManager.isChecking() && !SubscriptionManager.getInstance().isProActive()) {
            Activity owner = getActivity();
            WeakReference<Activity> ownerRef = new WeakReference<>(owner);
            AgeProtectionManager.whenSettled(() -> {
                Activity currentOwner = ownerRef.get();
                if (instance == this && currentOwner != null && currentOwner == getActivity()
                        && !currentOwner.isFinishing() && !currentOwner.isDestroyed()) initialize(listener);
            });
            return;
        }
        if (listener != null) pendingInitTasks.add(listener::onInitialized);
        if (commercialAdsBlocked()) { executePendingTasks(); return; }
        if (isSdkInitialized || sdkInitialized) {
            isSdkInitialized = true;
            executePendingTasks();
            return;
        }
        if (isInitializing || isSubscriptionGatePending) return;
        isSubscriptionGatePending = true;
        SubscriptionManager.getInstance().checkSubscriptionStatus(isPro -> {
            isSubscriptionGatePending = false;
            if (isPro || commercialAdsBlocked()) {
                executePendingTasks();
                return;
            }
            if (!SubscriptionManager.getInstance().isStatusResolved()) return;
            initializeSdkAfterSubscriptionCheck();
        });
    }

    private void initializeSdkAfterSubscriptionCheck() {
        if (!SubscriptionManager.getInstance().isStatusResolved()) return;
        if (commercialAdsBlocked()) { executePendingTasks(); return; }
        if (isSdkInitialized || sdkInitialized) {
            isSdkInitialized = true;
            executePendingTasks();
            return;
        }
        if (isInitializing) return;
        isInitializing = true;
        Activity activity = getActivity();
        if (activity == null) { isInitializing = false; pendingInitTasks.clear(); return; }
        boolean userConsent = activity.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                .getBoolean("yandex_ads_consent", false);
        YandexAds.setUserConsent(userConsent);
        YandexAds.initialize(activity.getApplicationContext(), () -> {
            sdkInitialized = true;
            isSdkInitialized = true;
            isInitializing = false;
            handler.post(this::executePendingTasks);
        });
    }

    private void executePendingTasks() {
        ArrayList<Runnable> tasks = new ArrayList<>(pendingInitTasks);
        pendingInitTasks.clear();
        for (Runnable task : tasks) task.run();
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
        if (AgeProtectionManager.isChecking()) return; // Initial preload resumes with the age listener.
        if (commercialAdsBlocked()) return;
        if (!isSdkInitialized) { initialize(this::loadInterstitialAdSilent); return; }
        if (isInterstitialLoaded || isInterstitialLoading) return;
        Activity activity = getActivity();
        if (activity == null) return;
        isInterstitialLoading = true;
        if (interstitialAdLoader == null) interstitialAdLoader = new InterstitialAdLoader(activity.getApplicationContext());
        interstitialAdLoader.loadAd(new AdRequest.Builder(INTERSTITIAL_AD_UNIT_ID).build(), new InterstitialAdLoadListener() {
            @Override public void onAdLoaded(@NonNull InterstitialAd ad) {
                if (commercialAdsBlocked()) { ad.setAdEventListener(null); isInterstitialLoading = false; return; }
                mInterstitialAd = ad; isInterstitialLoaded = true; isInterstitialLoading = false;
                android.util.Log.d("YandexAds", "Interstitial loaded successfully");
            }
            @Override public void onAdFailedToLoad(@NonNull AdRequestError error) {
                mInterstitialAd = null; isInterstitialLoaded = false; isInterstitialLoading = false;
                android.util.Log.e("YandexAds", "Interstitial failed to load: " + error.getDescription());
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
        if (mInterstitialAd == null || !isInterstitialLoaded || activity == null || !isActivityValid()) {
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
            @Override public void onAdShown() { mInterstitialAd = null; isInterstitialLoaded = false; }
            @Override public void onAdFailedToShow(@NonNull AdError error) {
                android.util.Log.e("YandexAds", "Interstitial failed to show: " + error.getDescription());
                finish(false);
            }
            @Override public void onAdDismissed() { finish(true); }
            @Override public void onAdClicked() { }
            @Override public void onAdImpression(@Nullable ImpressionData data) { }
        });
        try {
            ad.show(activity);
        } catch (RuntimeException error) {
            android.util.Log.e("YandexAds", "Interstitial show threw an exception", error);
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
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (rewardedAdLoader == null) {
            rewardedAdLoader = new RewardedAdLoader(activity.getApplicationContext());
        }
        cancelDelayedErrorDialog();
        isRewardedLoading = true;
        final long requestGeneration = ++rewardedRequestGeneration;
        try {
            rewardedAdLoader.loadAd(new AdRequest.Builder(REWARDED_AD_UNIT_ID).build(), new RewardedAdLoadListener() {
            @Override public void onAdLoaded(@NonNull RewardedAd ad) {
                handler.post(() -> {
                    if (commercialAdsBlocked()) { ad.setAdEventListener(null); isRewardedLoading = false; return; }
                    // A timed-out/cancelled request is invalidated. Never keep or show a late ad.
                    if (requestGeneration != rewardedRequestGeneration || !isRewardedLoading || !waitingForRewardedAd) {
                        ad.setAdEventListener(null);
                        if (requestGeneration == rewardedRequestGeneration) isRewardedLoading = false;
                        return;
                    }
                    mRewardedAd = ad;
                    isRewardLoaded = true;
                    isRewardedLoading = false;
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
                    android.util.Log.e("YandexAds", "Rewarded failed to load: " + error.getDescription());
                    if (waitingForRewardedAd) {
                        scheduleRewardedLoadError(requestGeneration);
                    }
                });
            }
            });
        } catch (RuntimeException error) {
            if (requestGeneration == rewardedRequestGeneration) {
                lastRewardedFailAtMs = System.currentTimeMillis();
                isRewardedLoading = false;
                isRewardLoaded = false;
                android.util.Log.e("YandexAds", "Rewarded request could not start", error);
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
        if (activity == null || !isActivityValid()) return;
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
        if (activity == null || !isActivityValid() || ad == null || !isRewardLoaded || isShowingRewardedAd) {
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
        final long showGeneration = rewardedRequestGeneration;
        ad.setAdEventListener(new RewardedAdEventListener() {
            @Override public void onAdShown() {
                handler.post(() -> {
                    if (showGeneration != rewardedRequestGeneration || !isShowingRewardedAd) return;
                    isShowingRewardedAd = true;
                    if (mRewardedAd == ad) mRewardedAd = null;
                    isRewardLoaded = false;
                    dismissAdLoadingDialog();
                });
            }

            @Override public void onAdFailedToShow(@NonNull AdError error) {
                handler.post(() -> {
                    if (showGeneration != rewardedRequestGeneration || !isShowingRewardedAd) return;
                    lastRewardedFailAtMs = System.currentTimeMillis();
                    android.util.Log.e("YandexAds", "Rewarded failed to show: " + error.getDescription());
                    clearRewarded(ad);
                    isShowingRewardedAd = false;
                    waitingForRewardedAd = false;
                    dismissAdLoadingDialog();
                    showAdLoadErrorDialog(false);
                    dismissCurrentAdPrompt();
                });
            }

            @Override public void onAdDismissed() {
                handler.post(() -> {
                    if (showGeneration == rewardedRequestGeneration && isShowingRewardedAd) finishRewardedAd(ad);
                });
            }

            @Override public void onAdClicked() { }
            @Override public void onAdImpression(@Nullable ImpressionData data) { }
            @Override public void onRewarded(@NonNull Reward reward) {
                // Keep the download action pending until the fullscreen ad has fully closed.
                handler.post(() -> {
                    if (showGeneration == rewardedRequestGeneration && isShowingRewardedAd)
                        rewardEarnedForCurrentAd = true;
                });
            }
        });

        try {
            ad.show(activity);
        } catch (RuntimeException error) {
            lastRewardedFailAtMs = System.currentTimeMillis();
            android.util.Log.e("YandexAds", "Rewarded show threw an exception", error);
            clearRewarded(ad);
            isShowingRewardedAd = false;
            dismissAdLoadingDialog();
            showAdLoadErrorDialog(false);
            dismissCurrentAdPrompt();
        }
    }

    private void finishRewardedAd(RewardedAd ad) {
        final boolean earned = rewardEarnedForCurrentAd;
        final OnRewardEarnedListener listener = pendingRewardListener;
        final String url = pendingUrlAfterAd;
        final Activity owner = getActivity();
        final long generation = rewardedRequestGeneration;
        pendingRewardListener = null;
        pendingUrlAfterAd = "";
        clearRewarded(ad);
        isShowingRewardedAd = false;
        dismissAdLoadingDialog();
        dismissCurrentAdPrompt();
        if (earned) {
            if (AgeProtectionManager.allowsExclusiveContent()) {
                handler.postDelayed(() -> {
                    if (instance == this && generation == rewardedRequestGeneration
                            && owner == getActivity() && isActivityValid()
                            && AgeProtectionManager.allowsExclusiveContent()) {
                        deliverAuthorizedDownload(listener, url);
                    }
                }, 150L);
            } else if (AgeDeferredActionGate.canWaitForDownload(AgeProtectionManager.getState())
                    && owner != null && isActivityValid()) {
                // Reward eligibility is recorded only after the ad has closed.
                // Hold that completed action during a required fresh age check.
                pendingAgeDownload = new PendingAgeDownload(url, listener, owner, true);
                pendingAgeOwnerResumed = true;
                AgeProtectionManager.showRestriction(owner);
            }
        }
    }

    // Blocking ads is never a reward. Only the independently verified VIP entitlement
    // can bypass the ad, and only for the currently requested content.
    private void handleBlockedRewardedRequest() {
        OnRewardEarnedListener listener = pendingRewardListener;
        String url = pendingUrlAfterAd;
        boolean vip = SubscriptionManager.getInstance().isProActive();
        dismissAdDialog();
        destroyRewarded();
        if (vip && AgeProtectionManager.allowsExclusiveContent() && isActivityValid()) {
            deliverAuthorizedDownload(listener, url);
        } else if (isActivityValid()) {
            AgeProtectionManager.showRestriction(getActivity());
        }
    }

    private void deliverAuthorizedDownload(OnRewardEarnedListener listener, String url) {
        if (url == null || url.trim().isEmpty()) return;
        if (!AgeProtectionManager.allowsExclusiveContent()) {
            Activity owner = getActivity();
            if (owner != null && isActivityValid()) AgeProtectionManager.showRestriction(owner);
            return;
        }
        try {
            if (listener != null) listener.onRewardEarned(url);
            else openDownloadUrl(url);
        } catch (RuntimeException error) {
            android.util.Log.e("YandexAds", "Rewarded action failed", error);
        }
    }

    private void clearRewarded(RewardedAd ad) {
        if (ad != null) ad.setAdEventListener(null);
        if (mRewardedAd == ad) mRewardedAd = null;
        isRewardLoaded = false;
        isRewardedLoading = false;
        rewardEarnedForCurrentAd = false;
        rewardedActionDispatched = false;
    }

    public boolean isRewardedReady() { return !commercialAdsBlocked() && isRewardLoaded && mRewardedAd != null; }

    public void destroyInterstitial() {
        if (mInterstitialAd != null) mInterstitialAd.setAdEventListener(null);
        mInterstitialAd = null;
        isInterstitialLoaded = false;
        isInterstitialLoading = false;
        interstitialAdLoader = null;
    }

    public void destroyRewarded() {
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

    public void loadBannerAd(FrameLayout container, ImageView placeholder) {
        if (commercialAdsBlocked()) {
            if (container != null) container.setVisibility(View.GONE);
            if (placeholder != null) placeholder.setVisibility(View.GONE);
            return;
        }
        Activity activity = getActivity();
        if (activity == null || !isSdkInitialized || container == null) return;
        if (mBannerAdView != null && bannerContainer == container) return;
        destroyBanner();
        container.setVisibility(View.VISIBLE);
        if (placeholder != null) placeholder.setVisibility(View.VISIBLE);
        bannerRetryCount = 0;
        mBannerAdView = new BannerAdView(activity);
        bannerContainer = container;
        // Match the reference app's adaptive inline banner size and the existing 350x50dp slot.
        mBannerAdView.setAdSize(BannerAdSize.inline(activity, 350, 50));
        mBannerAdView.setBannerAdEventListener(new BannerAdEventListener() {
            @Override public void onAdLoaded() {
                if (commercialAdsBlocked()) { destroyBanner(); return; }
                if (placeholder != null) placeholder.setVisibility(View.GONE);
                bannerRetryCount = 0;
                if (bannerRetryRunnable != null) handler.removeCallbacks(bannerRetryRunnable);
                android.util.Log.d("YandexAds", "Banner loaded successfully");
            }
            @Override public void onAdFailedToLoad(@NonNull AdRequestError error) {
                if (placeholder != null) placeholder.setVisibility(View.VISIBLE);
                android.util.Log.e("YandexAds", "Banner failed to load: " + error.getDescription());
                if (bannerRetryRunnable != null) handler.removeCallbacks(bannerRetryRunnable);
                if (bannerRetryCount < 2) {
                    long delay = bannerRetryCount == 0 ? 60_000L : 120_000L;
                    bannerRetryCount++;
                    bannerRetryRunnable = () -> {
                        if (!commercialAdsBlocked() && mBannerAdView != null && isActivityValid()) {
                            mBannerAdView.loadAd(new AdRequest.Builder(BANNER_AD_UNIT_ID).build());
                        }
                    };
                    handler.postDelayed(bannerRetryRunnable, delay);
                } else {
                    bannerRetryCount = 0;
                }
            }
            @Override public void onAdClicked() { }
            @Override public void onImpression(@Nullable ImpressionData data) { }
        });
        container.addView(mBannerAdView);
        mBannerAdView.loadAd(new AdRequest.Builder(BANNER_AD_UNIT_ID).build());
    }

    public void destroyBanner() {
        if (bannerContainer != null) bannerContainer.setVisibility(View.GONE);
        if (bannerRetryRunnable != null) {
            handler.removeCallbacks(bannerRetryRunnable);
            bannerRetryRunnable = null;
        }
        if (mBannerAdView != null) {
            if (bannerContainer != null) bannerContainer.removeView(mBannerAdView);
            mBannerAdView.setBannerAdEventListener(null);
            mBannerAdView.destroy();
            mBannerAdView = null;
            bannerContainer = null;
        }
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
        if (!AgeProtectionManager.allowsExclusiveContent()) {
            if (activity == null || !isActivityValid()) return;
            AgeProtectionManager.State ageState = AgeProtectionManager.getState();
            if (ageState == AgeProtectionManager.State.CHECKING
                    || ageState == AgeProtectionManager.State.UNKNOWN
                    || ageState == AgeProtectionManager.State.VERIFICATION_REQUIRED
                    || ageState == AgeProtectionManager.State.STORE_UNAVAILABLE
                    || ageState == AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED) {
                if (pendingAgeDownload == null) {
                    pendingAgeDownload = new PendingAgeDownload(url, rewardListener, activity, false);
                    pendingAgeOwnerResumed = true;
                }
                // A local screen is already permitted by the preceding official
                // applicability result; do not replace it with a new Play flow.
                if (ageState != AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED
                        && !AgeProtectionManager.isChecking()) {
                    AgeProtectionManager.requestEligibilityCheck(activity);
                }
                if (!AgeProtectionManager.allowsExclusiveContent()) {
                    AgeProtectionManager.showRestriction(activity);
                    return;
                }
                resumePendingAgeDownloadIfReady();
                return;
            }
            AgeProtectionManager.showRestriction(activity);
            return;
        }
        if (SubscriptionManager.getInstance().isProActive()) {
            if (rewardListener != null) rewardListener.onRewardEarned(url == null ? "" : url);
            else openDownloadUrl(url);
            return;
        }
        if (activity == null || !isActivityValid()) return;
        if (isShowingAdDialog || isShowingRewardedAd || isDialogLoading) return;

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
            cancelWatchCooldown();
            cancelDelayedErrorDialog();
            isShowingAdDialog = false;
            pendingUrlAfterAd = "";
            pendingRewardListener = null;
            currentAdDialog = null;
            safeDismissDialog(adDialog);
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

    private void resumePendingAgeDownloadIfReady() {
        PendingAgeDownload request = pendingAgeDownload;
        if (request == null || !AgeProtectionManager.allowsExclusiveContent()
                || !pendingAgeOwnerResumed || instance != this) return;
        Activity owner = request.owner.get();
        if (owner == null || owner != getActivity() || owner.isFinishing() || owner.isDestroyed()) {
            cancelPendingAgeDownload();
            return;
        }
        if (request.dispatchScheduled || request.dispatched) return;
        request.dispatchScheduled = true;
        handler.post(() -> {
            // The Activity can pause or be destroyed between scheduling and
            // execution, so validate the owner and age gate a second time here.
            if (pendingAgeDownload != request) return;
            if (instance != this || getActivity() != owner || owner.isFinishing() || owner.isDestroyed()) {
                cancelPendingAgeDownload();
                return;
            }
            if (!request.gate.tryClaim(AgeProtectionManager.allowsExclusiveContent(),
                    !owner.isFinishing() && !owner.isDestroyed(), requestOwnerIsResumed(owner))) {
                request.dispatchScheduled = false;
                return;
            }
            request.dispatched = true;
            pendingAgeDownload = null;
            pendingAgeOwnerResumed = false;
            if (request.rewardAlreadyEarned) deliverAuthorizedDownload(request.listener, request.url);
            else showAdDialog(request.url, request.listener);
        });
    }

    private boolean requestOwnerIsResumed(Activity owner) {
        return pendingAgeDownload != null && pendingAgeDownload.owner.get() == owner
                && pendingAgeOwnerResumed;
    }

    private void cancelPendingAgeDownload() {
        if (pendingAgeDownload != null) pendingAgeDownload.gate.cancel();
        pendingAgeDownload = null;
        pendingAgeOwnerResumed = false;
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
        if (activity == null || !isActivityValid()) return false;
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
        if (activity == null || !isActivityValid()) return;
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
                if (activity == getActivity() && pendingAgeDownload != null) {
                    pendingAgeOwnerResumed = true;
                    handler.post(() -> {
                        if (AgeProtectionManager.getState() == AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED)
                            AgeProtectionManager.showRestriction(activity);
                        resumePendingAgeDownloadIfReady();
                    });
                }
            }
            @Override public void onActivityPaused(Activity activity) {
                if (pendingAgeDownload != null && pendingAgeDownload.owner.get() == activity)
                    pendingAgeOwnerResumed = false;
            }
            @Override public void onActivityStopped(Activity activity) { }
            @Override public void onActivitySaveInstanceState(Activity activity, android.os.Bundle state) { }
            @Override public void onActivityDestroyed(Activity activity) {
                if (pendingAgeDownload != null && pendingAgeDownload.owner.get() == activity
                        && !activity.isChangingConfigurations()) cancelPendingAgeDownload();
                if (activity == getActivity()) {
                    handler.post(() -> {
                        if (activity != getActivity()) return;
                        cancelWatchCooldown();
                        cancelDelayedErrorDialog();
                        cancelRewardedWaitTimeout();
                        boolean wasLoading = isRewardedLoading;
                        if (wasLoading) {
                            rewardedRequestGeneration++;
                            isRewardedLoading = false;
                            cancelRewardedLoaderIfSupported();
                        }
                        dismissAdLoadingDialog();
                        if (currentAdDialog != null) safeDismissDialog(currentAdDialog);
                        currentAdDialog = null;
                        if (adErrorDialog != null) safeDismissDialog(adErrorDialog);
                        adErrorDialog = null;
                        isShowingAdDialog = false;
                        isDialogLoading = false;
                        waitingForRewardedAd = false;
                        isShowingRewardedAd = false;
                        pendingRewardListener = null;
                        pendingUrlAfterAd = "";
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
        if (!AgeProtectionManager.allowsExclusiveContent()) {
            if (activity != null && isActivityValid()) AgeProtectionManager.showRestriction(activity);
            return;
        }
        if (activity == null || !isActivityValid() || url == null || url.trim().isEmpty()) {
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
        isDialogTimedOut = false;
    }

    // ============================================================
    // 8. التنظيف والموت
    // ============================================================
    public void onResume() {}
    public void onDestroy() {
        Activity activity = getActivity();
        if (activity == null || !activity.isChangingConfigurations()) cancelPendingAgeDownload();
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
        AgeProtectionManager.removeListener(ageListener);
        if (application != null && rewardedTransitionLifecycleCallbacks != null) {
            application.unregisterActivityLifecycleCallbacks(rewardedTransitionLifecycleCallbacks);
            rewardedTransitionLifecycleCallbacks = null;
        }
        isSdkInitialized = false;
        isInitializing = false;
        isSubscriptionGatePending = false;
        pendingInitTasks.clear();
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
            if (isActivityValid() && dialog != null && !dialog.isShowing()) {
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
