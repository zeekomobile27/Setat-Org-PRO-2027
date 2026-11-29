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
import com.unity3d.mediation.LevelPlay;
import com.unity3d.mediation.LevelPlayAdError;
import com.unity3d.mediation.LevelPlayAdInfo;
import com.unity3d.mediation.LevelPlayConfiguration;
import com.unity3d.mediation.LevelPlayInitError;
import com.unity3d.mediation.LevelPlayInitListener;
import com.unity3d.mediation.LevelPlayInitRequest;
import com.unity3d.mediation.LevelPlayPrivacySettings;
import com.unity3d.mediation.banner.LevelPlayBannerAdView;
import com.unity3d.mediation.banner.LevelPlayBannerAdViewListener;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAd;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAdListener;
import com.unity3d.mediation.rewarded.LevelPlayReward;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAd;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAdListener;
import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** Central LevelPlay wrapper; keeps the app's existing ad entry points and UI. */
public final class LevelPlayAdsHelper {
    public static final String APP_KEY = "29ff4af55";
    public static final String REWARDED_AD_UNIT_ID = "bz22xzj78c5p5441";
    public static final String INTERSTITIAL_AD_UNIT_ID = "1q3kv490738peenh";
    public static final String BANNER_AD_UNIT_ID = "tsucq7xh5mzxpnl7";
    // Temporary business rule, deliberately local and easy to disable later.
    public static final boolean ALLOW_DIRECT_DOWNLOAD_WHEN_AD_UNAVAILABLE = true;
    private static final long REWARDED_WAIT_TIMEOUT_MS = 30_000L;
    private static final long REWARD_CALLBACK_GRACE_MS = 30_000L;
    private static final long LOAD_ERROR_MIN_VISIBLE_MS = 1_200L;
    private static final String TAG = "LevelPlayAds";

    private static LevelPlayAdsHelper instance;
    private static volatile boolean sdkInitialized;

    public static synchronized LevelPlayAdsHelper getInstance(Activity activity) {
        if (instance == null) instance = new LevelPlayAdsHelper(activity);
        else {
            if (instance.getActivity() != activity) {
                if (instance.hasActiveDownloadRequest()) {
                    instance.destroyRewarded();
                    instance.cancelAdRequestAndDialogs();
                }
                instance.activityResumed = false;
            }
            instance.activityRef = new WeakReference<>(activity);
            instance.density = activity.getResources().getDisplayMetrics().density;
        }
        return instance;
    }
    public static boolean isInitialized() { return sdkInitialized; }
    public static synchronized void destroyInstance() {
        if (instance != null) {
            if (instance.showingRewardedAd && SubscriptionManager.getInstance().isProActive()) {
                instance.vipDownloadPending = true;
                instance.destroyBanner();
                instance.destroyInterstitial();
                return;
            }
            instance.destroyAll(); instance = null;
        }
    }

    private WeakReference<Activity> activityRef;
    private float density;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Application application;
    private volatile boolean isSdkInitialized = sdkInitialized;
    private boolean isInitializing;
    private boolean subscriptionGatePending;
    private boolean initFailed;
    private final ArrayList<Runnable> pendingInitTasks = new ArrayList<>();
    private String currentLang = "ar";

    private LevelPlayInterstitialAd interstitialAd;
    private boolean isInterstitialLoaded;
    private boolean isInterstitialLoading;
    private LevelPlayRewardedAd rewardedAd;
    private boolean isRewardedLoaded;
    private boolean isRewardedLoading;
    private boolean waitingForRewardedAd;
    private boolean showingRewardedAd;
    private boolean rewardEarned;
    private boolean rewardedAdClosed;
    private long rewardedRequestGeneration;
    private boolean actionDispatched;
    private String pendingUrl = "";
    private WeakReference<Activity> pendingOwnerRef = new WeakReference<>(null);
    private OnDownloadReadyListener pendingDownloadListener;
    private boolean isShowingAdDialog;
    private Dialog currentAdDialog;
    private Dialog adLoadingDialog;
    private Dialog adErrorDialog;
    private boolean isDialogLoading;
    private long loadingDialogShownAtMs;
    private long lastRewardedFailAtMs;
    private Runnable watchCooldownRunnable;
    private Runnable rewardedTimeoutRunnable;
    private Runnable rewardGraceRunnable;
    private Runnable loadErrorRunnable;

    private LevelPlayBannerAdView bannerAdView;
    private FrameLayout bannerContainer;
    private ImageView bannerPlaceholder;
    private Runnable bannerRetryRunnable;
    private int bannerRetryCount;
    private Application.ActivityLifecycleCallbacks activityCallbacks;
    private boolean activityResumed;
    private boolean vipDownloadPending;

    public interface OnAdsInitializedListener { void onInitialized(); }
    /** A download authorization callback. It is not an ad-network reward callback. */
    public interface OnDownloadReadyListener { void onDownloadReady(String pendingUrl); }
    /** Source-compatibility alias; this callback authorizes download flow, not SDK reward reporting. */
    @Deprecated public interface OnRewardEarnedListener extends OnDownloadReadyListener {
        void onRewardEarned(String pendingUrl);
        @Override default void onDownloadReady(String pendingUrl) { onRewardEarned(pendingUrl); }
    }

    private final SubscriptionManager.StatusListener subscriptionListener = active -> handler.post(() -> {
        if (active) {
            if (showingRewardedAd) {
                vipDownloadPending = true;
                destroyBanner(); destroyInterstitial();
                return;
            }
            String url = pendingUrl;
            OnDownloadReadyListener callback = pendingDownloadListener;
            boolean waiting = waitingForRewardedAd || isShowingAdDialog || isDialogLoading;
            cancelAdRequestAndDialogs();
            destroyBanner(); destroyInterstitial(); destroyRewarded();
            if (waiting && !url.isEmpty() && isActivityValid()) deliverDownload(callback, url);
        } else if (SubscriptionManager.getInstance().isStatusResolved()
                && !isSdkInitialized && !isInitializing && !subscriptionGatePending) {
            initializeSdkAfterSubscriptionCheck();
        }
    });

    private LevelPlayAdsHelper(Activity activity) {
        activityRef = new WeakReference<>(activity);
        density = activity.getResources().getDisplayMetrics().density;
        application = activity.getApplication();
        registerActivityLifecycleCallbacks(application);
        SubscriptionManager.getInstance().addStatusListener(subscriptionListener);
    }

    private String tr(String arabic, String english) { return "en".equals(currentLang) ? english : arabic; }
    public void setCurrentLanguage(String lang) { if (lang != null) currentLang = lang; }
    public String getCurrentLanguage() { return currentLang; }
    public Activity getActivity() { return activityRef == null ? null : activityRef.get(); }

    public void initialize(OnAdsInitializedListener listener) {
        runOnMain(() -> {
            if (listener != null) pendingInitTasks.add(listener::onInitialized);
            if (SubscriptionManager.getInstance().isProActive()) { runPendingInitTasks(); return; }
            if (isSdkInitialized || sdkInitialized) { isSdkInitialized = true; runPendingInitTasks(); return; }
            if (isInitializing || subscriptionGatePending) return;
            subscriptionGatePending = true;
            SubscriptionManager.getInstance().checkSubscriptionStatus(isPro -> runOnMain(() -> {
                subscriptionGatePending = false;
                if (isPro || SubscriptionManager.getInstance().isProActive()) { runPendingInitTasks(); return; }
                if (!SubscriptionManager.getInstance().isStatusResolved()) return;
                initializeSdkAfterSubscriptionCheck();
            }));
        });
    }

    private void initializeSdkAfterSubscriptionCheck() {
        if (Looper.myLooper() != Looper.getMainLooper()) { runOnMain(this::initializeSdkAfterSubscriptionCheck); return; }
        if (SubscriptionManager.getInstance().isProActive()) { runPendingInitTasks(); return; }
        if (isSdkInitialized || sdkInitialized) { isSdkInitialized = true; runPendingInitTasks(); return; }
        if (isInitializing) return;
        if (!SubscriptionManager.getInstance().isStatusResolved()) return;
        Activity activity = getActivity();
        if (!isActivityValid() || activity == null) { runPendingInitTasks(); return; }
        isInitializing = true;
        initFailed = false;
        try {
            // No app privacy-policy checkbox is reused as advertising consent.
            // Without a verified CMP choice, use restrictive consent signals.
            LevelPlayPrivacySettings.setGDPRConsent(false);
            LevelPlayPrivacySettings.setCOPPA(true);
            // This build has no verified user-age signal. Follow Unity's mixed-audience
            // handling for unknown age and restrict the mediation SDKs accordingly.
            LevelPlay.setMetaData("is_deviceid_optout", "true");
            LevelPlay.setMetaData("is_child_directed", "true");
            LevelPlay.setMetaData("Google_Family_Self_Certified_SDKS", "true");
            LevelPlayInitRequest request = new LevelPlayInitRequest.Builder(APP_KEY).build();
            LevelPlay.init(activity.getApplicationContext(), request, new LevelPlayInitListener() {
                @Override public void onInitSuccess(LevelPlayConfiguration configuration) {
                    runOnMain(() -> {
                        isInitializing = false;
                        initFailed = false;
                        sdkInitialized = true;
                        isSdkInitialized = true;
                        if (!SubscriptionManager.getInstance().isProActive()) createAdObjects();
                        runPendingInitTasks();
                        if (waitingForRewardedAd) beginRewardedLoad();
                    });
                }
                @Override public void onInitFailed(@NonNull LevelPlayInitError error) {
                    runOnMain(() -> {
                        isInitializing = false;
                        initFailed = true;
                        android.util.Log.e(TAG, "SDK initialization failed: " + error.getErrorMessage());
                        pendingInitTasks.clear();
                        if (waitingForRewardedAd) failRewardedRequest("initialization");
                    });
                }
            });
        } catch (RuntimeException error) {
            isInitializing = false;
            initFailed = true;
            android.util.Log.e(TAG, "SDK initialization could not start", error);
            pendingInitTasks.clear();
            if (waitingForRewardedAd) failRewardedRequest("initialization");
        }
    }

    private void createAdObjects() {
        if (interstitialAd == null) {
            final LevelPlayInterstitialAd createdInterstitial = new LevelPlayInterstitialAd(INTERSTITIAL_AD_UNIT_ID);
            interstitialAd = createdInterstitial;
            createdInterstitial.setListener(new LevelPlayInterstitialAdListener() {
                @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) { if (createdInterstitial != interstitialAd) return; isInterstitialLoaded = true; isInterstitialLoading = false; }
                @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) { if (createdInterstitial != interstitialAd) return; isInterstitialLoaded = false; isInterstitialLoading = false; android.util.Log.w(TAG, "Interstitial load failed: " + error.getErrorMessage()); }
                @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { if (createdInterstitial == interstitialAd) isInterstitialLoaded = false; }
                @Override public void onAdDisplayFailed(@NonNull LevelPlayAdError error, @NonNull LevelPlayAdInfo info) { if (createdInterstitial != interstitialAd) return; isInterstitialLoaded = false; isInterstitialLoading = false; android.util.Log.w(TAG, "Interstitial display failed: " + error.getErrorMessage()); }
                @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
                @Override public void onAdClosed(@NonNull LevelPlayAdInfo info) { if (createdInterstitial != interstitialAd) return; isInterstitialLoaded = false; if (!SubscriptionManager.getInstance().isProActive()) loadInterstitialAdSilent(); }
                @Override public void onAdInfoChanged(@NonNull LevelPlayAdInfo info) { }
            });
        }
        if (rewardedAd == null) {
            final LevelPlayRewardedAd createdRewarded = new LevelPlayRewardedAd(REWARDED_AD_UNIT_ID);
            rewardedAd = createdRewarded;
            createdRewarded.setListener(new LevelPlayRewardedAdListener() {
                @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) {
                    if (createdRewarded != rewardedAd) return;
                    isRewardedLoaded = true; isRewardedLoading = false;
                    if (waitingForRewardedAd) showLoadedRewardedAd();
                }
                @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) {
                    if (createdRewarded != rewardedAd) return;
                    isRewardedLoaded = false; isRewardedLoading = false;
                    android.util.Log.w(TAG, "Rewarded load failed: " + error.getErrorMessage());
                    if (waitingForRewardedAd) failRewardedRequest("load");
                }
                @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { if (createdRewarded != rewardedAd) return; showingRewardedAd = true; dismissLoadingDialog(); }
                @Override public void onAdRewarded(@NonNull LevelPlayReward reward, @NonNull LevelPlayAdInfo info) {
                    if (createdRewarded != rewardedAd) return;
                    rewardEarned = true;
                    maybeFinishRewardedRequest();
                }
                @Override public void onAdDisplayFailed(@NonNull LevelPlayAdError error, @NonNull LevelPlayAdInfo info) {
                    if (createdRewarded != rewardedAd) return;
                    android.util.Log.w(TAG, "Rewarded display failed: " + error.getErrorMessage());
                    if (waitingForRewardedAd || showingRewardedAd) failRewardedRequest("display");
                }
                @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
                @Override public void onAdClosed(@NonNull LevelPlayAdInfo info) {
                    if (createdRewarded != rewardedAd) return;
                    showingRewardedAd = false; rewardedAdClosed = true; isRewardedLoaded = false;
                    if (vipDownloadPending || SubscriptionManager.getInstance().isProActive()) {
                        vipDownloadPending = false;
                        finishAsVip();
                        handler.post(LevelPlayAdsHelper::destroyInstance);
                        return;
                    }
                    maybeFinishRewardedRequest();
                    if (!SubscriptionManager.getInstance().isProActive()) handler.postDelayed(() -> { if (isSdkInitialized && !isRewardedLoaded && !isRewardedLoading && rewardedAd != null) { isRewardedLoading = true; rewardedAd.loadAd(); } }, 250L);
                }
                @Override public void onAdInfoChanged(@NonNull LevelPlayAdInfo info) { }
            });
        }
    }

    private void runPendingInitTasks() {
        ArrayList<Runnable> tasks = new ArrayList<>(pendingInitTasks);
        pendingInitTasks.clear();
        for (Runnable task : tasks) try { task.run(); } catch (RuntimeException e) { android.util.Log.e(TAG, "Initialization callback failed", e); }
    }
    private void runOnMain(Runnable task) { if (Looper.myLooper() == Looper.getMainLooper()) task.run(); else handler.post(task); }

    public boolean isInterstitialLoading() { return !SubscriptionManager.getInstance().isProActive() && isInterstitialLoading; }
    public void loadInterstitialAdSilent() {
        runOnMain(() -> {
            if (SubscriptionManager.getInstance().isProActive()) return;
            if (!isSdkInitialized) { initialize(this::loadInterstitialAdSilent); return; }
            if (interstitialAd == null) createAdObjects();
            if (interstitialAd == null || isInterstitialLoaded || isInterstitialLoading) return;
            isInterstitialLoading = true;
            try { interstitialAd.loadAd(); }
            catch (RuntimeException e) { isInterstitialLoading = false; android.util.Log.e(TAG, "Interstitial load threw", e); }
        });
    }
    public void showInterstitialAd(Runnable onAdClosed) { showInterstitialAd(onAdClosed, null); }
    /** onActuallyClosed runs only after a displayed interstitial is closed. */
    public void showInterstitialAd(Runnable onAdClosed, @Nullable Runnable onActuallyClosed) {
        runOnMain(() -> {
            if (SubscriptionManager.getInstance().isProActive() || !isActivityValid() || !activityResumed
                    || interstitialAd == null || !isInterstitialLoaded || !interstitialAd.isAdReady()) {
                if (onAdClosed != null) onAdClosed.run(); return;
            }
            final LevelPlayInterstitialAd ad = interstitialAd;
            final Activity owner = getActivity();
            final boolean[] ended = {false};
            ad.setListener(new LevelPlayInterstitialAdListener() {
                @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) { isInterstitialLoaded = true; isInterstitialLoading = false; }
                @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) { isInterstitialLoaded = false; isInterstitialLoading = false; }
                @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { isInterstitialLoaded = false; }
                @Override public void onAdDisplayFailed(@NonNull LevelPlayAdError error, @NonNull LevelPlayAdInfo info) { finish(false); }
                @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
                @Override public void onAdClosed(@NonNull LevelPlayAdInfo info) { finish(true); }
                @Override public void onAdInfoChanged(@NonNull LevelPlayAdInfo info) { }
                private void finish(boolean shownAndClosed) {
                    if (ended[0]) return; ended[0] = true;
                    if (owner == getActivity() && isActivityValid()) {
                        if (shownAndClosed && onActuallyClosed != null) onActuallyClosed.run();
                        if (onAdClosed != null) onAdClosed.run();
                    }
                    if (!SubscriptionManager.getInstance().isProActive()) loadInterstitialAdSilent();
                }
            });
            try { ad.showAd(owner); }
            catch (RuntimeException e) { android.util.Log.e(TAG, "Interstitial show threw", e); isInterstitialLoaded = false; if (onAdClosed != null) onAdClosed.run(); }
        });
    }
    public boolean isInterstitialReady() { return !SubscriptionManager.getInstance().isProActive() && isInterstitialLoaded && interstitialAd != null && interstitialAd.isAdReady(); }

    public void showAdDialog(String url, OnDownloadReadyListener listener) {
        runOnMain(() -> {
            Activity activity = getActivity();
            if (SubscriptionManager.getInstance().isProActive()) { deliverDownload(listener, url); return; }
            if (activity == null || !isActivityValid() || isShowingAdDialog || showingRewardedAd || isDialogLoading || rewardGraceRunnable != null) return;
            if (url == null || url.trim().isEmpty()) return;
            rewardedRequestGeneration++;
            isShowingAdDialog = true; pendingUrl = url; pendingOwnerRef = new WeakReference<>(activity); pendingDownloadListener = listener;
            Dialog dialog = createBaseGlassDialog(activity, null, tr("للتحميل يجب عليك مشاهدة إعلان قصير.هل تريد الاستمرار والتحميل؟", "To download, you must watch a short ad.Do you want to continue and download?"));
            currentAdDialog = dialog; dialog.setCancelable(false);
            LinearLayout container = dialog.findViewById(R.id.dialogDynamicContainer);
            if (container == null) { dismissCurrentPrompt(); return; }
            View watch = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, container, false);
            TextView watchText = watch.findViewById(R.id.tvButtonText); watchText.setText(tr("مـشـاهـدة", "Watch Ad")); container.addView(watch);
            View cancel = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, container, false);
            TextView cancelText = cancel.findViewById(R.id.tvButtonText); cancelText.setText(tr("إلـغـاء", "Cancel")); container.addView(cancel);
            watch.setOnTouchListener(createButtonTouchListener()); cancel.setOnTouchListener(createButtonTouchListener());
            cancel.setOnClickListener(v -> { invalidateCurrentRequest(); dismissCurrentPrompt(); });
            watch.setOnClickListener(v -> {
                if (SubscriptionManager.getInstance().isProActive()) { finishAsVip(); return; }
                long remaining = getWatchCooldownRemainingMs();
                if (remaining > 0) { startWatchCooldown(dialog, watch, watchText); return; }
                if (waitingForRewardedAd || showingRewardedAd) return;
                waitingForRewardedAd = true;
                if (!showLoadingDialog()) { failRewardedRequest("dialog"); return; }
                final long request = rewardedRequestGeneration;
                scheduleRewardedTimeout(request);
                if (!isSdkInitialized) initialize(() -> { if (request == rewardedRequestGeneration && waitingForRewardedAd) beginRewardedLoad(); });
                else beginRewardedLoad();
            });
            dialog.setOnDismissListener(d -> cancelWatchCooldown());
            safeShowDialog(dialog);
            if (getWatchCooldownRemainingMs() > 0) startWatchCooldown(dialog, watch, watchText);
        });
    }

    public void showRewardedAd(OnDownloadReadyListener listener) {
        if (pendingUrl == null || pendingUrl.isEmpty()) return;
        pendingDownloadListener = listener;
        if (waitingForRewardedAd || showingRewardedAd) return;
        waitingForRewardedAd = true;
        final long request = ++rewardedRequestGeneration;
        if (!showLoadingDialog()) { failRewardedRequest("dialog"); return; }
        scheduleRewardedTimeout(request);
        if (!isSdkInitialized) initialize(() -> { if (request == rewardedRequestGeneration && waitingForRewardedAd) beginRewardedLoad(); });
        else beginRewardedLoad();
    }

    private void beginRewardedLoad() {
        if (!waitingForRewardedAd || SubscriptionManager.getInstance().isProActive()) { if (SubscriptionManager.getInstance().isProActive()) finishAsVip(); return; }
        if (!isSdkInitialized) { initialize(this::beginRewardedLoad); return; }
        if (rewardedAd == null) createAdObjects();
        if (rewardedAd == null) { failRewardedRequest("object"); return; }
        if (isRewardedLoaded && rewardedAd.isAdReady()) { showLoadedRewardedAd(); return; }
        if (isRewardedLoading) return;
        isRewardedLoading = true;
        try { rewardedAd.loadAd(); }
        catch (RuntimeException e) { android.util.Log.e(TAG, "Rewarded load threw", e); failRewardedRequest("load"); }
    }

    private void showLoadedRewardedAd() {
        if (!waitingForRewardedAd || !isRewardedLoaded || rewardedAd == null) return;
        Activity owner = getActivity();
        if (!isActivityValid() || owner == null || !activityResumed || SubscriptionManager.getInstance().isProActive()) { invalidateCurrentRequest(); dismissLoadingDialog(); dismissCurrentPrompt(); return; }
        LevelPlayRewardedAd ad = rewardedAd;
        final long request = rewardedRequestGeneration;
        if (!ad.isAdReady()) { failRewardedRequest("not-ready"); return; }
        try {
            waitingForRewardedAd = false;
            showingRewardedAd = true;
            rewardEarned = false;
            rewardedAdClosed = false;
            actionDispatched = false;
            cancelRewardedTimeout();
            dismissCurrentPrompt();
            ad.showAd(owner);
        } catch (RuntimeException e) {
            android.util.Log.e(TAG, "Rewarded show threw", e);
            if (request == rewardedRequestGeneration) failRewardedRequest("display");
        }
    }

    private void maybeFinishRewardedRequest() {
        if (rewardEarned && rewardedAdClosed) { deliverRewardedDownload(); return; }
        if (rewardedAdClosed && !rewardEarned && rewardGraceRunnable == null) {
            final long request = rewardedRequestGeneration;
            rewardGraceRunnable = () -> {
                rewardGraceRunnable = null;
                if (request != rewardedRequestGeneration || actionDispatched || rewardEarned) return;
                clearRewardedState(); dismissLoadingDialog(); dismissCurrentPrompt();
                pendingUrl = ""; pendingOwnerRef.clear(); pendingDownloadListener = null;
            };
            handler.postDelayed(rewardGraceRunnable, REWARD_CALLBACK_GRACE_MS);
        }
    }

    private void deliverRewardedDownload() {
        if (actionDispatched || !rewardEarned || !rewardedAdClosed) return;
        actionDispatched = true;
        String url = pendingUrl; OnDownloadReadyListener callback = pendingDownloadListener;
        long request = rewardedRequestGeneration; Activity owner = pendingOwnerRef.get();
        dismissLoadingDialog(); dismissCurrentPrompt(); clearRewardedState();
        pendingUrl = ""; pendingOwnerRef.clear(); pendingDownloadListener = null;
        handler.post(() -> { if (request == rewardedRequestGeneration && owner != null && owner == getActivity() && isActivityValid()) deliverDownload(callback, url); });
    }

    private void failRewardedRequest(String cause) {
        if (!waitingForRewardedAd && !showingRewardedAd) return;
        android.util.Log.w(TAG, "Rewarded request unavailable (" + cause + "); applying temporary download fallback");
        lastRewardedFailAtMs = System.currentTimeMillis();
        String url = pendingUrl; OnDownloadReadyListener callback = pendingDownloadListener;
        Activity owner = pendingOwnerRef.get();
        LevelPlayRewardedAd failedAd = rewardedAd;
        rewardedAd = null;
        if (failedAd != null) { try { failedAd.destroyAd(); } catch (RuntimeException ignored) { } }
        invalidateCurrentRequest(); dismissLoadingDialog(); dismissCurrentPrompt();
        if (ALLOW_DIRECT_DOWNLOAD_WHEN_AD_UNAVAILABLE && owner != null && owner == getActivity() && isActivityValid()) deliverDownload(callback, url);
    }

    private void finishAsVip() {
        String url = pendingUrl; OnDownloadReadyListener callback = pendingDownloadListener;
        Activity owner = pendingOwnerRef.get();
        invalidateCurrentRequest(); dismissLoadingDialog(); dismissCurrentPrompt();
        if (!url.isEmpty() && owner != null && owner == getActivity() && isActivityValid()) deliverDownload(callback, url);
    }
    private void deliverDownload(OnDownloadReadyListener callback, String url) {
        if (url == null || url.trim().isEmpty()) return;
        try { if (callback != null) callback.onDownloadReady(url); else openDownloadUrl(url); }
        catch (RuntimeException e) { android.util.Log.e(TAG, "Authorized download action failed", e); }
    }
    private void invalidateCurrentRequest() {
        rewardedRequestGeneration++; waitingForRewardedAd = false; showingRewardedAd = false;
        if (rewardGraceRunnable != null) handler.removeCallbacks(rewardGraceRunnable); rewardGraceRunnable = null;
        cancelRewardedTimeout();
        if (isRewardedLoading && rewardedAd != null) {
            LevelPlayRewardedAd staleAd = rewardedAd;
            rewardedAd = null;
            try { staleAd.destroyAd(); } catch (RuntimeException ignored) { }
        }
        isRewardedLoading = false; isRewardedLoaded = false;
        rewardEarned = false; rewardedAdClosed = false; actionDispatched = false;
        pendingUrl = ""; pendingOwnerRef.clear(); pendingDownloadListener = null;
    }
    private void clearRewardedState() {
        waitingForRewardedAd = false; showingRewardedAd = false; isRewardedLoading = false; isRewardedLoaded = false;
        rewardEarned = false; rewardedAdClosed = false;
        if (rewardGraceRunnable != null) handler.removeCallbacks(rewardGraceRunnable); rewardGraceRunnable = null;
    }
    public boolean isRewardedReady() { return !SubscriptionManager.getInstance().isProActive() && isRewardedLoaded && rewardedAd != null && rewardedAd.isAdReady(); }

    public void destroyInterstitial() {
        if (interstitialAd != null) { try { interstitialAd.destroyAd(); } catch (RuntimeException ignored) {} }
        interstitialAd = null; isInterstitialLoaded = false; isInterstitialLoading = false;
    }
    public void destroyRewarded() {
        if (rewardedAd != null) { try { rewardedAd.destroyAd(); } catch (RuntimeException ignored) {} }
        rewardedAd = null; isRewardedLoaded = false; isRewardedLoading = false;
        if (showingRewardedAd || waitingForRewardedAd) invalidateCurrentRequest();
    }

    public void loadBannerAd(FrameLayout container, ImageView placeholder) {
        runOnMain(() -> {
            if (SubscriptionManager.getInstance().isProActive()) { if (container != null) container.setVisibility(View.GONE); if (placeholder != null) placeholder.setVisibility(View.GONE); return; }
            Activity activity = getActivity(); if (!isActivityValid() || !isSdkInitialized || activity == null || container == null) return;
            if (bannerAdView != null && bannerContainer == container) return;
            destroyBanner(); bannerContainer = container; bannerPlaceholder = placeholder; bannerRetryCount = 0;
            container.setVisibility(View.VISIBLE); if (placeholder != null) placeholder.setVisibility(View.VISIBLE);
            try {
                com.unity3d.mediation.LevelPlayAdSize size = com.unity3d.mediation.LevelPlayAdSize.createCustomSize(350, 50);
                LevelPlayBannerAdView.Config.Builder builder = new LevelPlayBannerAdView.Config.Builder();
                if (size != null) builder.setAdSize(size);
                bannerAdView = new LevelPlayBannerAdView(activity, BANNER_AD_UNIT_ID, builder.build());
                LevelPlayBannerAdView current = bannerAdView;
                current.setBannerListener(new LevelPlayBannerAdViewListener() {
                    @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) { if (current == bannerAdView && !SubscriptionManager.getInstance().isProActive() && placeholder != null) placeholder.setVisibility(View.GONE); }
                    @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) {
                        if (current != bannerAdView) return;
                        if (placeholder != null) placeholder.setVisibility(View.VISIBLE);
                        android.util.Log.w(TAG, "Banner load failed: " + error.getErrorMessage());
                        if (bannerRetryCount < 2 && isActivityValid()) {
                            long delay = bannerRetryCount++ == 0 ? 60_000L : 120_000L;
                            bannerRetryRunnable = () -> { if (current == bannerAdView && !SubscriptionManager.getInstance().isProActive() && isActivityValid()) { try { current.loadAd(); } catch (RuntimeException e) { android.util.Log.w(TAG, "Banner retry failed", e); } } };
                            handler.postDelayed(bannerRetryRunnable, delay);
                        }
                    }
                    @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { }
                    @Override public void onAdDisplayFailed(@NonNull LevelPlayAdInfo info, @NonNull LevelPlayAdError error) { if (placeholder != null) placeholder.setVisibility(View.VISIBLE); }
                    @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
                    @Override public void onAdExpanded(@NonNull LevelPlayAdInfo info) { }
                    @Override public void onAdCollapsed(@NonNull LevelPlayAdInfo info) { }
                    @Override public void onAdLeftApplication(@NonNull LevelPlayAdInfo info) { }
                });
                container.addView(current);
                current.loadAd();
            } catch (RuntimeException e) { android.util.Log.e(TAG, "Banner creation/load failed", e); if (placeholder != null) placeholder.setVisibility(View.VISIBLE); }
        });
    }
    public void destroyBanner() {
        if (bannerRetryRunnable != null) { handler.removeCallbacks(bannerRetryRunnable); bannerRetryRunnable = null; }
        if (bannerContainer != null) bannerContainer.setVisibility(View.GONE);
        if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.GONE);
        if (bannerAdView != null) {
            if (bannerContainer != null) bannerContainer.removeView(bannerAdView);
            try { bannerAdView.setBannerListener(null); bannerAdView.destroy(); } catch (RuntimeException e) { android.util.Log.w(TAG, "Banner cleanup failed", e); }
        }
        bannerAdView = null; bannerContainer = null; bannerPlaceholder = null;
    }

    private Dialog createBaseGlassDialog(Activity activity, String title, String description) {
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = dialog.getWindow();
        if (window != null) { window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT)); window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT); window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); window.setDimAmount(0.75f); }
        View baseView = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null);
        dialog.setContentView(baseView);
        View border = baseView.findViewById(R.id.centerMovingBorder);
        if (border instanceof MovingBorderView) { ((MovingBorderView) border).setCornerRadius(14f); ((MovingBorderView) border).setGlowColor("#00FFFF"); ((MovingBorderView) border).setContinuousMode(true); }
        TextView tvTitle = baseView.findViewById(R.id.tvDialogTitle), tvDesc = baseView.findViewById(R.id.tvDialogDescription);
        if (tvTitle != null) { if (title == null || title.isEmpty()) tvTitle.setVisibility(View.GONE); else { tvTitle.setVisibility(View.VISIBLE); tvTitle.setText(title); } }
        if (tvDesc != null) { if (description == null || description.isEmpty()) tvDesc.setVisibility(View.GONE); else { tvDesc.setVisibility(View.VISIBLE); tvDesc.setText(description); } }
        return dialog;
    }
    private View.OnTouchListener createButtonTouchListener() { return (v,e) -> { if (e.getAction()==MotionEvent.ACTION_DOWN) v.animate().scaleX(.95f).scaleY(.95f).setDuration(100).start(); else if (e.getAction()==MotionEvent.ACTION_UP||e.getAction()==MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(150).start(); return false; }; }
    private long getWatchCooldownRemainingMs() { return lastRewardedFailAtMs <= 0 ? 0 : Math.max(0, 5_000L-(System.currentTimeMillis()-lastRewardedFailAtMs)); }
    private void startWatchCooldown(Dialog dialog, View button, TextView text) {
        cancelWatchCooldown(); long left=getWatchCooldownRemainingMs(); if(left<=0){ text.setText(tr("مـشـاهـدة","Watch Ad")); button.setEnabled(true); button.setClickable(true); button.setAlpha(1f); return; }
        button.setEnabled(false); button.setClickable(false); button.setAlpha(.55f);
        watchCooldownRunnable=new Runnable(){ public void run(){ if(dialog==null||!dialog.isShowing()){watchCooldownRunnable=null;return;} long remain=getWatchCooldownRemainingMs(); if(remain<=0){text.setText(tr("مـشـاهـدة","Watch Ad"));button.setEnabled(true);button.setClickable(true);button.setAlpha(1f);watchCooldownRunnable=null;return;} long s=(remain+999)/1000;text.setText("en".equals(currentLang)?"Watch Ad ("+s+"s)":"انتظر "+s+" ثوانٍ...");handler.postDelayed(this,Math.min(1000,remain));} };
        watchCooldownRunnable.run();
    }
    private void cancelWatchCooldown(){if(watchCooldownRunnable!=null){handler.removeCallbacks(watchCooldownRunnable);watchCooldownRunnable=null;}}

    private boolean showLoadingDialog() {
        if (SubscriptionManager.getInstance().isProActive() || !isActivityValid()) return false;
        if (adLoadingDialog != null && adLoadingDialog.isShowing()) return true;
        Activity activity=getActivity(); adLoadingDialog=createBaseGlassDialog(activity,null,tr("جاري تـحـميل الإعـــلان...","Loading ad..."));
        adLoadingDialog.setCancelable(false); adLoadingDialog.setCanceledOnTouchOutside(false);
        LinearLayout container=adLoadingDialog.findViewById(R.id.dialogDynamicContainer);
        if(container==null){safeDismissDialog(adLoadingDialog);adLoadingDialog=null;return false;}
        ProgressBar progress=new ProgressBar(activity,null,android.R.attr.progressBarStyleLarge);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams((int)(50*density),(int)(50*density));lp.topMargin=(int)(10*density);progress.setLayoutParams(lp);progress.setIndeterminate(true);
        if(progress.getIndeterminateDrawable()!=null)progress.getIndeterminateDrawable().setColorFilter(Color.parseColor("#00FFFF"),android.graphics.PorterDuff.Mode.SRC_IN);
        container.addView(progress);safeShowDialog(adLoadingDialog);isDialogLoading=adLoadingDialog.isShowing();if(isDialogLoading)loadingDialogShownAtMs=System.currentTimeMillis();return isDialogLoading;
    }
    private void scheduleRewardedTimeout(long request) {
        cancelRewardedTimeout(); rewardedTimeoutRunnable=()->{rewardedTimeoutRunnable=null;if(request==rewardedRequestGeneration&&waitingForRewardedAd)failRewardedRequest("timeout");};handler.postDelayed(rewardedTimeoutRunnable,REWARDED_WAIT_TIMEOUT_MS);
    }
    private void cancelRewardedTimeout(){if(rewardedTimeoutRunnable!=null){handler.removeCallbacks(rewardedTimeoutRunnable);rewardedTimeoutRunnable=null;}}
    private void dismissLoadingDialog(){cancelRewardedTimeout();if(adLoadingDialog!=null){safeDismissDialog(adLoadingDialog);adLoadingDialog=null;}isDialogLoading=false;}
    private void dismissCurrentPrompt(){if(currentAdDialog!=null){safeDismissDialog(currentAdDialog);currentAdDialog=null;}isShowingAdDialog=false;}
    private boolean hasActiveDownloadRequest(){return pendingUrl!=null&&!pendingUrl.isEmpty()&&(isShowingAdDialog||waitingForRewardedAd||showingRewardedAd||rewardGraceRunnable!=null);}
    private void cancelAdRequestAndDialogs(){cancelWatchCooldown();if(waitingForRewardedAd||showingRewardedAd)destroyRewarded();dismissLoadingDialog();dismissCurrentPrompt();if(adErrorDialog!=null)safeDismissDialog(adErrorDialog);adErrorDialog=null;invalidateCurrentRequest();}
    public void dismissAdDialog(){runOnMain(this::cancelAdRequestAndDialogs);}
    public boolean isShowingAdDialog(){return isShowingAdDialog;}
    public void markRewardedExternalLaunchStarted() { }
    public void onRewardedInternalActionStarted() { }
    public void onRewardedExternalLaunchFailed() { }

    public void openDownloadUrl(String url) {
        Activity activity=getActivity(); if(activity==null||!isActivityValid()||url==null||url.trim().isEmpty())return;
        try { CustomTabsIntent.Builder b=new CustomTabsIntent.Builder();b.setToolbarColor(Color.parseColor("#012638"));b.setSecondaryToolbarColor(Color.parseColor("#03330C"));b.setStartAnimations(activity,android.R.anim.fade_in,android.R.anim.fade_out);b.setExitAnimations(activity,android.R.anim.fade_in,android.R.anim.fade_out);b.build().launchUrl(activity,Uri.parse(url)); }
        catch(Exception e){try{activity.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}catch(Exception ex){Toast.makeText(activity,tr("خطأ في فتح رابط التحميل","Error opening download link"),Toast.LENGTH_SHORT).show();}}
    }

    private void registerActivityLifecycleCallbacks(Application app) {
        activityCallbacks=new Application.ActivityLifecycleCallbacks(){
            @Override public void onActivityCreated(Activity a,android.os.Bundle b){}
            @Override public void onActivityStarted(Activity a){}
            @Override public void onActivityResumed(Activity a){if(a==getActivity())activityResumed=true;}
            @Override public void onActivityPaused(Activity a){if(a==getActivity())activityResumed=false;}
            @Override public void onActivityStopped(Activity a){}
            @Override public void onActivitySaveInstanceState(Activity a,android.os.Bundle b){}
            @Override public void onActivityDestroyed(Activity a){if(a==getActivity()){runOnMain(()->{if(a!=getActivity())return;activityResumed=false;cancelWatchCooldown();if(waitingForRewardedAd||showingRewardedAd)destroyRewarded();dismissLoadingDialog();dismissCurrentPrompt();activityRef=new WeakReference<>(null);});}}
        };
        app.registerActivityLifecycleCallbacks(activityCallbacks);
    }
    public void onResume() { Activity a=getActivity(); if(a!=null&&!a.isFinishing()&&!a.isDestroyed())activityResumed=true; }
    public void onDestroy() { runOnMain(()->{cancelWatchCooldown();if(waitingForRewardedAd||showingRewardedAd)destroyRewarded();dismissLoadingDialog();dismissCurrentPrompt();activityResumed=false;}); }
    private void destroyAll() {
        destroyBanner();destroyInterstitial();destroyRewarded();cancelAdRequestAndDialogs();handler.removeCallbacksAndMessages(null);
        SubscriptionManager.getInstance().removeStatusListener(subscriptionListener);
        if(application!=null&&activityCallbacks!=null){application.unregisterActivityLifecycleCallbacks(activityCallbacks);activityCallbacks=null;}
        isSdkInitialized=false;isInitializing=false;subscriptionGatePending=false;pendingInitTasks.clear();
    }
    private boolean isActivityValid(){Activity a=getActivity();return a!=null&&!a.isFinishing()&&!a.isDestroyed();}
    private void safeShowDialog(Dialog d){try{if(isActivityValid()&&activityResumed&&d!=null&&!d.isShowing())d.show();}catch(RuntimeException e){android.util.Log.w(TAG,"Dialog show failed",e);}}
    private void safeDismissDialog(Dialog d){try{if(d!=null&&d.isShowing())d.dismiss();}catch(RuntimeException e){android.util.Log.w(TAG,"Dialog dismiss failed",e);}}
}
