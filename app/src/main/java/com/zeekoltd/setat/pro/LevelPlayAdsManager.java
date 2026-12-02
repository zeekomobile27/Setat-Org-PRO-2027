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
import android.os.SystemClock;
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
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import com.unity3d.mediation.LevelPlay;
import com.unity3d.mediation.LevelPlayAdError;
import com.unity3d.mediation.LevelPlayAdInfo;
import com.unity3d.mediation.banner.LevelPlayBannerAdView;
import com.unity3d.mediation.banner.LevelPlayBannerAdViewListener;
import com.unity3d.mediation.LevelPlayConfiguration;
import com.unity3d.mediation.LevelPlayInitError;
import com.unity3d.mediation.LevelPlayInitListener;
import com.unity3d.mediation.LevelPlayInitRequest;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAd;
import com.unity3d.mediation.interstitial.LevelPlayInterstitialAdListener;
import com.unity3d.mediation.LevelPlayPrivacySettings;
import com.unity3d.mediation.rewarded.LevelPlayReward;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAd;
import com.unity3d.mediation.rewarded.LevelPlayRewardedAdListener;
import com.unity3d.mediation.LevelPlayAdSize;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** Central LevelPlay manager. Unity Ads is loaded and mediated only by LevelPlay. */
public final class LevelPlayAdsManager {
    public static final String APP_KEY = "29ff4af55";
    public static final String REWARDED_AD_UNIT_ID = "bz22xzj78c5p5441";
    public static final String INTERSTITIAL_AD_UNIT_ID = "1q3kv490738peenh";
    public static final String BANNER_AD_UNIT_ID = "tsucq7xh5mzxpnl7";

    private static final long REWARDED_TIMEOUT_MS = 15_000L;
    private static final int MAX_INIT_RETRIES = 2;
    private static final long[] INIT_RETRY_DELAYS_MS = {2_000L, 8_000L};
    private static volatile boolean sdkInitialized;
    private static LevelPlayAdsManager instance;

    public interface OnAdsInitializedListener { void onInitialized(); }
    public interface OnRewardEarnedListener { void onRewardEarned(String pendingUrl); }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayList<Runnable> initCallbacks = new ArrayList<>();
    private WeakReference<Activity> activityRef;
    private Application application;
    private Application.ActivityLifecycleCallbacks lifecycleCallbacks;
    private final SubscriptionManager.StatusListener subscriptionListener = this::onSubscriptionChanged;
    private final float density;
    private String currentLang = "ar";
    private boolean initializing;
    private boolean initRequested;
    private int initAttempt;
    private long initGeneration;

    private LevelPlayInterstitialAd interstitialAd;
    private boolean interstitialLoading;
    private Runnable interstitialCloseCallback;
    private Runnable interstitialActuallyClosedCallback;

    private LevelPlayRewardedAd rewardedAd;
    private boolean rewardedLoading;
    private boolean rewardedShowing;
    private boolean waitingForRewarded;
    private boolean rewardEarned;
    private boolean rewardClosed;
    private boolean rewardDelivered;
    private long rewardGeneration;
    private String pendingUrl = "";
    private OnRewardEarnedListener pendingRewardListener;
    private Runnable rewardedTimeout;
    private Runnable lateRewardTimeout;
    private Dialog requestDialog;
    private Dialog loadingDialog;
    private Dialog errorDialog;
    private boolean requestDialogVisible;
    private long lastRewardedFailureAt;
    private Runnable cooldownRunnable;

    private LevelPlayBannerAdView bannerAd;
    private FrameLayout bannerContainer;
    private ImageView bannerPlaceholder;
    private boolean bannerRequested;
    private boolean bannerHasAd;
    private int bannerRetries;
    private Runnable bannerRetry;
    private static final int MAX_BANNER_RETRIES = 2;

    private LevelPlayAdsManager(Activity activity) {
        activityRef = new WeakReference<>(activity);
        density = activity.getResources().getDisplayMetrics().density;
        application = activity.getApplication();
        registerLifecycleCallbacks();
        SubscriptionManager.getInstance().addStatusListener(subscriptionListener);
    }

    public static synchronized LevelPlayAdsManager getInstance(Activity activity) {
        if (instance == null) instance = new LevelPlayAdsManager(activity);
        else if (instance.getActivity() != activity) {
            instance.cancelActivityBoundWork();
            instance.activityRef = new WeakReference<>(activity);
            instance.application = activity.getApplication();
        }
        return instance;
    }

    public static synchronized boolean isInitialized() { return sdkInitialized; }

    public static synchronized void destroyInstance() {
        if (instance != null) {
            instance.destroyAll();
            instance = null;
        }
    }

    public static void onConsentChanged(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean accepted = AdsConsentManager.isAccepted(activity);
        try { LevelPlayPrivacySettings.setGDPRConsent(accepted); }
        catch (RuntimeException ignored) { }
        LevelPlayAdsManager manager;
        synchronized (LevelPlayAdsManager.class) { manager = instance; }
        if (manager == null) return;
        if (!accepted) {
            manager.cancelAllAdWork();
            manager.destroyBanner();
        } else if (SubscriptionManager.getInstance().isStatusResolved()
                && !SubscriptionManager.getInstance().isProActive()) {
            manager.initialize(null);
            manager.resumeBanner();
        }
    }

    public void setCurrentLanguage(String language) { if (language != null) currentLang = language; }
    public String getCurrentLanguage() { return currentLang; }
    public Activity getActivity() { return activityRef == null ? null : activityRef.get(); }

    private boolean valid(Activity a) { return a != null && !a.isFinishing() && !a.isDestroyed(); }
    private boolean resumed(Activity a) {
        return valid(a) && a instanceof LifecycleOwner
                && ((LifecycleOwner) a).getLifecycle().getCurrentState() == Lifecycle.State.RESUMED;
    }
    private boolean adsAllowed() {
        Activity a = getActivity();
        return valid(a) && AdsConsentManager.isAccepted(a)
                && SubscriptionManager.getInstance().isStatusResolved()
                && !SubscriptionManager.getInstance().isProActive();
    }

    public void initialize(OnAdsInitializedListener listener) {
        if (listener != null) initCallbacks.add(listener::onInitialized);
        Activity owner = getActivity();
        if (!valid(owner)) { initCallbacks.clear(); return; }
        if (SubscriptionManager.getInstance().isProActive()
                || !SubscriptionManager.getInstance().isStatusResolved()
                || !AdsConsentManager.isAccepted(owner)) {
            if (!AdsConsentManager.isAccepted(owner)) initCallbacks.clear();
            return;
        }
        initRequested = true;
        if (sdkInitialized) { runInitCallbacks(); return; }
        if (initializing) return;
        beginInitialization(++initGeneration);
    }

    private void beginInitialization(long generation) {
        Activity owner = getActivity();
        if (generation != initGeneration || !adsAllowed() || !valid(owner)) return;
        initializing = true;
        try {
            // Only an explicit, current app privacy choice is forwarded. UNKNOWN never becomes consent.
            LevelPlayPrivacySettings.setGDPRConsent(AdsConsentManager.isAccepted(owner));
            LevelPlayInitRequest request = new LevelPlayInitRequest.Builder(APP_KEY).build();
            LevelPlay.init(owner.getApplicationContext(), request, new LevelPlayInitListener() {
                @Override public void onInitFailed(@NonNull LevelPlayInitError error) {
                    main.post(() -> {
                        if (generation != initGeneration) return;
                        initializing = false;
                        if (!adsAllowed()) { initCallbacks.clear(); return; }
                        if (initAttempt < MAX_INIT_RETRIES) {
                            long delay = INIT_RETRY_DELAYS_MS[Math.min(initAttempt, INIT_RETRY_DELAYS_MS.length - 1)];
                            initAttempt++;
                            main.postDelayed(() -> beginInitialization(generation), delay);
                        } else initCallbacks.clear();
                    });
                }
                @Override public void onInitSuccess(@NonNull LevelPlayConfiguration configuration) {
                    main.post(() -> {
                        sdkInitialized = true;
                        initializing = false;
                        if (generation != initGeneration || !adsAllowed()) return;
                        initAttempt = 0;
                        createFullscreenAds();
                        runInitCallbacks();
                        if (bannerRequested) resumeBanner();
                    });
                }
            });
        } catch (RuntimeException | LinkageError error) {
            initializing = false;
            if (initAttempt < MAX_INIT_RETRIES && adsAllowed()) {
                long delay = INIT_RETRY_DELAYS_MS[Math.min(initAttempt, INIT_RETRY_DELAYS_MS.length - 1)];
                initAttempt++;
                main.postDelayed(() -> beginInitialization(generation), delay);
            } else initCallbacks.clear();
        }
    }

    private void runInitCallbacks() {
        if (!sdkInitialized || !adsAllowed()) return;
        ArrayList<Runnable> callbacks = new ArrayList<>(initCallbacks);
        initCallbacks.clear();
        for (Runnable callback : callbacks) {
            if (!adsAllowed()) break;
            try { callback.run(); } catch (RuntimeException ignored) { }
        }
    }

    private void createFullscreenAds() {
        if (!sdkInitialized || !adsAllowed() || interstitialAd != null) return;
        interstitialAd = new LevelPlayInterstitialAd(INTERSTITIAL_AD_UNIT_ID);
        interstitialAd.setListener(new LevelPlayInterstitialAdListener() {
            @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) { interstitialLoading = false; }
            @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) { interstitialLoading = false; }
            @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdDisplayFailed(@NonNull LevelPlayAdError error, @NonNull LevelPlayAdInfo info) { finishInterstitial(false); }
            @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdClosed(@NonNull LevelPlayAdInfo info) { finishInterstitial(true); }
            @Override public void onAdInfoChanged(@NonNull LevelPlayAdInfo info) { }
        });
    }

    private void createRewardedAdForRequest(long generation) {
        final LevelPlayRewardedAd ad = new LevelPlayRewardedAd(REWARDED_AD_UNIT_ID);
        rewardedAd = ad;
        ad.setListener(new LevelPlayRewardedAdListener() {
            private boolean current() {
                return rewardedAd == ad && generation == rewardGeneration && waitingForRewarded;
            }
            @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (!current() || !rewardedLoading || !adsAllowed()) return;
                    rewardedLoading = false;
                    cancelRewardedTimeout();
                    if (resumed(getActivity())) showRewarded();
                });
            }
            @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) {
                main.post(() -> { if (current()) handleRewardedLoadFailure(error); });
            }
            @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (!current() || !adsAllowed()) return;
                    rewardedShowing = true;
                    dismissLoadingDialog();
                    dismissRequestDialog();
                });
            }
            @Override public void onAdDisplayFailed(@NonNull LevelPlayAdError error, @NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (!current()) return;
                    lastRewardedFailureAt = System.currentTimeMillis();
                    finishRewardedWithoutGrant(true);
                });
            }
            @Override public void onAdRewarded(@NonNull LevelPlayReward reward, @NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (!current() || rewardDelivered || !adsAllowed()) return;
                    rewardEarned = true;
                    maybeDeliverReward();
                });
            }
            @Override public void onAdClosed(@NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (!current() || !rewardedShowing) return;
                    rewardedShowing = false;
                    rewardClosed = true;
                    dismissLoadingDialog();
                    dismissRequestDialog();
                    if (rewardEarned) maybeDeliverReward();
                    else {
                        lateRewardTimeout = () -> {
                            if (current() && rewardClosed && !rewardEarned) finishRewardedWithoutGrant(false);
                        };
                        main.postDelayed(lateRewardTimeout, 3_000L);
                    }
                });
            }
            @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdInfoChanged(@NonNull LevelPlayAdInfo info) { }
        });
    }

    public boolean isInterstitialLoading() { return adsAllowed() && interstitialLoading; }
    public boolean isInterstitialReady() {
        return adsAllowed() && interstitialAd != null && interstitialAd.isAdReady();
    }
    public void loadInterstitialAdSilent() {
        if (!adsAllowed()) return;
        if (!sdkInitialized) { initialize(this::loadInterstitialAdSilent); return; }
        createFullscreenAds();
        if (interstitialAd == null || interstitialLoading || interstitialAd.isAdReady()) return;
        if (!resumed(getActivity())) return;
        interstitialLoading = true;
        try { interstitialAd.loadAd(); } catch (RuntimeException | LinkageError ignored) { interstitialLoading = false; }
    }

    public void showInterstitialAd(Runnable onClosed) { showInterstitialAd(onClosed, null); }
    public void showInterstitialAd(Runnable onClosed, @Nullable Runnable actuallyClosed) {
        Activity owner = getActivity();
        if (!adsAllowed() || !resumed(owner) || rewardedShowing || !isInterstitialReady()) {
            if (onClosed != null) onClosed.run();
            return;
        }
        interstitialCloseCallback = onClosed;
        interstitialActuallyClosedCallback = actuallyClosed;
        try { interstitialAd.showAd(owner); }
        catch (RuntimeException | LinkageError ignored) { finishInterstitial(false); }
    }
    private void finishInterstitial(boolean closed) {
        Runnable closedCallback = interstitialCloseCallback;
        Runnable actuallyClosedCallback = interstitialActuallyClosedCallback;
        interstitialCloseCallback = null;
        interstitialActuallyClosedCallback = null;
        if (closed && actuallyClosedCallback != null && adsAllowed()) actuallyClosedCallback.run();
        if (closedCallback != null) closedCallback.run();
        if (closed && adsAllowed()) main.postDelayed(this::loadInterstitialAdSilent, 500L);
    }

    public boolean isRewardedReady() { return adsAllowed() && rewardedAd != null && rewardedAd.isAdReady(); }
    public void showRewardedAd(OnRewardEarnedListener listener) {
        Activity owner = getActivity();
        if (!adsAllowed() || !resumed(owner) || waitingForRewarded || rewardedShowing) return;
        pendingRewardListener = listener;
        waitingForRewarded = true;
        rewardEarned = false;
        rewardClosed = false;
        rewardDelivered = false;
        rewardGeneration++;
        if (!showLoadingDialog()) { resetRewardedFlow(); return; }
        if (!sdkInitialized) { initialize(this::requestRewardedLoad); }
        else requestRewardedLoad();
        rewardedTimeout = () -> {
            if (!waitingForRewarded || rewardedShowing || rewardEarned) return;
            // A timeout never authorizes content access; invalidate any later callback.
            rewardGeneration++;
            lastRewardedFailureAt = System.currentTimeMillis();
            finishRewardedWithoutGrant(true, true);
        };
        main.postDelayed(rewardedTimeout, REWARDED_TIMEOUT_MS);
    }

    private void requestRewardedLoad() {
        if (!adsAllowed() || !waitingForRewarded || !sdkInitialized) return;
        createFullscreenAds();
        Activity owner = getActivity();
        if (!resumed(owner)) return;
        long generation = rewardGeneration;
        createRewardedAdForRequest(generation);
        rewardedLoading = true;
        try { rewardedAd.loadAd(); }
        catch (RuntimeException | LinkageError ignored) {
            rewardedLoading = false;
            lastRewardedFailureAt = System.currentTimeMillis();
            finishRewardedWithoutGrant(true);
        }
    }

    private void showRewarded() {
        Activity owner = getActivity();
        if (!adsAllowed() || !waitingForRewarded || !resumed(owner) || rewardedAd == null || !rewardedAd.isAdReady()) return;
        cancelRewardedTimeout();
        rewardedShowing = true;
        try { rewardedAd.showAd(owner); }
        catch (RuntimeException | LinkageError ignored) {
            lastRewardedFailureAt = System.currentTimeMillis();
            finishRewardedWithoutGrant(true);
        }
    }

    private void handleRewardedLoadFailure(LevelPlayAdError error) {
        if (!waitingForRewarded || !rewardedLoading) return;
        rewardedLoading = false;
        lastRewardedFailureAt = System.currentTimeMillis();
        cancelRewardedTimeout();
        // LevelPlay load error 509 is the documented mediation No Fill result.
        // No other load code, and no display error, can trigger a download.
        if (error != null && error.getErrorCode() == 509 && adsAllowed() && resumed(getActivity())) {
            completeNoFillDownload();
        } else finishRewardedWithoutGrant(true);
    }

    private void completeNoFillDownload() {
        if (!waitingForRewarded || rewardDelivered || !adsAllowed() || !resumed(getActivity())) return;
        String url = pendingUrl;
        OnRewardEarnedListener listener = pendingRewardListener;
        if (TextUtils.isEmpty(url)) { finishRewardedWithoutGrant(false); return; }
        rewardDelivered = true;
        waitingForRewarded = false;
        rewardGeneration++;
        dismissLoadingDialog();
        dismissRequestDialog();
        if (listener != null) listener.onRewardEarned(url); else openDownloadUrl(url);
        resetRewardedFlow();
    }

    private void maybeDeliverReward() {
        if (!waitingForRewarded || !rewardEarned || !rewardClosed || rewardDelivered || !adsAllowed()) return;
        if (lateRewardTimeout != null) { main.removeCallbacks(lateRewardTimeout); lateRewardTimeout = null; }
        Activity owner = getActivity();
        if (!resumed(owner) || TextUtils.isEmpty(pendingUrl)) return;
        rewardDelivered = true;
        String url = pendingUrl;
        OnRewardEarnedListener listener = pendingRewardListener;
        waitingForRewarded = false;
        dismissLoadingDialog();
        dismissRequestDialog();
        // The user gets one chance, only after both official callbacks and foreground return.
        if (listener != null) listener.onRewardEarned(url); else openDownloadUrl(url);
        resetRewardedFlow();
    }

    private void finishRewardedWithoutGrant(boolean showError) {
        finishRewardedWithoutGrant(showError, false);
    }

    private void finishRewardedWithoutGrant(boolean showError, boolean timedOut) {
        if (!waitingForRewarded) return;
        rewardGeneration++;
        waitingForRewarded = false;
        rewardedLoading = false;
        rewardedShowing = false;
        LevelPlayRewardedAd oldAd = rewardedAd;
        rewardedAd = null;
        if (oldAd != null) { try { oldAd.setListener(null); } catch (RuntimeException ignored) { } }
        cancelRewardedTimeout();
        if (lateRewardTimeout != null) { main.removeCallbacks(lateRewardTimeout); lateRewardTimeout = null; }
        dismissLoadingDialog();
        dismissRequestDialog();
        if (showError && resumed(getActivity()) && adsAllowed()) showAdLoadErrorDialog(timedOut);
        pendingRewardListener = null;
        pendingUrl = "";
    }

    private void resetRewardedFlow() {
        LevelPlayRewardedAd oldAd = rewardedAd;
        rewardedAd = null;
        if (oldAd != null) { try { oldAd.setListener(null); } catch (RuntimeException ignored) { } }
        waitingForRewarded = false;
        rewardedLoading = false;
        rewardedShowing = false;
        rewardEarned = false;
        rewardClosed = false;
        rewardDelivered = false;
        pendingRewardListener = null;
        pendingUrl = "";
    }

    public void markRewardedExternalLaunchStarted() { }
    public void onRewardedInternalActionStarted() { }
    public void onRewardedExternalLaunchFailed() { }

    public void showAdDialog(String url, OnRewardEarnedListener listener) {
        Activity owner = getActivity();
        if (SubscriptionManager.getInstance().isProActive()) {
            if (listener != null) listener.onRewardEarned(url == null ? "" : url);
            else openDownloadUrl(url);
            return;
        }
        if (!resumed(owner) || requestDialogVisible || waitingForRewarded || rewardedShowing) return;
        if (!AdsConsentManager.isAccepted(owner)) {
            showPrivacyRequiredDialog(url, listener);
            return;
        }
        pendingUrl = url == null ? "" : url;
        pendingRewardListener = listener;
        rewardGeneration++;
        requestDialogVisible = true;
        Dialog dialog = createBaseGlassDialog(owner, null,
                tr("للتحميل يجب عليك مشاهدة إعلان قصير.هل تريد الاستمرار والتحميل؟",
                   "To download, you must watch a short ad.Do you want to continue and download?"));
        requestDialog = dialog;
        dialog.setCancelable(false);
        LinearLayout content = dialog.findViewById(R.id.dialogDynamicContainer);
        if (content == null) { requestDialogVisible = false; return; }
        View watch = addDialogButton(owner, content, tr("مـشـاهـدة", "Watch Ad"));
        TextView label = watch.findViewById(R.id.tvButtonText);
        View cancel = addDialogButton(owner, content, tr("إلـغـاء", "Cancel"));
        watch.setOnTouchListener(buttonTouchListener());
        cancel.setOnTouchListener(buttonTouchListener());
        watch.setOnClickListener(v -> {
            long left = Math.max(0L, 5_000L - (System.currentTimeMillis() - lastRewardedFailureAt));
            if (lastRewardedFailureAt > 0L && left > 0L) { startCooldown(dialog, watch, label); return; }
            showRewardedAd(listener);
        });
        cancel.setOnClickListener(v -> cancelRewardedRequest());
        dialog.setOnDismissListener(d -> { if (cooldownRunnable != null) main.removeCallbacks(cooldownRunnable); });
        safeShowDialog(dialog);
    }

    private void showPrivacyRequiredDialog(String url, OnRewardEarnedListener listener) {
        Activity owner = getActivity();
        if (!valid(owner)) return;
        Dialog dialog = createBaseGlassDialog(owner, null, tr(
                "إعلانات المكافأة غير متاحة بسبب اختيارك لخصوصية الإعلانات. يمكنك مراجعة اختيارك أو استخدام خيارات VIP.",
                "Rewarded ads are unavailable because of your advertising privacy choice. Review your choice or use VIP options."));
        LinearLayout content = dialog.findViewById(R.id.dialogDynamicContainer);
        if (content == null) return;
        addDialogButton(owner, content, tr("مراجعة خيارات الخصوصية", "Review privacy choices")).setOnClickListener(v -> {
            safeDismiss(dialog);
            AdsConsentManager.showDialog(owner, currentLang, () -> {
                if (AdsConsentManager.isAccepted(owner)) showAdDialog(url, listener);
            });
        });
        addDialogButton(owner, content, tr("خيارات VIP", "VIP options")).setOnClickListener(v -> {
            safeDismiss(dialog); SubscriptionDialogHelper.show(owner, currentLang);
        });
        addDialogButton(owner, content, tr("إغلاق", "Close")).setOnClickListener(v -> safeDismiss(dialog));
        safeShowDialog(dialog);
    }

    private boolean showLoadingDialog() {
        Activity owner = getActivity();
        if (!adsAllowed() || !resumed(owner)) return false;
        loadingDialog = createBaseGlassDialog(owner, null, tr("جاري تـحـميل الإعـــلان...", "Loading ad..."));
        loadingDialog.setCancelable(false);
        LinearLayout content = loadingDialog.findViewById(R.id.dialogDynamicContainer);
        if (content == null) return false;
        ProgressBar progress = new ProgressBar(owner, null, android.R.attr.progressBarStyleLarge);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams((int)(50 * density), (int)(50 * density));
        params.topMargin = (int)(10 * density);
        progress.setLayoutParams(params);
        if (progress.getIndeterminateDrawable() != null) progress.getIndeterminateDrawable()
                .setColorFilter(Color.parseColor("#00FFFF"), android.graphics.PorterDuff.Mode.SRC_IN);
        content.addView(progress);
        safeShowDialog(loadingDialog);
        return loadingDialog.isShowing();
    }

    private void showAdLoadErrorDialog(boolean timedOut) {
        Activity owner = getActivity();
        if (!adsAllowed() || !resumed(owner) || errorDialog != null && errorDialog.isShowing()) return;
        Dialog dialog = createBaseGlassDialog(owner, null,
                tr(timedOut ? "الإنترنت الخاص بك ضعيف جداً، فشل تحميل الإعلان." : "لا يتوفر إعلان حالياً، حاول مرة أخرى.",
                   timedOut ? "Your internet connection is very weak. The ad failed to load." : "No ad is available right now. Please try again."));
        errorDialog = dialog;
        LinearLayout content = dialog.findViewById(R.id.dialogDynamicContainer);
        if (content == null) return;
        addDialogButton(owner, content, tr("موافق", "OK")).setOnClickListener(v -> {
            safeDismiss(dialog); errorDialog = null; dismissRequestDialog();
        });
        View vip = addDialogButton(owner, content, tr("إزالة الإعلانات والتحميل فوراً 👑", "Remove Ads & Download Now 👑"));
        TextView vipText = vip.findViewById(R.id.tvButtonText);
        if (vipText != null) {
            vipText.setTextColor(Color.parseColor("#FFD700"));
            vipText.setTextSize(13f);
            vipText.setSingleLine(true);
            vipText.setEllipsize(TextUtils.TruncateAt.END);
        }
        View capsule = vip.findViewById(R.id.blurButtonContainer);
        if (capsule != null && capsule.getLayoutParams() != null) {
            ViewGroup.LayoutParams lp = capsule.getLayoutParams();
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            capsule.setLayoutParams(lp);
        }
        vip.setOnClickListener(v -> { safeDismiss(dialog); errorDialog = null; dismissRequestDialog(); SubscriptionDialogHelper.show(owner, currentLang); });
        safeShowDialog(dialog);
    }

    private void startCooldown(Dialog dialog, View button, TextView text) {
        if (cooldownRunnable != null) main.removeCallbacks(cooldownRunnable);
        Runnable[] task = new Runnable[1];
        task[0] = () -> {
            if (!dialog.isShowing()) return;
            long left = Math.max(0L, 5_000L - (System.currentTimeMillis() - lastRewardedFailureAt));
            if (left == 0) { text.setText(tr("مـشـاهـدة", "Watch Ad")); button.setEnabled(true); button.setAlpha(1f); return; }
            button.setEnabled(false); button.setAlpha(.55f);
            text.setText("en".equals(currentLang) ? "Watch Ad (" + ((left + 999)/1000) + "s)" : "انتظر " + ((left + 999)/1000) + " ثوانٍ...");
            main.postDelayed(task[0], Math.min(1000L, left));
        };
        task[0].run(); cooldownRunnable = task[0];
    }

    private void cancelRewardedRequest() {
        rewardGeneration++;
        cancelRewardedTimeout();
        if (lateRewardTimeout != null) main.removeCallbacks(lateRewardTimeout);
        dismissLoadingDialog(); dismissRequestDialog();
        if (errorDialog != null) safeDismiss(errorDialog);
        errorDialog = null;
        resetRewardedFlow();
    }

    private void cancelRewardedTimeout() {
        if (rewardedTimeout != null) { main.removeCallbacks(rewardedTimeout); rewardedTimeout = null; }
    }
    private void dismissLoadingDialog() { if (loadingDialog != null) safeDismiss(loadingDialog); loadingDialog = null; }
    private void dismissRequestDialog() { if (requestDialog != null) safeDismiss(requestDialog); requestDialog = null; requestDialogVisible = false; }

    public boolean isShowingAdDialog() { return requestDialogVisible || waitingForRewarded || rewardedShowing; }
    public void dismissAdDialog() { cancelRewardedRequest(); }

    public void openDownloadUrl(String url) {
        Activity owner = getActivity();
        if (!valid(owner) || !resumed(owner) || TextUtils.isEmpty(url)) return;
        try {
            CustomTabsIntent tabs = new CustomTabsIntent.Builder().setToolbarColor(Color.parseColor("#012638"))
                    .setSecondaryToolbarColor(Color.parseColor("#03330C"))
                    .setStartAnimations(owner, android.R.anim.fade_in, android.R.anim.fade_out)
                    .setExitAnimations(owner, android.R.anim.fade_in, android.R.anim.fade_out).build();
            tabs.launchUrl(owner, Uri.parse(url));
        } catch (Exception error) {
            try { owner.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
            catch (Exception ignored) { Toast.makeText(owner, tr("خطأ في فتح رابط التحميل", "Error opening download link"), Toast.LENGTH_SHORT).show(); }
        }
    }

    public void loadBannerAd(FrameLayout container, ImageView placeholder) {
        if (container == null || placeholder == null || !adsAllowed()) return;
        bannerContainer = container;
        bannerPlaceholder = placeholder;
        bannerRequested = true;
        if (!sdkInitialized) { initialize(this::resumeBanner); return; }
        resumeBanner();
    }

    private void resumeBanner() {
        Activity owner = getActivity();
        if (!bannerRequested || !sdkInitialized || !adsAllowed() || !resumed(owner)
                || bannerContainer == null || bannerPlaceholder == null) return;
        if (bannerAd != null) {
            bannerAd.setVisibility(View.VISIBLE);
            bannerAd.resumeAutoRefresh();
            bannerContainer.setVisibility(View.VISIBLE);
            if (!bannerAd.isShown()) bannerPlaceholder.setVisibility(View.VISIBLE);
            return;
        }
        LevelPlayAdSize size = LevelPlayAdSize.BANNER;
        LevelPlayBannerAdView.Config config = new LevelPlayBannerAdView.Config.Builder().setAdSize(size).build();
        LevelPlayBannerAdView view;
        try { view = new LevelPlayBannerAdView(owner, BANNER_AD_UNIT_ID, config); }
        catch (RuntimeException | LinkageError ignored) { showBannerPlaceholder(); scheduleBannerRetry(); return; }
        bannerAd = view;
        bannerPlaceholder.setVisibility(View.VISIBLE);
        bannerContainer.setVisibility(View.VISIBLE);
        // Preserve the existing 350x50dp slot and zeeko15 placeholder without scaling the creative.
        if (bannerPlaceholder.getParent() == bannerContainer) bannerContainer.removeView(bannerPlaceholder);
        bannerContainer.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER));
        bannerContainer.addView(bannerPlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        view.setBannerListener(new LevelPlayBannerAdViewListener() {
            @Override public void onAdLoaded(@NonNull LevelPlayAdInfo info) {
                main.post(() -> {
                    if (bannerAd != view || !adsAllowed()) return;
                    bannerRetries = 0;
                    bannerHasAd = true;
                    bannerPlaceholder.setVisibility(View.GONE);
                    bannerContainer.setVisibility(View.VISIBLE);
                });
            }
            @Override public void onAdLoadFailed(@NonNull LevelPlayAdError error) {
                main.post(() -> {
                    if (bannerAd != view) return;
                    if (!bannerHasAd) {
                        showBannerPlaceholder();
                        scheduleBannerRetry();
                    }
                });
            }
            @Override public void onAdDisplayed(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdDisplayFailed(@NonNull LevelPlayAdInfo info, @NonNull LevelPlayAdError error) {
                main.post(() -> { if (bannerAd == view && !bannerHasAd) showBannerPlaceholder(); });
            }
            @Override public void onAdClicked(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdExpanded(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdCollapsed(@NonNull LevelPlayAdInfo info) { }
            @Override public void onAdLeftApplication(@NonNull LevelPlayAdInfo info) { }
        });
        try { view.loadAd(); } catch (RuntimeException | LinkageError ignored) { showBannerPlaceholder(); scheduleBannerRetry(); }
    }

    private void showBannerPlaceholder() {
        if (bannerContainer != null) bannerContainer.setVisibility(View.VISIBLE);
        if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.VISIBLE);
    }
    private void scheduleBannerRetry() {
        if (bannerRetries >= MAX_BANNER_RETRIES || bannerRetry != null || !bannerRequested) return;
        bannerRetry = () -> {
            bannerRetry = null;
            if (!adsAllowed() || !resumed(getActivity())) return;
            bannerRetries++;
            destroyBannerViewOnly();
            resumeBanner();
        };
        main.postDelayed(bannerRetry, 5_000L * (bannerRetries + 1));
    }
    private void destroyBannerViewOnly() {
        LevelPlayBannerAdView old = bannerAd;
        bannerAd = null;
        bannerHasAd = false;
        if (old != null) {
            old.setBannerListener(null);
            if (bannerContainer != null) bannerContainer.removeView(old);
            old.destroy();
        }
    }
    private void pauseBanner() {
        if (bannerRetry != null) { main.removeCallbacks(bannerRetry); bannerRetry = null; }
        if (bannerAd != null) { bannerAd.pauseAutoRefresh(); bannerAd.setVisibility(View.GONE); }
    }
    public void destroyBanner() {
        bannerRequested = false;
        if (bannerRetry != null) { main.removeCallbacks(bannerRetry); bannerRetry = null; }
        destroyBannerViewOnly();
        if (bannerContainer != null) {
            if (bannerPlaceholder != null && bannerPlaceholder.getParent() == null) bannerContainer.addView(bannerPlaceholder);
            bannerContainer.setVisibility(View.GONE);
        }
        if (bannerPlaceholder != null) bannerPlaceholder.setVisibility(View.GONE);
        bannerContainer = null;
        bannerPlaceholder = null;
        bannerRetries = 0;
    }
    public void destroyBannerForOwner(Activity owner) { if (owner == getActivity()) destroyBanner(); }
    public void destroyInterstitial() { interstitialAd = null; interstitialLoading = false; interstitialCloseCallback = null; interstitialActuallyClosedCallback = null; }
    public void destroyRewarded() { cancelRewardedRequest(); rewardedAd = null; rewardedLoading = false; }

    private Dialog createBaseGlassDialog(Activity owner, String title, String description) {
        Dialog dialog = new Dialog(owner, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.75f);
        }
        View root = LayoutInflater.from(owner).inflate(R.layout.dialog_base_glass, null);
        dialog.setContentView(root);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#00FFFF"); border.setContinuousMode(true); }
        TextView titleView = root.findViewById(R.id.tvDialogTitle);
        TextView descView = root.findViewById(R.id.tvDialogDescription);
        if (titleView != null) { titleView.setVisibility(TextUtils.isEmpty(title) ? View.GONE : View.VISIBLE); titleView.setText(title); }
        if (descView != null) { descView.setVisibility(TextUtils.isEmpty(description) ? View.GONE : View.VISIBLE); descView.setText(description); }
        return dialog;
    }
    private View addDialogButton(Activity owner, LinearLayout content, String title) {
        View button = LayoutInflater.from(owner).inflate(R.layout.item_dialog_button, content, false);
        TextView text = button.findViewById(R.id.tvButtonText);
        if (text != null) { text.setText(title); text.setSingleLine(false); }
        content.addView(button);
        return button;
    }
    private View.OnTouchListener buttonTouchListener() {
        return (v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) v.animate().scaleX(.95f).scaleY(.95f).setDuration(100).start();
            else if (event.getAction() == MotionEvent.ACTION_UP || event.getAction() == MotionEvent.ACTION_CANCEL)
                v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
            return false;
        };
    }
    private String tr(String ar, String en) { return "en".equals(currentLang) ? en : ar; }
    private void safeShowDialog(Dialog dialog) { try { if (resumed(getActivity()) && dialog != null && !dialog.isShowing()) dialog.show(); } catch (RuntimeException ignored) { } }
    private void safeDismiss(Dialog dialog) { try { if (valid(getActivity()) && dialog != null && dialog.isShowing()) dialog.dismiss(); } catch (RuntimeException ignored) { } }

    private void onSubscriptionChanged(boolean active) {
        if (active) {
            initGeneration++;
            initRequested = false;
            initCallbacks.clear();
            cancelAllAdWork();
            destroyBanner();
            destroyInterstitial();
            destroyRewarded();
        } else if (SubscriptionManager.getInstance().isStatusResolved()
                && valid(getActivity()) && AdsConsentManager.isAccepted(getActivity())) initialize(null);
    }
    private void cancelAllAdWork() {
        initGeneration++;
        initializing = false;
        initCallbacks.clear();
        cancelRewardedRequest();
        interstitialLoading = false;
        interstitialCloseCallback = null;
        interstitialActuallyClosedCallback = null;
        pauseBanner();
    }
    private void registerLifecycleCallbacks() {
        lifecycleCallbacks = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, android.os.Bundle state) { }
            @Override public void onActivityStarted(Activity a) { }
            @Override public void onActivityResumed(Activity a) {
                if (a != getActivity()) return;
                if (rewardClosed && rewardEarned) maybeDeliverReward();
                if (initRequested && !sdkInitialized && adsAllowed()) initialize(null);
                if (bannerRequested) resumeBanner();
            }
            @Override public void onActivityPaused(Activity a) {
                if (a != getActivity()) return;
                pauseBanner();
                if (!rewardedShowing) cancelRewardedRequest();
            }
            @Override public void onActivityStopped(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, android.os.Bundle state) { }
            @Override public void onActivityDestroyed(Activity a) {
                if (a == getActivity()) main.post(() -> {
                    if (a == getActivity()) { cancelActivityBoundWork(); activityRef = new WeakReference<>(null); }
                });
            }
        };
        application.registerActivityLifecycleCallbacks(lifecycleCallbacks);
    }
    public void onResume() {
        if (!resumed(getActivity())) return;
        if (rewardClosed && rewardEarned) maybeDeliverReward();
        if (initRequested && !sdkInitialized && adsAllowed()) initialize(null);
        if (bannerRequested) resumeBanner();
    }
    public void onDestroy() { dismissAdDialog(); }
    private void cancelActivityBoundWork() {
        cancelRewardedRequest();
        interstitialCloseCallback = null;
        interstitialActuallyClosedCallback = null;
        pauseBanner();
        if (bannerAd != null) destroyBanner();
    }
    private void destroyAll() {
        cancelActivityBoundWork();
        destroyBanner(); destroyInterstitial(); destroyRewarded();
        main.removeCallbacksAndMessages(null);
        SubscriptionManager.getInstance().removeStatusListener(subscriptionListener);
        if (application != null && lifecycleCallbacks != null) application.unregisterActivityLifecycleCallbacks(lifecycleCallbacks);
        initCallbacks.clear();
        initializing = false;
    }
}
